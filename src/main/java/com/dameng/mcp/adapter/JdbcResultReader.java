package com.dameng.mcp.adapter;

import com.dameng.mcp.model.QueryResult;
import org.springframework.jdbc.core.ResultSetExtractor;

import java.io.IOException;
import java.io.Reader;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.Blob;
import java.sql.Clob;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLXML;
import java.sql.Types;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 在游标关闭前提取值，避免将持有连接引用的驱动对象交给 JSON 序列化器。 */
public final class JdbcResultReader implements ResultSetExtractor<QueryResult> {
    private static final Set<Class<?>> SCALARS = Set.of(String.class, Boolean.class, Byte.class,
            Short.class, Integer.class, Long.class, Float.class, Double.class, BigDecimal.class,
            BigInteger.class, java.sql.Date.class, java.sql.Time.class, java.sql.Timestamp.class,
            java.time.LocalDate.class, java.time.LocalTime.class, java.time.LocalDateTime.class,
            java.time.OffsetTime.class, java.time.OffsetDateTime.class, byte[].class);

    private final int readLimit;

    public JdbcResultReader(int maxItemChars) {
        // 多读一个字符，供 MCP 层统一添加截断标记并统计 truncated_cells。
        this.readLimit = maxItemChars == Integer.MAX_VALUE ? maxItemChars : maxItemChars + 1;
    }

    @Override
    public QueryResult extractData(ResultSet rs) throws SQLException {
        ResultSetMetaData meta = rs.getMetaData();
        int count = meta.getColumnCount();
        List<String> columns = new ArrayList<>(count);
        int[] types = new int[count];
        for (int i = 0; i < count; i++) {
            columns.add(meta.getColumnLabel(i + 1));
            types[i] = meta.getColumnType(i + 1);
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        while (rs.next()) {
            Map<String, Object> row = new LinkedHashMap<>(count);
            for (int i = 0; i < count; i++) {
                row.put(columns.get(i), readCell(rs, i + 1, types[i]));
            }
            rows.add(row);
        }
        QueryResult result = new QueryResult();
        result.setColumns(columns);
        result.setRows(rows);
        result.setTotalRows(rows.size());
        return result;
    }

    private Object readCell(ResultSet rs, int index, int type) throws SQLException {
        if (type == Types.LONGVARCHAR || type == Types.LONGNVARCHAR) {
            return readText(rs.getCharacterStream(index));
        }
        Object value = type == Types.BLOB ? rs.getBlob(index) : rs.getObject(index);
        if (value == null || SCALARS.contains(value.getClass())) {
            return value;
        }
        if (value instanceof Clob clob) { // 包括 NClob
            try {
                return readText(clob.getCharacterStream());
            } finally {
                clob.free();
            }
        }
        if (value instanceof SQLXML xml) {
            try {
                return readText(xml.getCharacterStream());
            } finally {
                xml.free();
            }
        }
        if (value instanceof Blob blob) {
            try {
                return "[BLOB " + blob.length() + " bytes]";
            } finally {
                blob.free();
            }
        }
        return rs.getString(index);
    }

    private String readText(Reader reader) throws SQLException {
        if (reader == null) {
            return null;
        }
        try (reader) {
            char[] buffer = new char[Math.min(4096, readLimit)];
            StringBuilder text = new StringBuilder();
            while (text.length() < readLimit) {
                int n = reader.read(buffer, 0, Math.min(buffer.length, readLimit - text.length()));
                if (n < 0) {
                    break;
                }
                text.append(buffer, 0, n);
            }
            return text.toString();
        } catch (IOException e) {
            throw new SQLException("读取 JDBC 文本流失败", e);
        }
    }
}
