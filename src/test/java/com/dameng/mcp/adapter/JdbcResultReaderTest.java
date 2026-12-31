package com.dameng.mcp.adapter;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.StringReader;
import java.sql.Blob;
import java.sql.Clob;
import java.sql.NClob;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLXML;
import java.sql.Types;
import java.util.HashMap;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class JdbcResultReaderTest {
    private final JdbcResultReader reader = new JdbcResultReader(4);

    private ResultSet row(int... types) throws SQLException {
        ResultSet rs = mock(ResultSet.class);
        ResultSetMetaData meta = mock(ResultSetMetaData.class);
        when(rs.getMetaData()).thenReturn(meta);
        when(meta.getColumnCount()).thenReturn(types.length);
        for (int i = 1; i <= types.length; i++) {
            when(meta.getColumnLabel(i)).thenReturn("C" + i);
            when(meta.getColumnType(i)).thenReturn(types[i - 1]);
        }
        when(rs.next()).thenReturn(true, false);
        return rs;
    }

    @Test
    void keepsDriverCyclesOutOfJson() throws Exception {
        var rs = row(Types.OTHER, Types.INTEGER, Types.VARCHAR);
        var cycle = new HashMap<String, Object>();
        cycle.put("props", cycle);
        when(rs.getObject(1)).thenReturn(cycle);
        when(rs.getString(1)).thenReturn("safe");
        when(rs.getObject(2)).thenReturn(42);
        var result = reader.extractData(rs);
        assertEquals(1, result.getTotalRows());
        assertEquals("[{\"C1\":\"safe\",\"C2\":42,\"C3\":null}]", new ObjectMapper().writeValueAsString(result.getRows()));
    }

    @Test
    void boundsTextAndReleasesResources() throws Exception {
        var rs = row(Types.CLOB, Types.NCLOB, Types.SQLXML, Types.BLOB, Types.LONGVARCHAR);
        var clob = mock(Clob.class);
        var nclob = mock(NClob.class);
        var xml = mock(SQLXML.class);
        var blob = mock(Blob.class);
        var stream = new StringReader("中文文本超长");
        when(rs.getObject(1)).thenReturn(clob);
        when(clob.getCharacterStream()).thenReturn(stream);
        when(rs.getObject(2)).thenReturn(nclob);
        when(nclob.getCharacterStream()).thenReturn(new StringReader("中文"));
        when(rs.getObject(3)).thenReturn(xml);
        when(xml.getCharacterStream()).thenReturn(new StringReader("<a/>"));
        when(rs.getBlob(4)).thenReturn(blob);
        when(blob.length()).thenReturn(5000000000L);
        when(rs.getCharacterStream(5)).thenReturn(new StringReader("abcdef"));
        var values = reader.extractData(rs).getRows().get(0);
        assertArrayEquals(new Object[]{"中文文本超", "中文", "<a/>", "[BLOB 5000000000 bytes]", "abcde"}, values.values().toArray());
        assertThrows(IOException.class, stream::read);
        verify(clob).free();
        verify(nclob).free();
        verify(xml).free();
        verify(blob).free();
        verify(blob, never()).getBinaryStream();
    }

    @Test
    void freesClobOnReadFailure() throws Exception {
        var rs = row(Types.CLOB);
        var clob = mock(Clob.class);
        var closed = new StringReader("test");
        closed.close();
        when(rs.getObject(1)).thenReturn(clob);
        when(clob.getCharacterStream()).thenReturn(closed);
        assertThrows(SQLException.class, () -> reader.extractData(rs));
        verify(clob).free();
    }
}
