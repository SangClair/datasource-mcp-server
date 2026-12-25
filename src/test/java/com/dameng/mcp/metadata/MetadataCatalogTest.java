package com.dameng.mcp.metadata;

import com.dameng.mcp.adapter.*;
import com.dameng.mcp.config.DataSourceProperties;
import com.dameng.mcp.metadata.SchemaSnapshot.Key;
import com.dameng.mcp.model.*;
import com.dameng.mcp.security.SqlSecurityValidator;
import com.dameng.mcp.service.*;
import org.junit.jupiter.api.*;
import org.springframework.mock.web.MockHttpServletRequest;
import com.dameng.mcp.web.DataSourceController;
import java.util.concurrent.*;
import java.time.Duration;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class MetadataCatalogTest {
    @TempDir Path dir;
    final DataSourceRegistry registry = new DataSourceRegistry();
    final DatabaseAdapter db = mock(DatabaseAdapter.class);
    final MetadataProperties properties = new MetadataProperties();
    MetadataCatalog catalog;

    static TableDefinition table(String schema, String name, String comment, int columns) {
        var table = new TableDefinition();
        table.setSchemaName(schema);
        table.setTableName(name);
        table.setComments(comment);
        table.setColumns(IntStream.range(0, columns).mapToObj(i -> {
            var c = new ColumnInfo();
            c.setColumnName(i == 0 ? "ID" : "FIELD_" + i);
            c.setDataType("NUMBER");
            c.setComments(i == 0 ? "主键" : "普通字段" + i);
            return c;
        }).toList());
        return table;
    }

    static Key fk(String from, String to) {
        return new Key(from, from + "_" + to, "R", List.of("FIELD_2", "FIELD_1"),
                to, List.of("ID", "FIELD_1"));
    }

    static void register(DataSourceRegistry registry, DatabaseAdapter db, String url) {
        var config = new DataSourceProperties.DataSourceItem();
        config.setType("dameng");
        config.setUrl(url);
        config.setUsername("app");
        config.setName("main");
        registry.register("main", db, null, config);
    }

    @BeforeEach void setup() {
        properties.setPath(dir.resolve("index").toString());
        properties.setAutoServer(false);
        register(registry, db, "jdbc:dm://one");
        when(db.listSchemas()).thenReturn(List.of("APP", "B"));
        var order = table("APP", "BIZ_ORDER", "订单", 6);
        order.getColumns().get(5).setComments("交易金额");
        when(db.readSchema("APP")).thenReturn(new SchemaSnapshot("APP", List.of(order,
                table("APP","LINK","中间",3), table("APP","DEPT","部门",3)),
                List.of(new Key("APP.BIZ_ORDER","PK","P",List.of("ID"),null,List.of()),
                        new Key("APP.BIZ_ORDER","UQ","U",List.of("FIELD_4"),null,List.of()),
                        fk("APP.BIZ_ORDER","APP.LINK"), fk("APP.LINK","APP.DEPT"))));
        when(db.readSchema("B")).thenReturn(new SchemaSnapshot("B", List.of(table("B","DEPT","部门",3)), List.of()));
        catalog = new MetadataCatalog(registry, properties, new SnapshotStore(properties));
    }

    @AfterEach void stop() { catalog.close(); }

    @Test void searchKeepsKeysMatchesAndBridge() {
        var result = catalog.search(null,"APP","订单 部门 金额",3,1,2);
        assertThat(result).containsEntry("truncated", true).containsEntry("stale",false);
        assertThat(result.get("tables").toString()).contains("APP.LINK","primary_key=[ID]","unique_keys",
                "FIELD_5=NUMBER 交易金额","FIELD_2").doesNotContain("B.DEPT");
        assertThat((List<?>)result.get("relations")).hasSize(2);
        assertThat(catalog.search(null,null,"order",1,1,0).toString()).contains("APP.BIZ_ORDER");
        assertThat(catalog.search(null,null,"不存在",1,1,0).get("tables")).isEqualTo(List.of());
        assertThat(catalog.relationships(null,List.of("APP.DEPT","B.DEPT"),3).toString()).contains("found=false");
        verify(db,times(1)).listSchemas();
    }

    @Test void coldFailureFallsBackAndCanRecover() {
        doThrow(new IllegalStateException()).when(db).listSchemas();
        var service = new DatabaseMetadataService(registry,catalog,new SqlSecurityValidator());
        service.listTableRecords(null,"APP");
        verify(db).listTables("APP");
        assertThat(catalog.status(null)).containsEntry("state","failed").containsEntry("stale",true);
        verify(db,times(1)).listSchemas();
        doReturn(List.of("APP")).when(db).listSchemas();
        assertThat(catalog.refresh(null)).containsEntry("state","ready");
    }

    @Test void restartDdlAndReplacement() {
        assertThat(catalog.status(null)).containsEntry("persisted", true);
        catalog.close();
        catalog = new MetadataCatalog(registry, properties, new SnapshotStore(properties));
        assertThat(catalog.status(null)).containsEntry("table_count",4);
        verify(db,times(1)).listSchemas();
        when(db.executeRaw(anyString())).thenThrow(new IllegalStateException("ddl failed")).thenReturn(true);
        var service = new DatabaseWriteService(registry, new SqlSecurityValidator());
        String sql = "ALTER TABLE APP.DEPT ADD NOTE VARCHAR(40)";
        assertThatThrownBy(() -> service.executeSqlRecord("main", sql)).hasMessage("ddl failed");
        catalog.status("main");
        verify(db,times(1)).listSchemas();
        service.executeSqlRecord("main", sql);
        catalog.status("main");
        verify(db,times(2)).listSchemas();
        registry.unregister("main");
        var next = mock(DatabaseAdapter.class);
        register(registry,next,"jdbc:dm://two");
        assertThat(catalog.status(null)).containsEntry("table_count",0);
        verify(next).listSchemas();
    }

    @Test void whitelistAndFallback() {
        properties.setSchemas(Map.of("main", List.of("APP")));
        var service = new DatabaseMetadataService(registry, catalog, new SqlSecurityValidator());
        assertThat(service.listTableRecords(null,"APP")).hasSize(3);
        assertThat(service.describeTableRecord(null,"APP","DEPT").getComments()).isEqualTo("部门");
        verify(db,never()).describeTable(anyString(),anyString());
        service.listTableRecords(null,"B");
        verify(db,never()).readSchema("B");
        verify(db).listTables("B");
        when(db.listSchemas()).thenThrow(new IllegalStateException());
        assertThatThrownBy(() -> catalog.refresh(null)).isInstanceOf(IllegalStateException.class);
        assertThat(catalog.search(null,null,"部门",5,12,2)).containsEntry("stale",true).containsEntry("state","failed");
        service.describeTableRecord(null,"APP","DEPT");
        verify(db).describeTable("APP","DEPT");
        doReturn(List.of("APP")).when(db).listSchemas();
        assertThat(catalog.refresh(null)).containsEntry("stale",false);
    }

    @Test void refreshEndpointRequiresConfiguredToken() {
        var settings = new DataSourceProperties();
        settings.getWeb().setAccessToken("test");
        var controller = new DataSourceController(mock(DataSourceManager.class),settings,catalog);
        var request = new MockHttpServletRequest();
        assertThat(controller.refreshMetadata("main",request).isSuccess()).isFalse();
        verify(db,never()).listSchemas();
        request.addHeader("X-Access-Token","test");
        assertThat(controller.refreshMetadata("main",request).getData()).containsEntry("table_count",4);
        verify(db).listSchemas();
    }

    @Test void prewarmAndScheduledRefresh() {
        catalog.close();
        properties.setPrewarm(true);
        properties.setRefreshInterval(Duration.ofSeconds(1));
        catalog = new MetadataCatalog(registry,properties,new SnapshotStore(properties));
        catalog.start();
        verify(db,timeout(5000).atLeast(2)).readSchema("APP");
    }

    @Test void removalDuringScanDoesNotRestoreOldSnapshot() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        doAnswer(invocation -> {
            started.countDown();
            if (!finish.await(5,TimeUnit.SECONDS)) throw new IllegalStateException();
            return new SchemaSnapshot("APP",List.of(table("APP","OLD","旧",3)),List.of());
        }).when(db).readSchema("APP");
        var inFlight = CompletableFuture.supplyAsync(() -> catalog.search(null,null,"旧",5,12,2));
        try {
            assertThat(started.await(5,TimeUnit.SECONDS)).isTrue();
            registry.unregister("main");
            var next = mock(DatabaseAdapter.class);
            register(registry,next,"jdbc:dm://one");
            assertThat(catalog.status(null)).containsEntry("table_count",0);
            verify(next).listSchemas();
        } finally {
            finish.countDown();
        }
        assertThatThrownBy(inFlight::join).hasCauseInstanceOf(IllegalStateException.class);
    }

    @Test void changedScopeAndChangedIdentityNeverReuseThePriorSnapshot() {
        assertThat(catalog.status(null)).containsEntry("table_count",4);
        catalog.close();
        properties.setSchemas(Map.of("main",List.of("APP")));
        catalog = new MetadataCatalog(registry,properties,new SnapshotStore(properties));
        assertThat(catalog.status(null)).containsEntry("table_count",3);
        catalog.close();
        var other = new DataSourceRegistry();
        var otherDb = mock(DatabaseAdapter.class);
        register(other,otherDb,"jdbc:dm://new-host");
        catalog = new MetadataCatalog(other,properties,new SnapshotStore(properties));
        assertThat(catalog.status(null)).containsEntry("table_count",0);
        verify(otherDb).listSchemas();
    }

    @Test void equalPathsCycleAndDepth() {
        var graph = new ForeignKeys(false);
        for (String bridge : List.of("A.B","A.C")) {
            graph.add(fk("A.A",bridge));
            graph.add(fk(bridge,"B.D"));
        }
        graph.add(fk("A.B","A.C"));
        Set<String> allowed = Set.of("A.A","A.B","A.C","B.D");
        assertThat(graph.paths("B.D","A.A",1,8,allowed)).isEmpty();
        assertThat(graph.paths("B.D","A.A",3,8,allowed)).hasSize(2).allSatisfy(p -> assertThat(p).hasSize(2));
    }
}
