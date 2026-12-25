package com.dameng.mcp.adapter;

/**
 * 数据库方言接口 - 处理各数据库 SQL 语法差异
 * 不同数据库分页、统计等 SQL 语法不同，通过此接口屏蔽差异
 */
public interface DatabaseDialect {

    String getDatabaseType();

    String wrapLimitQuery(String sql, int maxRows);

    String getValidationQuery();

    String getSampleDataQuery(String schema, String table, int limit);

    String getTableStatisticsQuery(String schema, String table);

    String getColumnStatisticsQuery(String schema, String table, String column);

    String getListSchemasQuery();

    String getListTablesQuery(String schema);

    String getDescribeTableQuery(String schema, String table);

    // Oracle and DM expose the same catalog views. The sole bind is the owner.
    default String catalogColumns() {
        return """
                SELECT t.TABLE_NAME, tc.COMMENTS, c.COLUMN_NAME, c.DATA_TYPE, c.DATA_LENGTH,
                       c.DATA_SCALE, c.NULLABLE, cc.COMMENTS, c.DATA_DEFAULT
                FROM ALL_TABLES t
                JOIN ALL_TAB_COLUMNS c ON c.OWNER=t.OWNER AND c.TABLE_NAME=t.TABLE_NAME
                LEFT JOIN ALL_TAB_COMMENTS tc ON tc.OWNER=t.OWNER AND tc.TABLE_NAME=t.TABLE_NAME
                LEFT JOIN ALL_COL_COMMENTS cc ON cc.OWNER=t.OWNER AND cc.TABLE_NAME=t.TABLE_NAME
                    AND cc.COLUMN_NAME=c.COLUMN_NAME
                WHERE t.OWNER=? ORDER BY t.TABLE_NAME, c.COLUMN_ID
                """;
    }

    default String catalogKeys() {
        return """
                SELECT k.TABLE_NAME, k.CONSTRAINT_NAME, k.CONSTRAINT_TYPE, c.COLUMN_NAME,
                       r.OWNER, r.TABLE_NAME, r.COLUMN_NAME
                FROM ALL_CONSTRAINTS k
                JOIN ALL_CONS_COLUMNS c ON c.OWNER=k.OWNER AND c.CONSTRAINT_NAME=k.CONSTRAINT_NAME
                    AND c.TABLE_NAME=k.TABLE_NAME
                LEFT JOIN ALL_CONS_COLUMNS r ON r.OWNER=k.R_OWNER
                    AND r.CONSTRAINT_NAME=k.R_CONSTRAINT_NAME AND r.POSITION=c.POSITION
                WHERE k.OWNER=? AND k.CONSTRAINT_TYPE IN ('P','U','R') AND k.STATUS='ENABLED'
                ORDER BY k.TABLE_NAME, k.CONSTRAINT_NAME, c.POSITION
                """;
    }
}
