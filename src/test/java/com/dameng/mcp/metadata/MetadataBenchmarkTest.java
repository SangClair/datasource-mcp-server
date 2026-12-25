package com.dameng.mcp.metadata;

import com.dameng.mcp.adapter.*;
import com.dameng.mcp.config.*;
import com.dameng.mcp.model.*;
import com.dameng.mcp.security.SqlSecurityValidator;
import com.dameng.mcp.service.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.server.McpServerFeatures.SyncToolSpecification;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.*;
import java.util.*;
import java.util.stream.IntStream;

import static com.dameng.mcp.metadata.MetadataCatalogTest.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class MetadataBenchmarkTest {
    @TempDir Path dir;
    private final Map<String,SyncToolSpecification> tools = new HashMap<>();

    private Map<?,?> call(String name, Map<String,Object> args) {
        var result = tools.get(name).callHandler().apply(null,new McpSchema.CallToolRequest(name,args));
        assertThat(result.isError()).as("%s",result.content()).isFalse();
        return (Map<?,?>)result.structuredContent();
    }

    @Test void compareInventoryAndSearch() throws Exception {
        var tables = new ArrayList<>(IntStream.range(0,998)
                .mapToObj(i -> table("APP","ARCHIVE_" + i,"档案记录" + i,20)).toList());
        var order = table("APP","ORDERS","订单",20);
        order.getColumns().get(19).setComments("订单金额");
        tables.add(order);
        tables.add(table("APP","ORG","部门",20));
        var db = mock(DatabaseAdapter.class);
        when(db.listSchemas()).thenReturn(List.of("APP"));
        when(db.readSchema("APP")).thenReturn(new SchemaSnapshot("APP",tables,List.of(fk("APP.ORDERS","APP.ORG"))));
        var registry = new DataSourceRegistry();
        register(registry, db, "jdbc:dm://benchmark");
        var properties = new MetadataProperties();
        properties.setPath(dir.resolve("catalog").toString());
        properties.setAutoServer(false);
        var catalog = new MetadataCatalog(registry,properties,new SnapshotStore(properties));
        var mapper = new ObjectMapper();
        var settings = new McpActivityProperties();
        settings.setDirectory(dir.toString());
        var logs = new McpCallLogService(settings,mapper);
        var limits = new McpToolProperties();
        var validator = new SqlSecurityValidator();
        var factory = new McpToolSpecFactory(mapper,limits,logs,null,registry,validator);
        new McpToolConfig().databaseTools(factory,limits,mapper,new DatabaseMetadataService(registry,catalog,validator),
                null,null,null,null,null,null,null,catalog).forEach(t -> tools.put(t.tool().name(),t));
        try {
            assertThat(catalog.status(null)).containsEntry("column_count",20000).containsEntry("persisted",true);
            var status = call("db_metadata_status",Map.of()).get("data");
            assertThat(status.toString()).contains("column_count=20000", "relationship_count=1");
            var relations = call("db_find_relationships",Map.of("tables",List.of("APP.ORDERS","APP.ORG"))).get("data");
            assertThat(relations.toString()).contains("FOREIGN_KEY","found=true");
            var args = new HashMap<String,Object>();
            args.put("schema","APP");
            do {
                var meta = (Map<?,?>)call("db_list_tables",args).get("meta");
                args.put("cursor",meta.get("next_cursor"));
            } while (args.get("cursor") != null);
            for (String table : List.of("ORDERS","ORG"))
                call("db_describe_table",Map.of("schema","APP","table",table));
            for (int i=0; i<101; i++) {
                var data = call("db_search_context",Map.of("query","部门 订单 金额")).get("data");
                assertThat(data.toString()).contains("APP.ORDERS","APP.ORG","订单金额","FOREIGN_KEY");
            }
            verify(db,times(1)).readSchema("APP");
            try (var files = Files.list(dir.resolve("calls"))) {
                var events = files.sorted().flatMap(path -> {
                    try { return Files.readAllLines(path).stream(); }
                    catch (java.io.IOException e) { throw new java.io.UncheckedIOException(e); }
                }).toList();
                assertThat(events).hasSize(115);
                var samples = events.subList(15,115).stream().mapToLong(line -> {
                    try { return mapper.readTree(line).path("durationMicros").asLong(); }
                    catch (java.io.IOException e) { throw new java.io.UncheckedIOException(e); }
                }).sorted().toArray();
                assertThat(samples[94]).isLessThan(100_000);
                Files.write(Path.of("target/metadata-benchmark.jsonl"),events);
            }
        } finally { catalog.close(); }
    }
}
