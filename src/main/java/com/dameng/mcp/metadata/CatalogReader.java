package com.dameng.mcp.metadata;

import com.dameng.mcp.adapter.DatabaseDialect;
import com.dameng.mcp.model.ColumnInfo;
import com.dameng.mcp.model.TableDefinition;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;

import java.util.*;

public final class CatalogReader {
    private CatalogReader() {}

    public static SchemaSnapshot read(JdbcTemplate jdbc, DatabaseDialect dialect, String schema) {
        Map<String, TableDefinition> tables = new LinkedHashMap<>();
        jdbc.query(dialect.catalogColumns(), (RowCallbackHandler) rs -> {
            String name = rs.getString(1);
            TableDefinition table = tables.get(name);
            if (table == null) {
                table = new TableDefinition();
                table.setSchemaName(schema);
                table.setTableName(name);
                table.setComments(rs.getString(2));
                table.setColumns(new ArrayList<>());
                tables.put(name, table);
            }
            ColumnInfo column = new ColumnInfo();
            column.setColumnName(rs.getString(3));
            column.setDataType(rs.getString(4));
            long size = rs.getLong(5);
            column.setColumnSize(rs.wasNull() ? null : (int) size);
            int scale = rs.getInt(6);
            column.setDecimalDigits(rs.wasNull() ? null : scale);
            String nullable = rs.getString(7);
            column.setNullable(nullable == null || "YES".equalsIgnoreCase(nullable) || "Y".equalsIgnoreCase(nullable));
            column.setComments(rs.getString(8));
            // Oracle DATA_DEFAULT is LONG. Read it once, last, in select order.
            column.setDefaultValue(rs.getString(9));
            table.getColumns().add(column);
        }, schema);
        record Id(String table, String constraint) {}
        Map<Id, SchemaSnapshot.Key> keys = new LinkedHashMap<>();
        jdbc.query(dialect.catalogKeys(), (RowCallbackHandler) rs -> {
            String name = rs.getString(1);
            if (!tables.containsKey(name)) return;
            String constraint = rs.getString(2);
            String kind = rs.getString(3);
            String target = rs.getString(5) == null ? null : rs.getString(5) + "." + rs.getString(6);
            var key = keys.computeIfAbsent(new Id(name, constraint), id ->
                    new SchemaSnapshot.Key(schema + "." + name, constraint, kind, new ArrayList<>(),
                            target, new ArrayList<>()));
            key.columns().add(rs.getString(4));
            if (target != null) key.references().add(rs.getString(7));
        }, schema);
        return new SchemaSnapshot(schema, List.copyOf(tables.values()), List.copyOf(keys.values()));
    }
}
