package com.dameng.mcp.metadata;

import com.dameng.mcp.adapter.JdbcResultReader;

import com.dameng.mcp.adapter.*;
import com.dameng.mcp.adapter.dameng.*;
import com.dameng.mcp.adapter.mysql.*;
import com.dameng.mcp.adapter.oracle.*;
import com.dameng.mcp.security.SqlSecurityValidator;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.*;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import java.util.*;

import static org.assertj.core.api.Assertions.*;

class CatalogReaderTest {
    @ParameterizedTest
    @ValueSource(strings={"mysql", "oracle", "dameng"})
    void catalogJoinsRespectConstraintPositionAndOwner(String type) {
        var ds = new DriverManagerDataSource("jdbc:h2:mem:" + type + ";DB_CLOSE_DELAY=-1;NON_KEYWORDS=POSITION");
        // Redirect MySQL's reserved INFORMATION_SCHEMA to our catalog fixture.
        var jdbc = new JdbcTemplate(ds) {
            @Override public void query(String sql, RowCallbackHandler handler, Object... args) {
                super.query(sql.replace("INFORMATION_SCHEMA.", "FIXTURE."), handler, args);
            }
        };
        var validator = new SqlSecurityValidator();
        DatabaseAdapter adapter;
        boolean mysql = type.equals("mysql");
        if (mysql) {
            adapter = new MysqlDatabaseAdapter(jdbc,new MysqlDialect(),validator,true, new JdbcResultReader(4096));
            jdbc.execute("CREATE SCHEMA FIXTURE");
            jdbc.execute("CREATE TABLE FIXTURE.TABLES AS SELECT * FROM (VALUES ('A','T','订单','BASE TABLE'),('B','T','客户','BASE TABLE')) v(TABLE_SCHEMA,TABLE_NAME,TABLE_COMMENT,TABLE_TYPE)");
            jdbc.execute("CREATE TABLE FIXTURE.COLUMNS AS SELECT TABLE_SCHEMA,TABLE_NAME,x.n COLUMN_NAME,'INT' DATA_TYPE,10 CHARACTER_MAXIMUM_LENGTH,0 NUMERIC_SCALE,'NO' IS_NULLABLE,'字段' COLUMN_COMMENT,NULL COLUMN_DEFAULT,x.p ORDINAL_POSITION FROM FIXTURE.TABLES CROSS JOIN (VALUES ('Z',1),('A',2)) x(n,p)");
            jdbc.execute("CREATE TABLE FIXTURE.TABLE_CONSTRAINTS AS SELECT 'A' TABLE_SCHEMA,'A' CONSTRAINT_SCHEMA,'T' TABLE_NAME,'FK' CONSTRAINT_NAME,'FOREIGN KEY' CONSTRAINT_TYPE");
            jdbc.execute("CREATE TABLE FIXTURE.KEY_COLUMN_USAGE AS SELECT 'A' TABLE_SCHEMA,'A' CONSTRAINT_SCHEMA,'T' TABLE_NAME,'FK' CONSTRAINT_NAME,n COLUMN_NAME,'B' REFERENCED_TABLE_SCHEMA,'T' REFERENCED_TABLE_NAME,r REFERENCED_COLUMN_NAME,p ORDINAL_POSITION FROM (VALUES ('A','Z',2),('Z','A',1)) v(n,r,p)");
        } else {
            adapter = type.equals("oracle") ? new OracleDatabaseAdapter(jdbc,new OracleDialect(),validator,true, new JdbcResultReader(4096))
                    : new DamengDatabaseAdapter(jdbc,new DamengDialect(),validator,true, new JdbcResultReader(4096));
            jdbc.execute("CREATE TABLE ALL_TABLES AS SELECT * FROM (VALUES ('A','T'),('B','T')) v(OWNER,TABLE_NAME)");
            jdbc.execute("CREATE TABLE ALL_TAB_COMMENTS AS SELECT OWNER,TABLE_NAME,'订单' COMMENTS FROM ALL_TABLES");
            jdbc.execute("CREATE TABLE ALL_TAB_COLUMNS AS SELECT OWNER,TABLE_NAME,n COLUMN_NAME,'INT' DATA_TYPE,10 DATA_LENGTH,0 DATA_SCALE,'N' NULLABLE,NULL DATA_DEFAULT,p COLUMN_ID FROM ALL_TABLES CROSS JOIN (VALUES ('Z',1),('A',2)) v(n,p)");
            jdbc.execute("CREATE TABLE ALL_COL_COMMENTS AS SELECT OWNER,TABLE_NAME,COLUMN_NAME,'字段' COMMENTS FROM ALL_TAB_COLUMNS");
            jdbc.execute("CREATE TABLE ALL_CONSTRAINTS AS SELECT 'A' OWNER,'T' TABLE_NAME,'FK' CONSTRAINT_NAME,'R' CONSTRAINT_TYPE,'B' R_OWNER,'PK' R_CONSTRAINT_NAME,'ENABLED' STATUS");
            jdbc.execute("CREATE TABLE ALL_CONS_COLUMNS AS SELECT * FROM (VALUES ('A','T','FK','A',2),('A','T','FK','Z',1),('B','T','PK','Z',2),('B','T','PK','A',1)) v(OWNER,TABLE_NAME,CONSTRAINT_NAME,COLUMN_NAME,POSITION)");
        }
        var a = adapter.readSchema("A");
        var b = adapter.readSchema("B");
        assertThat(a.tables()).hasSize(1);
        assertThat(a.tables().get(0).getColumns().get(0).isNullable()).isFalse();
        assertThat(a.keys()).containsExactly(new SchemaSnapshot.Key("A.T","FK","R",List.of("Z","A"),"B.T",List.of("A","Z")));
        var index = new MetadataIndex(List.of(a,b),mysql);
        String q = mysql ? "`" : "\"";
        assertThat(index.relationships(List.of("A.T","B.T"),2).toString())
                .contains("FOREIGN_KEY"," AND ",q+"A"+q+"."+q+"T"+q+"."+q+"Z"+q);
        jdbc.execute("DROP ALL OBJECTS");
    }
}
