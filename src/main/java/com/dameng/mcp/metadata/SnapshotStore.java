package com.dameng.mcp.metadata;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;
import java.nio.file.*;
import java.sql.*;
import java.util.List;

@Component
final class SnapshotStore {
    record Snapshot(long updated, List<String> whitelist, List<SchemaSnapshot> schemas) {}
    private final String url;
    private final ObjectMapper mapper = new ObjectMapper();

    SnapshotStore(MetadataProperties properties) {
        url = "jdbc:h2:file:" + Path.of(properties.getPath()).toAbsolutePath().normalize()
                + (properties.isAutoServer() ? ";AUTO_SERVER=TRUE" : "");
    }

    private Connection open() throws SQLException {
        Connection connection = DriverManager.getConnection(url, "sa", "");
        try (Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE IF NOT EXISTS metadata_v1 (identity_hash VARCHAR(64) PRIMARY KEY, payload CLOB)");
            return connection;
        } catch (SQLException ex) {
            connection.close();
            throw ex;
        }
    }

    Snapshot load(String id) throws Exception {
        try (var c = open(); var ps = c.prepareStatement("SELECT payload FROM metadata_v1 WHERE identity_hash=?")) {
            ps.setString(1, id);
            try (var rows = ps.executeQuery()) {
                return rows.next() ? mapper.readValue(rows.getCharacterStream(1), Snapshot.class) : null;
            }
        }
    }

    void save(String id, Snapshot snapshot) throws Exception {
        try (var c = open(); var ps = c.prepareStatement("MERGE INTO metadata_v1 KEY(identity_hash) VALUES (?,?)")) {
            ps.setString(1, id);
            ps.setString(2, mapper.writeValueAsString(snapshot));
            ps.executeUpdate();
        }
    }

    void delete(String id) throws SQLException {
        try (var c = open(); var ps = c.prepareStatement("DELETE FROM metadata_v1 WHERE identity_hash=?")) {
            ps.setString(1, id);
            ps.executeUpdate();
        }
    }
}
