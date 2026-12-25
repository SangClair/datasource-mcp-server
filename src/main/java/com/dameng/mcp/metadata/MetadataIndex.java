package com.dameng.mcp.metadata;

import com.dameng.mcp.metadata.SchemaSnapshot.Key;
import com.dameng.mcp.model.*;
import java.util.*;
import java.util.regex.Pattern;

final class MetadataIndex {
    private static final Pattern WORD = Pattern.compile("[\\p{IsHan}]+|[a-z0-9]+");
    private final Map<String,TableDefinition> tables = new LinkedHashMap<>();
    private final Map<String,List<TableInfo>> schemas = new LinkedHashMap<>();
    private final Map<String,List<Key>> keys = new HashMap<>();
    private final Map<String,List<Hit>> postings = new HashMap<>();
    private final ForeignKeys graph;
    private int columns;

    private record Hit(String table, String column, String name, String comment) {}
    private static final class Match {
        int rank;
        final Set<String> terms = new HashSet<>();
        final Set<String> columns = new HashSet<>();
    }

    MetadataIndex(List<SchemaSnapshot> snapshots, boolean mysql) {
        graph = new ForeignKeys(mysql);
        for (var schema : snapshots) {
            List<TableInfo> list = new ArrayList<>();
            for (var table : schema.tables()) {
                String id = schema.schema() + "." + table.getTableName();
                tables.put(id, table);
                var info = new TableInfo();
                info.setSchemaName(schema.schema());
                info.setTableName(table.getTableName());
                info.setComments(table.getComments());
                list.add(info);
                index(new Hit(id, null, normalize(table.getTableName()), normalize(table.getComments())));
                for (var c : table.getColumns()) {
                    columns++;
                    index(new Hit(id, c.getColumnName(), normalize(c.getColumnName()), normalize(c.getComments())));
                }
            }
            schemas.put(schema.schema(), List.copyOf(list));
        }
        for (var schema : snapshots) {
            for (var key : schema.keys()) {
                if ("R".equals(key.kind())) {
                    if (visible(key.table(), key.columns()) && visible(key.target(), key.references())
                            && key.columns().size() == key.references().size()) graph.add(key);
                } else if (visible(key.table(), key.columns())) {
                    keys.computeIfAbsent(key.table(), ignored -> new ArrayList<>()).add(key);
                }
            }
        }
    }

    // An inaccessible parent or missing column cannot support a complete JOIN.
    private boolean visible(String id, List<String> names) {
        var table = tables.get(id);
        return table != null && !names.isEmpty() && names.stream().allMatch(name ->
                table.getColumns().stream().anyMatch(c -> c.getColumnName().equals(name)));
    }

    List<TableInfo> list(String schema) { return schemas.get(schema); }
    TableDefinition table(String schema, String name) { return tables.get(schema + "." + name); }

    Map<String,Object> counts() {
        return Map.of("schemas", schemas.keySet(), "table_count", tables.size(),
                "column_count", columns, "relationship_count", graph.count());
    }

    private static String normalize(String text) {
        return text == null ? "" : text.strip().toLowerCase(Locale.ROOT);
    }

    private static Set<String> tokens(String text) {
        Set<String> terms = new LinkedHashSet<>();
        var matcher = WORD.matcher(text);
        while (matcher.find()) {
            String word = matcher.group();
            if (Character.UnicodeScript.of(word.codePointAt(0)) == Character.UnicodeScript.HAN) {
                int[] chars = word.codePoints().toArray();
                for (int i = 0; i < chars.length; i++) {
                    terms.add(new String(chars, i, 1));
                    if (i > 0) terms.add(new String(chars, i - 1, 2));
                }
            } else terms.add(word);
        }
        return terms;
    }

    private void index(Hit hit) {
        for (String term : tokens(hit.name + " " + hit.comment))
            postings.computeIfAbsent(term, ignored -> new ArrayList<>()).add(hit);
    }

    private List<Hit> lookup(String term) {
        if (!term.matches("[a-z0-9]+")) return postings.getOrDefault(term, List.of());
        return postings.entrySet().stream().filter(e -> e.getKey().contains(term))
                .flatMap(e -> e.getValue().stream()).toList();
    }

    private Map<String,Match> match(String schema, String query) {
        Map<String,Match> matches = new HashMap<>();
        Set<String> exact = new HashSet<>(Arrays.asList(query.split("[\\s,，]+")));
        exact.remove("");
        exact.add(query);
        for (String term : tokens(query)) {
            if (term.codePointCount(0, term.length()) == 1 && !exact.contains(term)
                    && Character.UnicodeScript.of(term.codePointAt(0)) == Character.UnicodeScript.HAN) continue;
            for (Hit hit : lookup(term)) {
                if (schema != null && !schema.equals(tables.get(hit.table).getSchemaName())) continue;
                Match match = matches.computeIfAbsent(hit.table, ignored -> new Match());
                match.terms.add(term);
                if (hit.column != null) match.columns.add(hit.column);
                int rank = hit.column != null ? 1 : exact.contains(hit.name) ||
                        (!hit.comment.isEmpty() && exact.contains(hit.comment)) ? 3 : 2;
                match.rank = Math.max(rank, match.rank);
            }
        }
        return matches;
    }

    Map<String,Object> search(String schema, String query, int maxTables, int maxColumns, int depth) {
        if (query == null || query.isBlank() || query.length() > 512 || maxTables < 1 || maxTables > 20
                || maxColumns < 1 || maxColumns > 500 || depth < 0 || depth > 6)
            throw new IllegalArgumentException("query 1–512 字符，max_tables 1–20，max_columns 1–500，relation_depth 0–6");
        if (schema != null && !schemas.containsKey(schema)) throw new IllegalArgumentException("未索引该 schema");
        var matches = match(schema, normalize(query));
        List<String> ranked = matches.keySet().stream().sorted(Comparator
                .<String>comparingInt(id -> matches.get(id).rank).reversed()
                .thenComparingInt(id -> -matches.get(id).terms.size()).thenComparing(Comparator.naturalOrder()))
                .limit(maxTables).toList();
        Set<String> selected = new LinkedHashSet<>();
        Set<Key> joins = new LinkedHashSet<>();
        boolean truncated = matches.size() > maxTables;
        Set<String> allowed = schema == null ? tables.keySet() : new HashSet<>(
                schemas.get(schema).stream().map(t -> schema + "." + t.getTableName()).toList());
        for (String id : ranked) {
            if (!selected.contains(id) && selected.size() >= maxTables) {
                truncated = true;
                break;
            }
            selected.add(id);
            if (depth == 0) continue;
            for (String prior : ranked) {
                if (prior.equals(id)) break;
                var paths = graph.paths(prior, id, depth, 2, allowed);
                if (paths.isEmpty()) continue;
                if (paths.size() > 1) truncated = true;
                var expanded = new LinkedHashSet<>(selected);
                for (Key edge : paths.get(0)) {
                    expanded.add(edge.table());
                    expanded.add(edge.target());
                }
                if (expanded.size() > maxTables) {
                    truncated = true;
                    continue;
                }
                selected = expanded;
                joins.addAll(paths.get(0));
            }
        }
        List<Map<String,Object>> result = new ArrayList<>();
        for (String id : selected) {
            var table = tables.get(id);
            Set<String> required = new LinkedHashSet<>();
            List<List<String>> unique = new ArrayList<>();
            for (Key key : keys.getOrDefault(id, List.of())) {
                if ("P".equals(key.kind())) required.addAll(key.columns());
                else unique.add(key.columns());
            }
            var item = new LinkedHashMap<String,Object>();
            item.put("table", id);
            if (table.getComments() != null) item.put("comment", table.getComments());
            if (!required.isEmpty()) item.put("primary_key", List.copyOf(required));
            if (!unique.isEmpty()) item.put("unique_keys", unique);
            if (matches.containsKey(id)) required.addAll(matches.get(id).columns);
            required.addAll(graph.outgoingColumns(id));
            for (Key edge : joins) {
                if (id.equals(edge.table())) required.addAll(edge.columns());
                if (id.equals(edge.target())) required.addAll(edge.references());
            }
            for (var c : table.getColumns()) {
                if (required.size() >= maxColumns) break;
                required.add(c.getColumnName());
            }
            Map<String,String> fields = new LinkedHashMap<>();
            for (var c : table.getColumns()) if (required.contains(c.getColumnName()))
                fields.put(c.getColumnName(), c.getDataType() + (c.getComments() == null ? "" : " " + c.getComments()));
            item.put("columns", fields);
            item.put("omitted", table.getColumns().size() - fields.size());
            truncated |= fields.size() < table.getColumns().size();
            result.add(item);
        }
        return Map.of("tables", result, "relations", joins.stream().map(graph::describe).toList(), "truncated", truncated);
    }

    Map<String,Object> relationships(List<?> input, int depth) {
        if (input.size() < 2 || input.size() > 8 || depth < 1 || depth > 6)
            throw new IllegalArgumentException("tables 需要 2–8 张表，max_depth 1–6");
        List<String> ids = new ArrayList<>();
        for (Object value : input) {
            if (!(value instanceof String id) || !tables.containsKey(id) || ids.contains(id))
                throw new IllegalArgumentException("请使用索引内不重复的 schema.table 全名: " + value);
            ids.add(id);
        }
        var pairs = new ArrayList<Map<String,Object>>();
        boolean truncated = false;
        for (int i = 0; i < ids.size(); i++) for (int j = i + 1; j < ids.size(); j++) {
            String from = ids.get(i), to = ids.get(j);
            var paths = graph.paths(from, to, depth, 9, tables.keySet());
            truncated |= paths.size() > 8;
            pairs.add(Map.of("from", from, "to", to, "found", !paths.isEmpty(), "paths",
                    paths.stream().limit(8).map(path -> path.stream().map(graph::describe).toList()).toList()));
        }
        return Map.of("pairs", pairs, "truncated", truncated);
    }
}
