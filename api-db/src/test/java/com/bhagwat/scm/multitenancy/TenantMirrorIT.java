package com.bhagwat.scm.multitenancy;

import com.bhagwat.scm.config.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** Needs a scratch database: API_DB_IT_JDBC_URL=jdbc:postgresql://localhost:5432/api_db_it */
@EnabledIfEnvironmentVariable(named = "API_DB_IT_JDBC_URL", matches = ".+")
class TenantMirrorIT {
    DriverManagerDataSource ds;
    JdbcTemplate jdbc;
    TenantMirror mirror;

    @BeforeEach void schemas() {
        ds = new DriverManagerDataSource(System.getenv("API_DB_IT_JDBC_URL"),
                System.getenv().getOrDefault("API_DB_IT_USER", System.getProperty("user.name")), System.getenv().getOrDefault("API_DB_IT_PASSWORD", ""));
        jdbc = new JdbcTemplate(ds);
        for (String s : List.of("tenant_mira", "tenant_mirb")) {
            jdbc.execute("DROP SCHEMA IF EXISTS " + s + " CASCADE");
            jdbc.execute("CREATE SCHEMA " + s);
            jdbc.execute("CREATE TABLE " + s + ".doc (doc_id varchar(20) PRIMARY KEY, amount bigint NOT NULL, body json, tags jsonb, version int)");
            jdbc.execute("CREATE TABLE " + s + ".line (doc_id varchar(20), line_no int, amount bigint, PRIMARY KEY (doc_id, line_no))");
            // an append-only table: any real update is refused
            jdbc.execute("CREATE FUNCTION " + s + ".no_update() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN "
                    + "IF current_setting('commart.mirror', true) = 'on' THEN RETURN NEW; END IF; RAISE EXCEPTION 'append-only'; END $$");
            jdbc.execute("CREATE TABLE " + s + ".frozen (id varchar(20) PRIMARY KEY, v int)");
            jdbc.execute("CREATE TRIGGER f BEFORE UPDATE ON " + s + ".frozen FOR EACH ROW EXECUTE FUNCTION " + s + ".no_update()");
        }
        mirror = new TenantMirror(ds, null);
        jdbc.update("DELETE FROM public.tenant_record_index WHERE tenant_id IN ('tenant_mira', 'tenant_mirb')");
        TenantContext.setTenantId("tenant-mira");
    }

    @AfterEach void clear() { TenantContext.clear(); }

    @Test void copiesInsertsAndUpdatesIntoTheOtherPartysSchema() {
        jdbc.update("INSERT INTO tenant_mira.doc VALUES ('D1', 500, '{\"a\":1}', '{\"b\":2}', 0)");
        assertEquals(1, mirror.copy("doc", "doc_id", "D1", List.of("tenant-mirb", "tenant_mira", "")));
        assertEquals(500L, jdbc.queryForObject("SELECT amount FROM tenant_mirb.doc WHERE doc_id = 'D1'", Long.class));
        jdbc.update("UPDATE tenant_mira.doc SET amount = 300, version = 1 WHERE doc_id = 'D1'");
        mirror.copy("doc", "doc_id", "D1", List.of("tenant_mirb"));
        assertEquals(Map.of("amount", 300L, "version", 1), jdbc.queryForMap("SELECT amount, version FROM tenant_mirb.doc WHERE doc_id = 'D1'"));
        assertEquals("{\"a\":1}", jdbc.queryForObject("SELECT body::text FROM tenant_mirb.doc", String.class));
    }

    @Test void compositeKeysAndRemoval() {
        jdbc.update("INSERT INTO tenant_mira.line VALUES ('D1', 1, 10), ('D1', 2, 20)");
        mirror.copy("line", TenantMirror.key("doc_id", "D1", "line_no", 2), List.of("tenant_mirb"));
        assertEquals(List.of(20L), jdbc.queryForList("SELECT amount FROM tenant_mirb.line", Long.class));
        mirror.remove("line", TenantMirror.key("doc_id", "D1", "line_no", 2), List.of("tenant_mirb"));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM tenant_mirb.line", Integer.class));
    }

    @Test void childTreesAreReplacedSoRemovedLinesDisappearAndForeignKeysHold() {
        for (String sc : List.of("tenant_mira", "tenant_mirb")) {
            jdbc.execute("CREATE TABLE " + sc + ".tier (doc_id varchar(20), line_no int, tier int, PRIMARY KEY (doc_id, line_no, tier), "
                    + "FOREIGN KEY (doc_id, line_no) REFERENCES " + sc + ".line (doc_id, line_no))");
        }
        jdbc.update("INSERT INTO tenant_mira.line VALUES ('D1', 1, 10), ('D1', 2, 20), ('D9', 1, 99)");
        jdbc.update("INSERT INTO tenant_mira.tier VALUES ('D1', 1, 1), ('D1', 2, 1), ('D1', 2, 2)");
        List<TenantMirror.Part> tree = List.of(new TenantMirror.Part("line", "doc_id = ?", List.of("D1")),
                new TenantMirror.Part("tier", "doc_id IN (SELECT doc_id FROM {schema}.line WHERE doc_id = ?)", List.of("D1")));
        mirror.replaceChildren(tree, List.of("tenant_mirb"));
        jdbc.update("DELETE FROM tenant_mira.tier WHERE line_no = 2");
        jdbc.update("DELETE FROM tenant_mira.line WHERE doc_id = 'D1' AND line_no = 2");
        mirror.replaceChildren(tree, List.of("tenant_mirb"));
        assertEquals(List.of(10L), jdbc.queryForList("SELECT amount FROM tenant_mirb.line ORDER BY line_no", Long.class));
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM tenant_mirb.tier", Integer.class));
    }

    @Test void theDirectoryKnowsWhichTenantsHoldARecord() {
        jdbc.update("INSERT INTO tenant_mira.doc VALUES ('D7', 1, null, null, 0)");
        mirror.copy("doc", "doc_id", "D7", List.of("tenant_mirb"));
        assertEquals(List.of("tenant_mira", "tenant_mirb"), mirror.holders("doc", "D7"));
        mirror.remove("doc", Map.of("doc_id", "D7"), List.of("tenant_mirb"));
        assertEquals(List.of("tenant_mira"), mirror.holders("doc", "D7"));
    }

    @Test void guardedTablesAcceptTheMirrorButNotABusinessUpdate() {
        jdbc.update("INSERT INTO tenant_mira.frozen VALUES ('F1', 1)");
        mirror.copy("frozen", "id", "F1", List.of("tenant_mirb"));
        assertDoesNotThrow(() -> mirror.copy("frozen", "id", "F1", List.of("tenant_mirb")), "unchanged copy");
        jdbc.execute("ALTER TABLE tenant_mira.frozen DISABLE TRIGGER f");
        jdbc.update("UPDATE tenant_mira.frozen SET v = 2");
        assertDoesNotThrow(() -> mirror.copy("frozen", "id", "F1", List.of("tenant_mirb")), "status moves forward through the mirror");
        assertEquals(2, jdbc.queryForObject("SELECT v FROM tenant_mirb.frozen", Integer.class));
        assertThrows(Exception.class, () -> jdbc.update("UPDATE tenant_mirb.frozen SET v = 3"), "the flag is off again after the copy");
    }

    @Test void theCopyCommitsOrRollsBackWithTheOriginal() {
        TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        assertThrows(RuntimeException.class, () -> tx.executeWithoutResult(s -> {
            jdbc.update("INSERT INTO tenant_mira.doc VALUES ('D2', 1, null, null, 0)");
            mirror.copy("doc", "doc_id", "D2", List.of("tenant_mirb"));
            throw new RuntimeException("business failure after the copy");
        }));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM tenant_mirb.doc WHERE doc_id = 'D2'", Integer.class));
    }

    @Test void needsACurrentTenant() {
        TenantContext.clear();
        assertThrows(IllegalStateException.class, () -> mirror.copy("doc", "doc_id", "D1", List.of("tenant_mirb")));
    }
}
