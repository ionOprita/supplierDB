package ro.sellfluence.db;

import ch.claudio.db.DB;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import ro.sellfluence.db.versions.EmagMirrorDBVersion55;
import ro.sellfluence.db.versions.EmagMirrorDBVersion56;
import ro.sellfluence.db.versions.EmagMirrorDBVersion57;
import ro.sellfluence.db.versions.EmagMirrorDBVersion59;
import ro.sellfluence.db.versions.EmagMirrorDBVersion61;
import ro.sellfluence.db.versions.EmagMirrorDBVersion62;
import ro.sellfluence.db.versions.EmagMirrorDBVersion63;
import ro.sellfluence.db.versions.EmagMirrorDBVersion67;

import java.sql.DriverManager;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.List;
import java.util.Properties;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class StockImportTrashIntegrationTest {
    @Test
    void restorePreservesFinalizationAndExpiredDossiersStayDeletedAfterSheetSync() throws Exception {
        var url = System.getenv("ADS_TEST_DB_URL");
        assumeTrue(url != null && !url.isBlank(), "Requires a disposable PostgreSQL database");
        var props = new Properties();
        if (System.getenv("ADS_TEST_DB_USER") != null) props.setProperty("user", System.getenv("ADS_TEST_DB_USER"));
        if (System.getenv("ADS_TEST_DB_PASSWORD") != null) props.setProperty("password", System.getenv("ADS_TEST_DB_PASSWORD"));
        var schema = "import_trash_" + UUID.randomUUID().toString().replace("-", "");
        try (var conn = DriverManager.getConnection(url, props); var sql = conn.createStatement()) {
            sql.execute("CREATE SCHEMA " + schema);
            try {
                conn.setSchema(schema);
                sql.execute("CREATE TABLE vendor(vendor_group text,company_name text)");
                sql.execute("INSERT INTO vendor VALUES ('S','Firm S'),('K','Firm K')");
                EmagMirrorDBVersion55.version55(conn);
                EmagMirrorDBVersion56.version56(conn);
                EmagMirrorDBVersion57.version57(conn);
                EmagMirrorDBVersion59.version59(conn);
                EmagMirrorDBVersion61.installImportPlans(conn);
                EmagMirrorDBVersion62.version62(conn);
                EmagMirrorDBVersion63.version63(conn);
                EmagMirrorDBVersion67.version67(conn);
                var config = new HikariConfig();
                config.setJdbcUrl(url);
                config.setDataSourceProperties(props);
                config.setSchema(schema);
                try (var pool = new HikariDataSource(config)) {
                    var db = new DB(pool);
                    var table = new StockImportTable(db);
                    var trash = table.trash();
                    var input = List.of(new StockImport.Source("55", 10, "fingerprint", StockImportWorkflowTest.received("55")));
                    var writeSheet = (DB.TxFunction<StockImport.Reconcile>) c ->
                            StockImportTable.reconcile(c, "S", "workbook", 1, input, true);
                    assertEquals(1, db.writeTX(writeSheet).inserted());
                    var original = table.list("S").getFirst();
                    var id = original.id();
                    var closed = table.setFinalized("S", id, original.revision(), "Alex", true);
                    assertThrows(StockImportTable.Conflict.class, () -> trash.delete("S", id, original.revision(), "Ana"));
                    assertThrows(StockImportTable.NotFound.class, () -> trash.delete("K", id, closed.document().revision(), "Ana"));
                    var deleted = trash.delete("S", id, closed.document().revision(), "Ana");
                    assertEquals("55", deleted.reference());
                    assertEquals("Ana", deleted.deletedBy());
                    assertTrue(deleted.finalized());
                    assertEquals(Instant.parse(deleted.deletedAt()).atZone(ZoneId.of("Europe/Bucharest")).plusMonths(3).toInstant(),
                            Instant.parse(deleted.expiresAt()));
                    assertEquals(List.of(deleted), trash.list("S"));
                    assertTrue(trash.list("K").isEmpty());
                    assertTrue(table.list("S").isEmpty());
                    assertThrows(StockImportTable.NotFound.class, () -> table.get("S", id));
                    assertThrows(StockImportTable.Conflict.class, () -> table.save("S", input.getFirst().document()));
                    assertEquals(1, db.writeTX(writeSheet).unchanged());
                    assertEquals(0, trash.purgeExpired());
                    var restored = trash.restore("S", id, deleted.revision());
                    assertEquals(closed.document().version(id, deleted.revision() + 1), restored.document());
                    assertEquals(closed.calculation().workflow(), restored.calculation().workflow());
                    assertTrue(trash.list("S").isEmpty());
                    var deletedAgain = trash.delete("S", id, restored.document().revision(), "Ana");
                    var createKey = UUID.randomUUID();
                    var draft = new StockImport.Document(null, 0, null, null, null, null, null);
                    var fromRegister = table.create("S", draft, createKey).document();
                    trash.delete("S", fromRegister.id(), fromRegister.revision(), "Ana");
                    var month = YearMonth.now(ZoneId.of("Europe/Bucharest")).toString();
                    sql.execute("""
                            INSERT INTO stock_category VALUES ('S',1,'Trimmers',1,
                                '{"firstMonth":"%s","lastMonth":"%s","delayDays":0,"startAfterDays":5,
                                  "products":[{"name":"Trimmer","pnk":"TRIM","withdrawn":false,"months":{}}],"marketUnits":{}}')
                            """.formatted(month, month));
                    var categoryRequest = new StockCategoryTable.ShipmentRequest("TRIM", month, 100L, UUID.randomUUID(), null);
                    var categories = new StockCategoryTable(db);
                    var fromCategory = categories.createShipment("S", 1, categoryRequest, "Ana");
                    trash.delete("S", fromCategory.id(), 1, "Ana");
                    sql.execute("UPDATE stock_import SET deleted_at=now()-interval '4 months', expires_at=now()-interval '1 month'");
                    assertThrows(StockImportTable.NotFound.class, () -> trash.restore("S", id, deletedAgain.revision()));
                    assertTrue(trash.list("S").isEmpty());
                    assertEquals(3, trash.purgeExpired());
                    assertEquals(0, trash.purgeExpired());
                    assertEquals(1, db.writeTX(writeSheet).unchanged());
                    assertTrue(table.list("S").isEmpty());
                    assertThrows(StockImportTable.Conflict.class, () -> table.create("S", draft, createKey));
                    assertThrows(StockImportTable.Conflict.class, () -> categories.createShipment("S", 1, categoryRequest, "Ana"));
                    try (var rows = sql.executeQuery("SELECT count(*) FROM stock_import_line")) {
                        assertTrue(rows.next());
                        assertEquals(0, rows.getInt(1));
                    }
                }
            } finally { sql.execute("DROP SCHEMA " + schema + " CASCADE"); }
        }
    }
}
