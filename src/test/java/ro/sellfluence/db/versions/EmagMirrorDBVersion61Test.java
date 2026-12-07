package ro.sellfluence.db.versions;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Properties;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class EmagMirrorDBVersion61Test {
    private Connection db;

    @BeforeEach
    void prepareCategoryAndImport() throws SQLException {
        var url = System.getenv("ADS_TEST_DB_URL");
        assumeTrue(url != null && !url.isBlank(), "Requires a disposable PostgreSQL database");
        var credentials = new Properties();
        if (System.getenv("ADS_TEST_DB_USER") != null) credentials.setProperty("user", System.getenv("ADS_TEST_DB_USER"));
        if (System.getenv("ADS_TEST_DB_PASSWORD") != null) credentials.setProperty("password", System.getenv("ADS_TEST_DB_PASSWORD"));
        db = DriverManager.getConnection(url,credentials);
        db.setAutoCommit(false);
        var schema = "stock_v61_" + UUID.randomUUID().toString().replace("-","");
        execute("CREATE SCHEMA " + schema);
        db.setSchema(schema);
        EmagMirrorDBVersion55.version55(db);
        EmagMirrorDBVersion57.version57(db);
        execute("""
                INSERT INTO stock_import(id, vendor_group, revision, fields) VALUES (gen_random_uuid(),'S',5,'{}');
                INSERT INTO stock_category VALUES ('S',1,'Category',0,
                    '{"firstMonth":"2026-01","lastMonth":"2026-12","marketUnits":{},"products":[]}');
                INSERT INTO stock_category_observation(vendor_group,sheet_id,pnk,month,revision,observed_by,observed_closing_stock)
                    VALUES ('S',1,'sample','2026-01-01',6,'observer',25)
                """);
    }

    @AfterEach
    void rollback() throws SQLException {
        if (db != null) try (var connection = db) { connection.rollback(); }
    }

    @Test
    void masterTrackingRegistrationsSurviveAndPlansAcceptAuditedClears() throws SQLException {
        EmagMirrorDBVersion59.version59(db);
        execute("""
                INSERT INTO stock_tracking_reference(id,provider,kind,number,carrier_hint,external_id,state,delivered_on)
                    VALUES(gen_random_uuid(),'17TRACK','AWB','test-number','','remote-registration','COMPLETE','2026-02-01');
                UPDATE stock_import SET tracking_reference_id=(SELECT id FROM stock_tracking_reference),
                    tracking_bound_on='2026-01-10', tracking_auto_arrival='2026-02-01', fields='{"arrivalDate":"2026-02-01"}'
                """);
        EmagMirrorDBVersion60.version60(db);
        EmagMirrorDBVersion61.version61(db);
        EmagMirrorDBVersion61.version61(db);
        assertEquals("remote-registration:5:2026-02-01", value("""
                SELECT concat_ws(':',r.external_id,i.revision,i.fields->>'arrivalDate')
                FROM stock_import i JOIN stock_tracking_reference r ON r.id=i.tracking_reference_id
                """));
        reject("23503","UPDATE stock_import SET tracking_reference_id=gen_random_uuid()");
        assertEquals("25",value("SELECT observed_closing_stock FROM stock_category_observation"));
        execute("""
                INSERT INTO stock_category_observation(vendor_group,sheet_id,pnk,month,revision,planned_by,planned_at)
                    VALUES ('S',1,'plan-only','2026-02-01',1,'planner',now())
                """);
        reject("23514","UPDATE stock_category_observation SET planned_imports=-1");
        reject("23514","UPDATE stock_category_observation SET observed_sales=1,sales_measured_on=now() WHERE pnk='plan-only'");
        reject("23514","UPDATE stock_category_observation SET planned_imports=10 WHERE pnk='sample'");
        reject("23514","UPDATE stock_category_observation SET offset_by='employee' WHERE pnk='sample'");
    }

    @Test
    void releasedStockVersion60RetainsSignedOverridesAndAddsAnEmptyTrackingRegistry() throws SQLException {
        EmagMirrorDBVersion61.installImportPlans(db); // Released stock v59.
        execute("UPDATE stock_category_observation SET planned_imports=12,planned_by='planner',planned_at=now()");
        EmagMirrorDBVersion60.version60(db);
        execute("UPDATE stock_category_observation SET offset_override=-4,offset_by='adjuster',offset_at=now()");
        EmagMirrorDBVersion61.version61(db);
        EmagMirrorDBVersion61.version61(db);
        assertEquals("6:25:12:planner:-4:adjuster",value("""
                SELECT concat_ws(':',revision,observed_closing_stock,planned_imports,planned_by,offset_override,offset_by)
                FROM stock_category_observation
                """));
        assertEquals("0",value("SELECT count(*) FROM stock_tracking_reference"));
        assertEquals("0",value("SELECT count(tracking_reference_id) FROM stock_import"));
    }

    @Test
    void incompleteOrConflictingFootprintsFailInsteadOfRecordingAFalseUpgrade() throws SQLException {
        EmagMirrorDBVersion59.version59(db);
        EmagMirrorDBVersion60.version60(db);
        var original = db.setSavepoint();
        execute("ALTER TABLE stock_category_observation ADD COLUMN planned_imports BIGINT");
        assertThrows(SQLException.class,() -> EmagMirrorDBVersion61.version61(db));
        db.rollback(original);
        execute("ALTER TABLE stock_import DROP COLUMN tracking_bound_on");
        assertTrue(assertThrows(SQLException.class,() -> EmagMirrorDBVersion61.version61(db)).getMessage().contains("tracking"));
        db.rollback(original);
        execute("DROP TABLE stock_tracking_reference CASCADE");
        assertTrue(assertThrows(SQLException.class,() -> EmagMirrorDBVersion61.version61(db)).getMessage().contains("tracking"));
        db.rollback(original);
        EmagMirrorDBVersion61.version61(db);
    }

    private void reject(String state, String sql) throws SQLException {
        var before = db.setSavepoint();
        assertEquals(state,assertThrows(SQLException.class,() -> execute(sql)).getSQLState());
        db.rollback(before);
    }

    private void execute(String sql) throws SQLException {
        try (var s = db.createStatement()) { s.execute(sql); }
    }

    private String value(String sql) throws SQLException {
        try (var s = db.createStatement(); var rows = s.executeQuery(sql)) { assertTrue(rows.next()); return rows.getString(1); }
    }
}
