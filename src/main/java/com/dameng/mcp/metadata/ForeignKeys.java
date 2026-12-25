package com.dameng.mcp.metadata;

import com.dameng.mcp.metadata.SchemaSnapshot.Key;
import java.util.*;
import java.util.stream.IntStream;

final class ForeignKeys {
    private final Map<String, List<Key>> adjacent = new HashMap<>();
    private final String quote;
    private int count;

    ForeignKeys(boolean mysql) {
        quote = mysql ? "`" : "\"";
    }

    void add(Key key) {
        adjacent.computeIfAbsent(key.table(), ignored -> new ArrayList<>()).add(key);
        if (!key.table().equals(key.target()))
            adjacent.computeIfAbsent(key.target(), ignored -> new ArrayList<>()).add(key);
        count++;
    }

    List<String> outgoingColumns(String table) {
        return adjacent.getOrDefault(table, List.of()).stream().filter(k -> table.equals(k.table()))
                .flatMap(k -> k.columns().stream()).toList();
    }

    int count() { return count; }

    private static String other(Key edge, String node) {
        return node.equals(edge.table()) ? edge.target() : edge.table();
    }

    private String identifier(String value) {
        return quote + value.replace(quote, quote + quote) + quote;
    }

    private String column(String table, String name) {
        int dot = table.indexOf('.');
        return identifier(table.substring(0, dot)) + "." + identifier(table.substring(dot + 1)) + "." + identifier(name);
    }

    Map<String,Object> describe(Key key) {
        String condition = String.join(" AND ", IntStream.range(0, key.columns().size())
                .mapToObj(i -> column(key.table(), key.columns().get(i)) + " = " +
                        column(key.target(), key.references().get(i))).toList());
        return Map.of("from", key.table(), "to", key.target(), "constraint", key.name(),
                "source", "FOREIGN_KEY", "on", condition);
    }

    // Keep a predecessor DAG instead of enqueuing every permutation of a path.
    List<List<Key>> paths(String start, String end, int depth, int limit, Set<String> allowed) {
        Map<String,Integer> distances = new HashMap<>();
        Map<String,List<Key>> previous = new HashMap<>();
        Queue<String> queue = new ArrayDeque<>();
        queue.add(start);
        distances.put(start, 0);
        while (!queue.isEmpty()) {
            String node = queue.remove();
            int next = distances.get(node) + 1;
            if (next > distances.getOrDefault(end, depth)) break;
            for (Key edge : adjacent.getOrDefault(node, List.of())) {
                String target = other(edge, node);
                if (!allowed.contains(target)) continue;
                if (distances.putIfAbsent(target, next) == null) queue.add(target);
                if (distances.get(target) == next)
                    previous.computeIfAbsent(target, ignored -> new ArrayList<>()).add(edge);
            }
        }
        List<List<Key>> result = new ArrayList<>();
        collect(start, end, previous, new ArrayDeque<>(), result, limit);
        return result;
    }

    private void collect(String start, String node, Map<String,List<Key>> previous, Deque<Key> path,
                         List<List<Key>> result, int limit) {
        if (node.equals(start)) {
            result.add(List.copyOf(path));
            return;
        }
        for (Key key : previous.getOrDefault(node, List.of())) {
            if (result.size() >= limit) break;
            path.addFirst(key);
            collect(start, other(key, node), previous, path, result, limit);
            path.removeFirst();
        }
    }
}
