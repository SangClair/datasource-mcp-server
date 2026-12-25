package com.dameng.mcp.metadata;

import com.dameng.mcp.adapter.*;
import com.dameng.mcp.model.TableDefinition;
import com.dameng.mcp.model.TableInfo;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

@Slf4j
@Service
public class MetadataCatalog {
    private final DataSourceRegistry registry;
    private final MetadataProperties properties;
    private final SnapshotStore store;
    private final long interval;
    private final Map<String,Source> sources = new ConcurrentHashMap<>();
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "metadata-refresh");
        thread.setDaemon(true);
        return thread;
    });

    private record Version(long updated, MetadataIndex index) {}
    private final class Source {
        final String name;
        final DatabaseAdapter adapter;
        final List<String> whitelist;
        final boolean mysql;
        final String id;
        // The global registry must never wait for slow catalog queries on another source.
        final Object publication = new Object();
        volatile Version current;
        volatile boolean refreshing;
        volatile boolean failed;
        volatile boolean persisted;
        volatile long retryAfter;
        volatile boolean removed;

        Source(String name) {
            this.name = name;
            adapter = registry.getAdapter(name);
            var config = registry.getConfig(name);
            whitelist = properties.getSchemas().get(name);
            mysql = "mysql".equalsIgnoreCase(config.getType());
            String identity = String.join("\0", name, config.getType(), config.getUrl(), config.getUsername());
            try {
                id = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                        .digest(identity.getBytes(StandardCharsets.UTF_8)));
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);
            }
        }

        boolean stale(Version v) {
            return v == null || failed || System.currentTimeMillis() - v.updated >= interval;
        }

        synchronized void refresh(boolean force) {
            if (removed || (!force && (!stale(current) || System.currentTimeMillis() < retryAfter))) return;
            refreshing = true;
            try {
                if (!force && current == null && !failed) {
                    try {
                        var saved = store.load(id);
                        if (saved != null && Objects.equals(saved.whitelist(), whitelist)) {
                            current = new Version(saved.updated(), new MetadataIndex(saved.schemas(), mysql));
                            persisted = true;
                            if (!stale(current)) return;
                        }
                    } catch (Exception ex) {
                        log.warn("无法恢复元数据快照 [{}] {}", name, ex.getClass().getSimpleName());
                    }
                }
                List<SchemaSnapshot> snapshots = new ArrayList<>();
                for (String schema : adapter.listSchemas()) {
                    if (removed || Thread.currentThread().isInterrupted()) return;
                    if (whitelist == null || whitelist.contains(schema)) snapshots.add(adapter.readSchema(schema));
                }
                var index = new MetadataIndex(snapshots, mysql);
                synchronized (publication) {
                    if (removed) return;
                    var snapshot = new SnapshotStore.Snapshot(System.currentTimeMillis(), whitelist, snapshots);
                    try {
                        store.save(id, snapshot);
                        persisted = true;
                    } catch (Exception ex) {
                        persisted = false;
                        log.warn("元数据快照仅在内存可用 [{}] {}", name, ex.getClass().getSimpleName());
                    }
                    current = new Version(snapshot.updated(), index);
                    failed = false;
                    retryAfter = 0;
                }
            } catch (RuntimeException ex) {
                failed = true;
                retryAfter = System.currentTimeMillis() + Math.min(interval, 60000);
                log.warn("元数据采集失败 [{}] {}", name, ex.getClass().getSimpleName());
            } finally {
                refreshing = false;
            }
        }

        Version get() {
            Version v = current;
            if (v == null || (stale(v) && !refreshing && System.currentTimeMillis() >= retryAfter)) {
                refresh(false);
                v = current;
            }
            if (removed || v == null) throw new IllegalStateException("元数据索引不可用，请检查连接和系统视图权限");
            return v;
        }

        Map<String,Object> freshness(Version v) {
            Map<String,Object> result = new LinkedHashMap<>();
            result.put("datasource", name);
            result.put("stale", stale(v));
            if (v != null) result.put("updated_at", Instant.ofEpochMilli(v.updated).toString());
            result.put("state", refreshing ? "refreshing" : failed ? "failed" : v == null ? "empty" : "ready");
            return result;
        }
    }

    public MetadataCatalog(DataSourceRegistry registry, MetadataProperties properties, SnapshotStore store) {
        this.registry = registry;
        this.properties = properties;
        this.store = store;
        interval = properties.getRefreshInterval().toMillis();
        if (interval < 1000) throw new IllegalArgumentException("metadata.refresh-interval 最小 1s");
        registry.onMetadataInvalidation(this::invalidate);
    }

    private Source source(String name) {
        synchronized (registry) {
            String resolved = name == null || name.isBlank() ? registry.getDefaultName() : name;
            return sources.computeIfAbsent(resolved, Source::new);
        }
    }

    // Called before the old registration disappears. A late collector must never restore its snapshot.
    private void invalidate(String name) {
        Source source = sources.remove(name);
        if (source == null) source = new Source(name);
        source.removed = true;
        synchronized (source.publication) {
            try {
                store.delete(source.id);
            } catch (Exception ex) {
                log.warn("无法清除元数据快照 [{}] {}", name, ex.getClass().getSimpleName());
            }
        }
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        if (properties.isPrewarm()) worker.execute(() -> {
            for (String name : registry.relationalNames()) {
                try { source(name).refresh(false); }
                catch (IllegalArgumentException ignored) { /* removed during startup */ }
            }
        });
        long tick = Math.min(interval, 60000);
        worker.scheduleWithFixedDelay(() -> sources.values().forEach(s -> s.refresh(false)), tick, tick, TimeUnit.MILLISECONDS);
    }

    @PreDestroy
    public void close() { worker.shutdownNow(); }

    public Map<String,Object> refresh(String name) {
        Source s = source(name);
        s.refresh(true);
        if (s.failed || s.removed) throw new IllegalStateException("刷新失败，请检查数据源和系统视图权限");
        return status(name);
    }

    public Map<String,Object> status(String name) {
        Source s = source(name);
        if (s.current == null && !s.refreshing) s.refresh(false);
        Version v = s.current;
        var result = s.freshness(v);
        result.put("persisted", s.persisted);
        if (v != null) result.putAll(v.index.counts());
        return result;
    }

    public Map<String,Object> search(String name, String schema, String query, int tables, int columns, int depth) {
        Source s = source(name);
        Version v = s.get();
        var result = s.freshness(v);
        result.putAll(v.index.search(schema, query, tables, columns, depth));
        return result;
    }

    public Map<String,Object> relationships(String name, List<?> tables, int depth) {
        Source s = source(name);
        Version v = s.get();
        var result = s.freshness(v);
        result.putAll(v.index.relationships(tables, depth));
        return result;
    }

    private MetadataIndex fresh(String name) {
        Source s = source(name);
        try {
            Version v = s.get();
            return s.stale(v) ? null : v.index;
        } catch (IllegalStateException unavailable) {
            return null;
        }
    }

    public List<TableInfo> list(String name, String schema) {
        MetadataIndex index = fresh(name);
        return index == null ? null : index.list(schema);
    }

    public TableDefinition describe(String name, String schema, String table) {
        MetadataIndex index = fresh(name);
        return index == null ? null : index.table(schema, table);
    }
}
