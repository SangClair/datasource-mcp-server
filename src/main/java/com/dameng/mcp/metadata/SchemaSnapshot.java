package com.dameng.mcp.metadata;

import com.dameng.mcp.model.TableDefinition;
import java.util.List;

/** Only catalog data is persisted. Key columns are in constraint order. */
public record SchemaSnapshot(String schema, List<TableDefinition> tables, List<Key> keys) {
    public record Key(String table, String name, String kind, List<String> columns,
                      String target, List<String> references) {}
}
