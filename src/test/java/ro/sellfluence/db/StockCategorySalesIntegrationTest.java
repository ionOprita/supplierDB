package ro.sellfluence.db;

import org.junit.jupiter.api.Test;
import ro.sellfluence.db.versions.EmagMirrorDBVersion58;

import java.sql.DriverManager;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class StockCategorySalesIntegrationTest {
    @Test
    void sumsActualLinesOnlyWhenTheirOrderIsStillFinalizedForThisSeller() throws Exception {
        var url = System.getenv("ADS_TEST_DB_URL");
        assumeTrue(url != null && !url.isBlank(), "Requires a disposable PostgreSQL database");
        var credentials = new Properties();
        for (String key : List.of("user", "password")) {
            var value = System.getenv("ADS_TEST_DB_" + key.toUpperCase(java.util.Locale.ROOT));
            if (value != null) credentials.setProperty(key, value);
        }
        try (var db = DriverManager.getConnection(url, credentials)) {
            db.setAutoCommit(false);
            try (var s = db.createStatement()) {
                s.execute("""
                        CREATE TEMP TABLE vendor (id int PRIMARY KEY, vendor_group text);
                        INSERT INTO vendor VALUES (1,'S'), (2,'S '), (3,'Z');
                        CREATE TEMP TABLE emag_order (
                            surrogate_id int PRIMARY KEY, vendor_id int, id text, status int,
                            date timestamp, created timestamp, modified timestamp, UNIQUE (vendor_id,id,status)
                        );
                        CREATE TEMP TABLE product_in_order (
                            emag_order_surrogate_id int, part_number_key varchar, quantity int, initial_qty int
                        );
                        INSERT INTO emag_order VALUES
                            (1, 1,'shared',4,'2026-01-31 23:59:59',NULL,'2026-02-01'),
                            (2, 2,'shared',4,'2026-02-01 00:00:00',NULL,'2026-02-02'),
                            (3, 3,'shared',4,'2026-01-31 23:59:59',NULL,'2026-02-02'),
                            (4, 1,'returned',4,'2026-01-01',NULL,'2026-01-01'),
                            (5, 1,'returned',5,'2026-03-03',NULL,'2026-03-03'),
                            (6, 1,'cancelled',4,'2026-01-02',NULL,'2026-01-03'),
                            (7, 1,'cancelled',0,'2026-01-02',NULL,'2026-01-04'),
                            (8, 1,'tied return',4,'2026-01-02',NULL,'2026-01-03'),
                            (9, 1,'tied return',5,'2026-01-02',NULL,'2026-01-03'),
                            (10,1,'tied cancel',0,'2026-01-02',NULL,'2026-01-03'),
                            (11,1,'tied cancel',4,'2026-01-02',NULL,'2026-01-03'),
                            (12,1,'refinalized',4,'2026-01-03',NULL,'2026-01-09'),
                            (13,1,'refinalized',5,'2026-01-03',NULL,'2026-01-05'),
                            (14,1,'new',1,'2026-01-04',NULL,'2026-01-04'),
                            (15,1,'boundary',4,'2026-03-01 00:00:00',NULL,'2026-03-01'),
                            (16,1,'missing modified',4,'2026-02-03','2026-02-03',NULL),
                            (17,1,'missing modified',0,'2026-02-03','2026-02-05',NULL),
                            (18,1,'reopened',4,'2026-01-03',NULL,'2026-01-03'),
                            (19,1,'reopened',2,'2026-01-03',NULL,'2026-01-04'),
                            (20,1,'confirmed',2,'2026-01-03',NULL,'2026-01-03'),
                            (21,1,'confirmed',4,'2026-01-03',NULL,'2026-01-03'),
                            (22,2,'first recorded order',0,'2025-11-15',NULL,'2025-11-15');
                        INSERT INTO product_in_order VALUES
                            (1,'A',2,5),(1,'A',1,1),(1,'B',3,6),(1,'unrequested',20,20),(1,'zero',0,2),
                            (2,'A',4,4),(2,'partial',3,3),(2,'partial',NULL,0),(3,'A',50,50),(4,'A',60,60),(5,'A',0,60),
                            (6,'A',60,60),(8,'A',60,60),(11,'A',60,60),(12,'B',7,7),
                            (14,'A',60,60),(15,'A',60,60),(16,'A',60,60),(18,'A',60,60),(21,'A',1,1);
                        """);
            }
            EmagMirrorDBVersion58.version58(db);
            var january = LocalDate.of(2026,1,1);
            var february = january.plusMonths(1);
            assertEquals(LocalDate.of(2025,11,15), StockCategorySales.firstOrderDate(db, "S"));
            assertEquals(january.withDayOfMonth(31), StockCategorySales.firstOrderDate(db, "Z"));
            assertNull(StockCategorySales.firstOrderDate(db, "K"));
            assertEquals(Map.of("A", Map.of(january,4L, february,4L), "B", Map.of(january,10L)),
                    StockCategorySales.monthly(db, "S", List.of("A","B","A","unknown","zero"),
                            january.plusDays(20), february.plusDays(16)));
            assertEquals(Map.of("A", Map.of(january,50L)),
                    StockCategorySales.monthly(db, "Z", List.of("A"), january, january));
            var history = StockCategorySales.monthly(db, "S", List.of("partial"), january, february, null);
            assertEquals(Map.of("partial", Map.of(february, 3L)), history.units());
            assertEquals(Map.of("partial", Set.of(YearMonth.from(february))), history.incompleteMonths());
            assertEquals(Set.of(), history.unknownCurrentQuantities());
            assertEquals(Map.of(), StockCategorySales.monthly(db, "S", List.of(), january, january));
            assertThrows(IllegalArgumentException.class,
                    () -> StockCategorySales.monthly(db, "S", List.of("A"), february, january));
            db.rollback();
        }
    }
}
