package ro.sellfluence.db;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class ProductSaleEventsIntegrationTest {
    private Connection db;

    @BeforeEach
    void setup() throws SQLException {
        var url = System.getenv("ADS_TEST_DB_URL");
        assumeTrue(url != null && !url.isBlank(), "Disposable PostgreSQL required");
        var properties = new Properties();
        if (System.getenv("ADS_TEST_DB_USER") != null) properties.setProperty("user", System.getenv("ADS_TEST_DB_USER"));
        if (System.getenv("ADS_TEST_DB_PASSWORD") != null) properties.setProperty("password", System.getenv("ADS_TEST_DB_PASSWORD"));
        db = DriverManager.getConnection(url, properties);
        db.setAutoCommit(false);
        var schema = "sale_events_" + UUID.randomUUID().toString().replace("-", "");
        sql("CREATE SCHEMA " + schema);
        db.setSchema(schema);
        sql("""
                CREATE TABLE vendor (id uuid PRIMARY KEY);
                INSERT INTO vendor VALUES ('00000000-0000-0000-0000-000000000001'), ('00000000-0000-0000-0000-000000000002');
                CREATE TABLE emag_order (surrogate_id integer PRIMARY KEY, vendor_id uuid, id text, status int,
                      finalization_date timestamp, modified timestamp, cashed_co numeric, cashed_cod numeric, shipping_tax numeric);
                CREATE TABLE product_in_order (emag_order_surrogate_id int, id int, part_number_key text,
                      quantity int, initial_qty int, storno_qty int, sale_price numeric, vat text);
                CREATE TABLE voucher_split (emag_order_surrogate_id int, product_id int, offered_by text, value numeric, vat_value numeric);
                CREATE TABLE storno (order_id text, product_id int, storno_date timestamp, quantity int);
                """);
    }

    @AfterEach
    void finish() throws SQLException {
        if (db != null) {
            try { db.rollback(); } finally { db.close(); }
        }
    }

    @Test
    void backfillsStornoOnOriginalObservedDateAndFlagsUnknownAmounts() throws SQLException {
        sql("""
                INSERT INTO emag_order VALUES
                (1, '00000000-0000-0000-0000-000000000001','solo',5,'2026-01-03','2026-12-03',199.99,0,0),
                (2, '00000000-0000-0000-0000-000000000001','unknown',5,'2026-01-04','2026-12-04',0,0,0),
                (3, '00000000-0000-0000-0000-000000000001','other',4,'2026-01-05','2026-02-05',0,0,0);
                INSERT INTO product_in_order VALUES (1,1,'A',0,1,1,165.28,'0.21'),
                    (2,1,'B',2,3,1,100,'0.21'), (3,1,'C',1,1,0,100,'0.21');
                INSERT INTO voucher_split VALUES (2,1,'seller',-10,0), (3,1,'unknown-funder',-10,0);
                INSERT INTO storno VALUES ('solo',1,'2026-09-21',1), ('unknown',1,'2026-10-04',1);
                """);
        ProductSaleEvents.install(db);
        ProductSaleEvents.install(db);
        assertEquals(List.of("2026-01-03/1/165.28", "2026-09-21/-1/-165.28"), events("A"));
        assertEquals(List.of("2026-01-04/3/?", "2026-10-04/-1/?"), events("B"));
        assertEquals(List.of("2026-01-05/1/?"), events("C"));
    }

    @Test
    void backfillsEachDatedPartialWithoutBorrowingAnotherSellersStornoDates() throws SQLException {
        sql("""
                INSERT INTO emag_order VALUES
                (1,'00000000-0000-0000-0000-000000000001','same',4,'2026-01-01','2026-01-01',0,0,0),
                (2,'00000000-0000-0000-0000-000000000001','same',5,'2026-01-01','2026-03-01',0,0,0),
                (3,'00000000-0000-0000-0000-000000000002','same',5,'2026-01-01','2026-04-01',0,0,0),
                (4,'00000000-0000-0000-0000-000000000001','partial',4,'2026-01-01','2026-01-01',0,0,0),
                (5,'00000000-0000-0000-0000-000000000001','partial',5,'2026-01-01','2026-04-01',0,0,0),
                (6,'00000000-0000-0000-0000-000000000001','intermediate',4,'2026-01-01','2026-02-15',36.30,0,0),
                (7,'00000000-0000-0000-0000-000000000001','intermediate',5,'2026-01-01','2026-03-10',36.30,0,0),
                (8,'00000000-0000-0000-0000-000000000001','same-refund',4,'2026-01-01','2026-02-01',12.10,0,0),
                (9,'00000000-0000-0000-0000-000000000001','same-refund',5,'2026-01-01','2026-03-05',12.10,0,0);
                INSERT INTO product_in_order VALUES (1,1,'A',1,1,0,10,'0.21'), (2,1,'A',0,1,1,10,'0.21'),
                    (3,1,'',0,1,1,999,'0.21'), (4,1,'B',3,3,0,10,'0.21'), (5,1,'B',0,3,3,10,'0.21'),
                    (6,1,'C',1,3,2,10,'0.21'), (7,1,'C',0,3,3,10,'0.21'),
                    (8,1,'D',0,1,1,10,'0.21'), (9,1,'D',0,1,1,10,'0.21');
                INSERT INTO storno VALUES ('same',1,'2026-02-01',1), ('partial',1,'2026-02-01',1),
                                          ('partial',1,'2026-03-01',2), ('intermediate',1,'2026-02-01',1),
                                          ('intermediate',1,'2026-03-01',2), ('same-refund',1,'2026-03-01',1);
                """);
        ProductSaleEvents.install(db);
        assertEquals(List.of("2026-01-01/1/10.00", "2026-03-01/-1/-10.00"), events("A"));
        assertEquals(List.of("2026-01-01/3/30.00","2026-02-01/-1/-10.00","2026-03-01/-2/-20.00"), events("B"));
        assertEquals(List.of("2026-01-01/3/30.00","2026-02-01/-1/-10.00","2026-02-15/-1/-10.00",
                "2026-03-01/-1/-10.00"), events("C"));
        assertEquals(List.of("2026-01-01/1/10.00","2026-03-01/-1/-10.00"), events("D"));
    }

    @Test
    void latePartialObservationSplitsTheFullReversalWithoutMovingItsDateOnReplay() throws SQLException {
        ProductSaleEvents.install(db);
        sql("""
                INSERT INTO emag_order VALUES (1,'00000000-0000-0000-0000-000000000001','late',5,
                       '2026-01-01','2026-03-01',36.30,0,0);
                INSERT INTO product_in_order VALUES (1,1,'A',0,3,3,10,'0.21');
                """);
        capture(1, "2026-03-01");
        assertEquals(List.of("2026-01-01/3/30.00","2026-03-01/-3/-30.00"), events("A"));
        sql("UPDATE emag_order SET status=4; UPDATE product_in_order SET quantity=2, storno_qty=1");
        capture(1, "2026-02-01");
        capture(1, "2026-02-01");
        capture(1, "2026-02-02"); // An update showing the same balance must not move any units.
        sql("UPDATE emag_order SET status=5; UPDATE product_in_order SET quantity=0, storno_qty=3");
        capture(1, "2026-02-28");
        capture(1, "2026-03-01");
        assertEquals(List.of("2026-01-01/3/30.00", "2026-02-01/-1/-10.00", "2026-03-01/-2/-20.00"), events("A"));
    }

    @Test
    void captureKeepsOriginalSaleAndPostsOnlyNewPartialAndFullReversalDeltas() throws SQLException {
        ProductSaleEvents.install(db);
        sql("""
                INSERT INTO emag_order VALUES (1,'00000000-0000-0000-0000-000000000001','order',4,
                     '2026-01-10','2026-01-10',0,0,0);
                INSERT INTO product_in_order VALUES (1,1,'A',3,3,0,20,'0.21');
                INSERT INTO voucher_split VALUES (1,1,'seller',-6.005,0), (1,1,'emag',-2,0);
                """);
        capture(1, "2026-01-10");
        sql("UPDATE product_in_order SET quantity=2, storno_qty=1; UPDATE voucher_split SET value=-4 WHERE offered_by='seller'");
        capture(1, "2026-09-28");
        sql("UPDATE voucher_split SET value=-5 WHERE offered_by='seller'");
        capture(1, "2026-09-28"); // A revised voucher from the same API timestamp replaces that point.
        assertEquals("2026-09-28/-1/-19.00", events("A").getLast());
        sql("UPDATE voucher_split SET value=-4 WHERE offered_by='seller'");
        capture(1, "2026-09-28");
        capture(1, "2026-09-29");
        sql("UPDATE product_in_order SET quantity=0, storno_qty=3; UPDATE emag_order SET status=5");
        capture(1, "2026-10-12");
        capture(1, "2026-11-01");
        sql("UPDATE product_in_order SET quantity=2, storno_qty=1; UPDATE emag_order SET status=4");
        capture(1, "2026-09-28"); // Replay an old partial after the full reversal was already recorded.
        assertEquals(List.of("2026-01-10/3/54.00", "2026-09-28/-1/-18.00", "2026-10-12/-2/-36.00"), events("A"));
        sql("UPDATE product_in_order SET quantity=3, storno_qty=0; UPDATE voucher_split SET value=-6 WHERE offered_by='seller'");
        capture(1, "2026-12-02");
        assertEquals("2026-12-02/3/54.00", events("A").getLast());
    }

    private void capture(int surrogate, String date) throws SQLException {
        ProductSaleEvents.capture(db, surrogate, LocalDateTime.parse(date + "T12:00:00"));
    }

    private void sql(String sql) throws SQLException {
        try (var s = db.createStatement()) { s.execute(sql); }
    }

    private List<String> events(String pnk) throws SQLException {
        try (var s = db.prepareStatement("""
                SELECT concat(event_date, '/', units, '/', COALESCE(net_amount::numeric(18,2)::text, '?'))
                FROM product_performance_sale_event WHERE pnk = ? ORDER BY event_date
                """)) {
            s.setString(1, pnk);
            try (var rows = s.executeQuery()) {
                var events = new ArrayList<String>();
                while (rows.next()) events.add(rows.getString(1));
                return events;
            }
        }
    }
}
