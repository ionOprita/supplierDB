package ro.sellfluence.db;

import org.junit.jupiter.api.Test;
import ro.sellfluence.db.ProfitCalculatorTable.CategoryProduct;
import ro.sellfluence.db.versions.EmagMirrorDBVersion55;
import ro.sellfluence.db.versions.EmagMirrorDBVersion56;
import ro.sellfluence.db.versions.EmagMirrorDBVersion57;
import ro.sellfluence.db.versions.EmagMirrorDBVersion59;
import ro.sellfluence.db.versions.EmagMirrorDBVersion60;
import ro.sellfluence.db.versions.EmagMirrorDBVersion61;
import ro.sellfluence.db.versions.EmagMirrorDBVersion62;
import ro.sellfluence.db.versions.EmagMirrorDBVersion63;
import ro.sellfluence.db.versions.EmagMirrorDBVersion64;
import ro.sellfluence.db.versions.EmagMirrorDBVersion65;
import ro.sellfluence.db.versions.EmagMirrorDBVersion66;
import ro.sellfluence.db.versions.EmagMirrorDBVersion67;

import java.math.BigDecimal;
import java.sql.DriverManager;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class ProfitCalculatorStockTableIntegrationTest {
    @Test
    void selectsTheOldestUnsoldLotAndReconcilesOnlyReceiptsThroughToday() throws Exception {
        var url = System.getenv("ADS_TEST_DB_URL");
        assumeTrue(url != null && !url.isBlank());
        var properties = new Properties();
        if (System.getenv("ADS_TEST_DB_USER") != null) properties.setProperty("user", System.getenv("ADS_TEST_DB_USER"));
        if (System.getenv("ADS_TEST_DB_PASSWORD") != null) properties.setProperty("password", System.getenv("ADS_TEST_DB_PASSWORD"));
        try (var db = DriverManager.getConnection(url, properties); var sql = db.createStatement()) {
            db.setAutoCommit(false);
            var schema = "profit_stock_test_" + UUID.randomUUID().toString().replace("-", "");
            sql.execute("CREATE SCHEMA " + schema);
            sql.execute("SET LOCAL search_path TO " + schema);
            sql.execute("""
                    CREATE TABLE vendor (id INTEGER PRIMARY KEY, vendor_group TEXT);
                    CREATE TABLE product (vendor INTEGER, product_code TEXT PRIMARY KEY, emag_pnk TEXT);
                    CREATE TABLE emag_order (vendor_id INTEGER, id TEXT, surrogate_id INTEGER PRIMARY KEY, status INTEGER,
                                             date TIMESTAMP, modified TIMESTAMP, created TIMESTAMP);
                    CREATE TABLE product_in_order (emag_order_surrogate_id INTEGER, part_number_key TEXT, quantity INTEGER);
                    INSERT INTO vendor VALUES (1, 'S'), (2, 'K');
                    INSERT INTO product VALUES (1, 'CODE', 'PNK'), (2, 'OTHER', 'PNK');
                    INSERT INTO emag_order VALUES
                        (1, '1', 1, 4, '2026-11-01', NULL, NULL),
                        (1, '2', 2, 4, '2026-12-03', NULL, NULL),
                        (1, '2', 3, 5, '2026-12-03', '2026-12-11', NULL),
                        (1, '3', 4, 4, '2026-12-10', NULL, NULL),
                        (1, '4', 5, 4, '2026-12-11', NULL, NULL);
                    INSERT INTO product_in_order VALUES (1, 'PNK', 1), (2, 'PNK', 15), (4, 'PNK', 5), (5, 'PNK', 100);
                    """);
            EmagMirrorDBVersion55.version55(db);
            EmagMirrorDBVersion56.version56(db);
            EmagMirrorDBVersion57.version57(db);
            EmagMirrorDBVersion59.version59(db);
            EmagMirrorDBVersion60.version60(db);
            EmagMirrorDBVersion61.version61(db);
            EmagMirrorDBVersion62.version62(db);
            EmagMirrorDBVersion63.version63(db);
            EmagMirrorDBVersion64.version64(db);
            EmagMirrorDBVersion65.version65(db);
            EmagMirrorDBVersion66.version66(db);
            EmagMirrorDBVersion67.version67(db);
            sql.execute("""
                    INSERT INTO stock_category(vendor_group,sheet_id,title,position,source) VALUES ('S',9,'Trimmers',0,
                        '{"firstMonth":"2026-11","lastMonth":"2027-01","startAfterDays":0,"delayDays":0,"marketUnits":{},
                          "products":[{"name":"Trimmer","pnk":"PNK","months":{"2026-12":{"openingStock":60,
                            "imports":70,"withdrawals":-2,"offset":-1}}}]}');
                    INSERT INTO stock_category_observation(vendor_group,sheet_id,pnk,month,revision,
                        observed_by,observed_sales,sales_measured_on,forecast_override,forecast_by,forecast_at)
                    VALUES ('S',9,'PNK','2026-12-01',1,'Ana',200,'2026-12-11',62,'Ana',now());

                    INSERT INTO stock_import(id,vendor_group,revision,fields,eta) VALUES
                    ('00000000-0000-0000-0000-000000000001','S',1,
                        '{"reference":"A","arrivalDate":"2026-11-01","status":"Livrat","method":"SEA"}',NULL),
                    ('00000000-0000-0000-0000-000000000002','S',1,
                        '{"reference":"B","arrivalDate":"2026-11-20","shipDate":"2026-11-07","status":"Livrat",
                          "costConvention":"sheet","method":"Avion","purchaseRate":"5","freightRon":"0","vatRate":"0.21"}',NULL),
                    ('00000000-0000-0000-0000-000000000003','S',1,
                        '{"reference":"C","arrivalDate":"2026-12-10","status":"Livrat","method":"RAIL"}',NULL),
                    ('00000000-0000-0000-0000-000000000004','S',1,
                        '{"reference":"D","status":"Expediat","method":"SEA"}','2026-12-27'),
                    ('00000000-0000-0000-0000-000000000005','S',1,
                        '{"reference":"E","arrivalDate":"2026-12-10","status":"Livrat"}',NULL);
                    INSERT INTO stock_import_line(import_id,position,product_code,pnk,quantity,unit_usd,duty_rate) VALUES
                    ('00000000-0000-0000-0000-000000000001',0,'CODE','PNK',100,NULL,NULL),
                    ('00000000-0000-0000-0000-000000000002',0,'CODE','PNK',60,4,0.10),
                    ('00000000-0000-0000-0000-000000000002',1,'CODE','PNK',30,6,0.10),
                    ('00000000-0000-0000-0000-000000000002',2,'CODE','PNK',-10,4,0.10),
                    ('00000000-0000-0000-0000-000000000003',0,NULL,'PNK',50,NULL,NULL),
                    ('00000000-0000-0000-0000-000000000004',0,'CODE',NULL,20,NULL,NULL),
                    ('00000000-0000-0000-0000-000000000005',0,'OTHER','PNK',500,NULL,NULL);
                    """);

            var today = LocalDate.parse("2026-12-10");
            var products = List.of(new CategoryProduct("CODE", "Trimmer", "PNK", false));
            var row = ProfitCalculatorStockTable.read(db, "S", products, today).get("CODE");
            assertEquals("A", row.previous().reference());
            assertEquals("B", row.current().reference());
            assertEquals("C", row.next().reference());
            assertEquals("AIR", row.current().method());
            number("13", row.current().transitDays());
            number("80", row.current().units());
            number("37", row.currentUnitsRemaining());
            number("20", row.daysSinceCurrentDelivery());
            number("19", row.estimatedDaysUntilCurrentDepletion());
            number("19.5", row.averageCurrentDaysInStock());
            number("0", row.daysSinceNextDelivery());
            number("23.75", row.current().purchaseUnitRon());
            number("0", row.current().freightUnitRon());
            number("2.375", row.current().customsDutyUnitRon());
            number("5.48625", row.current().importVatUnitRon());

            sql.execute("UPDATE stock_import_line SET quantity=21 WHERE import_id='00000000-0000-0000-0000-000000000004'");
            var mismatch = ProfitCalculatorStockTable.read(db, "S", products, today).get("CODE");
            assertNull(mismatch.current());
            assertEquals("D", mismatch.next().reference());
            assertNull(mismatch.daysSinceNextDelivery());

            sql.execute("UPDATE stock_import_line SET quantity=20 WHERE import_id='00000000-0000-0000-0000-000000000004'");
            sql.execute("INSERT INTO product_in_order VALUES (4, 'PNK', NULL)");
            assertNull(ProfitCalculatorStockTable.read(db, "S", products, today).get("CODE").current());

            sql.execute("""
                    DELETE FROM product_in_order WHERE quantity IS NULL;
                    UPDATE stock_category SET source = jsonb_set(
                        jsonb_set(source #- '{products,0,months,2026-12,openingStock}',
                                  '{products,0,months,2026-11}','{"openingStock":11}'),
                        '{products,0,months,2026-12,imports}','20');
                    INSERT INTO stock_category_shipment(request_id,import_id,vendor_group,sheet_id,month,pnk,
                                                        requested_quantity,created_by)
                    VALUES ('00000000-0000-0000-0001-000000000003','00000000-0000-0000-0000-000000000003',
                            'S',9,'2026-11-01','PNK',50,'Ana');
                    """);
            var rescheduled = ProfitCalculatorStockTable.read(db, "S", products, today).get("CODE");
            assertEquals("C", rescheduled.current().reference());
            number("37", rescheduled.currentUnitsRemaining());
            assertEquals("D", rescheduled.next().reference());
            assertNull(rescheduled.daysSinceNextDelivery());
            db.rollback();
        }
    }

    @Test
    void missingSheetCostsDoNotBecomeZeroInProfitCalculator() {
        var line = new StockImport.Line("CODE", null, "PNK", BigDecimal.TEN, BigDecimal.ONE,
                BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, null);
        var document = new StockImport.Document(null, 0, Map.of("costConvention", "sheet", "method", "AIR"),
                List.of(line), List.of(), List.of(), List.of());
        var regular = StockImportCosts.calculate(document).lines().getFirst();
        var strict = StockImportCosts.calculateForProfit(document).lines().getFirst();
        number("0", regular.get("purchaseUnitRon"));
        number("0", regular.get("freightUnitRon"));
        assertNull(strict.get("purchaseUnitRon"));
        assertNull(strict.get("freightUnitRon"));
        assertNull(strict.get("dutyUnitRon"));
        assertNull(strict.get("vatUnitRon"));
    }

    private static void number(String expected, BigDecimal actual) {
        assertEquals(0, new BigDecimal(expected).compareTo(actual));
    }
}
