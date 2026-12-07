package ro.sellfluence.app;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ro.sellfluence.db.versions.EmagMirrorDBVersion57;
import ro.sellfluence.db.versions.EmagMirrorDBVersion60;
import ro.sellfluence.db.versions.EmagMirrorDBVersion61;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.Properties;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static ro.sellfluence.app.ImportStockCategoriesFromSnapshot.*;

class ImportStockCategoriesFromSnapshotTest {
    @TempDir Path temp;

    private static final String PRODUCT = """
            {"name":"Trimmer","company":"Demo","pnk":"A","withdrawn":false,
             "months":{"2026-03":{"imports":10,"withdrawals":-2,"offset":0.5}}}
            """;
    private static final String SOURCE = """
            {"firstMonth":"2026-01","lastMonth":"2026-12","startAfterDays":5,"delayDays":0.5,
             "marketUnits":{"2026-03":100},"products":[%s]}
            """.formatted(PRODUCT);
    private static final String TAB = """
            {"sheetId":123,"title":"Trimmers","position":3,"source":%s}
            """.formatted(SOURCE);

    private ImportStockCategoriesFromSnapshot.Snapshot book(String tabs) throws Exception {
        var path = temp.resolve("categories.json");
        Files.writeString(path, "{\"group\":\"S\",\"spreadsheetId\":\"book_1\",\"categories\":[" + tabs + "]}");
        return readSnapshot(path);
    }

    @Test
    void requiresAnExplicitFileAndDefaultsToReadOnly() {
        assertEquals(new Options("emagLocal", Path.of("data.json"), false), options("--snapshot=data.json"));
        assertEquals(new Options("fixture", Path.of("data.json"), true),
                options("--db=fixture", "--snapshot=data.json", "--apply"));
        assertThrows(IllegalArgumentException.class, () -> options("--apply"));
        assertThrows(IllegalArgumentException.class, () -> options("--snapshot="));
        assertThrows(IllegalArgumentException.class, () -> options("--snapshot=data.json","--apply","--dry-run"));
        assertThrows(IllegalArgumentException.class, () -> options("--snapshot=data.json","--apply","--apply"));
    }

    @Test
    void validatesSourceOrderDatesNumbersAndKeysBeforeConnecting() throws Exception {
        var snapshot = book(TAB);
        assertEquals(1, snapshot.categories().getFirst().productCount());
        assertTrue(snapshot.categories().getFirst().sourceJson().contains("\"spreadsheetId\":\"book_1\""));
        assertThrows(IllegalArgumentException.class, () -> book(TAB + "," + TAB));
        assertThrows(IllegalArgumentException.class, () -> book(TAB.replace(PRODUCT, PRODUCT + "," + PRODUCT)));
        assertThrows(IllegalArgumentException.class, () -> book(TAB.replace("2026-12", "2025-12")));
        assertThrows(IllegalArgumentException.class, () -> book(TAB.replace("2026-03", "2026-13")));
        assertThrows(IllegalArgumentException.class, () -> book(TAB.replace("2026-03", "2027-01")));
        assertThrows(IllegalArgumentException.class, () -> book(TAB.replace("0.5", "\"NaN\"")));
        assertThrows(IllegalArgumentException.class, () -> book(TAB.replace("\"imports\":10", "\"imports\":\"10\"")));
        assertThrows(IllegalArgumentException.class, () -> book(TAB.replace("\"startAfterDays\":5,", "")));
        assertThrows(IllegalArgumentException.class, () -> book(TAB.replace("\"firstMonth\"", "\"spreadsheetId\":\"other\",\"firstMonth\"")));
        assertThrows(RuntimeException.class, () -> book(TAB.replace("\"position\":3", "\"position\":3,\"position\":2")));
        assertThrows(RuntimeException.class, () -> book(TAB.replace("\"position\":3", "\"position\":2.5")));
    }

    @Test
    void dryRunIdempotenceObservationsAndWorkbookConflicts() throws Exception {
        String url = System.getenv("ADS_TEST_DB_URL");
        assumeTrue(url != null && !url.isBlank(), "Requires a disposable PostgreSQL database");
        var credentials = new Properties();
        if (System.getenv("ADS_TEST_DB_USER") != null) credentials.setProperty("user", System.getenv("ADS_TEST_DB_USER"));
        if (System.getenv("ADS_TEST_DB_PASSWORD") != null) credentials.setProperty("password", System.getenv("ADS_TEST_DB_PASSWORD"));
        try (var db = DriverManager.getConnection(url, credentials)) {
            db.setAutoCommit(false);
            try (var st = db.createStatement()) {
                var schema = "category_import_" + UUID.randomUUID().toString().replace("-", "");
                st.execute("CREATE SCHEMA " + schema);
                st.execute("SET LOCAL search_path TO " + schema);
                EmagMirrorDBVersion57.version57(db);
                var initial = book(TAB + "," + TAB.replace("123", "124").replace("Trimmers", "Backup"));
                assertEquals(new Result(2,0,0,0), reconcile(db, initial, false));
                assertEquals("0", scalar(db, "SELECT count(*) FROM stock_category"));
                assertEquals(new Result(2,0,0,0), reconcile(db, initial, true));
                st.executeUpdate("""
                        INSERT INTO stock_category_observation (vendor_group,sheet_id,pnk,month,observed_sales,
                            sales_measured_on,db_sales_at_measurement,observed_closing_stock,revision,observed_by)
                        VALUES ('S',123,'A','2026-03-01',6,'2026-03-30',4,11,2,'employee')
                        """);
                EmagMirrorDBVersion61.installImportPlans(db);
                assertEquals("0", scalar(db, "SELECT count(planned_imports) FROM stock_category_observation"));
                st.executeUpdate("""
                        UPDATE stock_category_observation SET planned_imports=25, planned_by='planner',
                            planned_at=CURRENT_TIMESTAMP, revision=3 WHERE sheet_id=123
                        """);
                EmagMirrorDBVersion60.version60(db);
                assertEquals("0", scalar(db, "SELECT count(offset_override) FROM stock_category_observation"));
                st.executeUpdate("""
                        UPDATE stock_category_observation SET offset_override=-4, offset_by='adjuster',
                            offset_at=CURRENT_TIMESTAMP, revision=4 WHERE sheet_id=123
                        """);
                var ctid = scalar(db, "SELECT ctid FROM stock_category WHERE sheet_id=123");
                var equivalent = book(TAB.replace("\"imports\":10,\"withdrawals\":-2", "\"withdrawals\":-2,\"imports\":10.00"));
                assertEquals(new Result(0,0,1,1), reconcile(db, equivalent, true));
                assertEquals(ctid, scalar(db,"SELECT ctid FROM stock_category WHERE sheet_id=123"));
                var changed = book(TAB.replace("Trimmers", "Trimmere noi").replace("imports\":10", "imports\":11"));
                assertEquals(new Result(0,1,0,1), reconcile(db, changed, false));
                assertEquals("Trimmers", scalar(db, "SELECT title FROM stock_category WHERE sheet_id=123"));
                assertEquals(new Result(0,1,0,1), reconcile(db, changed, true));
                assertEquals("Trimmere noi", scalar(db, "SELECT title FROM stock_category WHERE sheet_id=123"));
                assertEquals("Backup", scalar(db, "SELECT title FROM stock_category WHERE sheet_id=124"));
                assertEquals("6,2026-03-30,4,11,4,employee,25,planner,-4,adjuster", scalar(db, """
                        SELECT concat_ws(',',observed_sales,sales_measured_on,db_sales_at_measurement,
                                           observed_closing_stock,revision,observed_by,planned_imports,planned_by,
                                           offset_override,offset_by)
                        FROM stock_category_observation WHERE sheet_id=123
                        """));
                var collision = new Snapshot("S", "other_book", book(TAB.replace("123","125") + "," + TAB).categories());
                var beforeConflict = db.setSavepoint();
                assertThrows(IllegalStateException.class, () -> reconcile(db, collision, true));
                db.rollback(beforeConflict);
                assertEquals("2", scalar(db,"SELECT count(*) FROM stock_category"));
            } finally {
                db.rollback();
            }
        }
    }

    private static String scalar(Connection db, String sql) throws Exception {
        try (var st = db.createStatement(); var rs = st.executeQuery(sql)) {
            assertTrue(rs.next());
            return rs.getString(1);
        }
    }
}
