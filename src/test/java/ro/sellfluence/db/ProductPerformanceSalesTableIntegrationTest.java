package ro.sellfluence.db;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import ro.sellfluence.db.ProductPerformanceSource.ProductSales;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class ProductPerformanceSalesTableIntegrationTest {
    private static final UUID FBE = new UUID(0, 1);
    private static final UUID MAIN = new UUID(0, 2);
    private static final String PNK = "DDHSVQMBM";
    private static final LocalDate FROM = LocalDate.of(2026, 9, 21);
    private static final LocalDate TO = LocalDate.of(2026, 10, 4);
    private Connection db;

    @BeforeEach
    void setUp() throws SQLException {
        var url = System.getenv("ADS_TEST_DB_URL");
        assumeTrue(url != null && !url.isBlank(), "Disposable PostgreSQL required");
        var properties = new Properties();
        if (System.getenv("ADS_TEST_DB_USER") != null) properties.setProperty("user", System.getenv("ADS_TEST_DB_USER"));
        if (System.getenv("ADS_TEST_DB_PASSWORD") != null) properties.setProperty("password", System.getenv("ADS_TEST_DB_PASSWORD"));
        db = DriverManager.getConnection(url, properties);
        try (var statement = db.createStatement()) {
            statement.execute("""
                    CREATE TEMP TABLE product_performance_sale_event (
                        vendor_id UUID, pnk TEXT, event_date DATE, units INTEGER, net_amount NUMERIC)
                    """);
        }
    }

    @AfterEach
    void close() throws SQLException {
        if (db != null) db.close();
    }

    @Test
    void reconcilesTheTrimmerFortnightAndKeepsOverlappingPeriodsAndAccountsSeparate() throws SQLException {
        // 79 posted units, including 14 discounted by the seller. Seven reversals, two discounted.
        event(FBE, PNK, FROM, 65, "10743.20");
        event(FBE, PNK, FROM, 14, "1619.80");
        event(FBE, PNK, TO, -5, "-826.40");
        event(FBE, PNK, TO, -2, "-231.40");
        event(FBE, PNK, FROM.minusDays(1), 1, "165.28");
        event(FBE, PNK, TO.plusDays(1), -1, "-165.28");
        event(MAIN, PNK, FROM, 1, "99.99");
        event(FBE, "OTHER", FROM, 1, "51.00");

        var empty = TO.plusDays(2);
        var periods = Map.of(FROM, TO, TO, TO, empty, empty);
        var fbe = ProductPerformanceSalesTable.read(db, FBE, " " + PNK + " ", periods);
        assertEquals(new ProductSales(72L, new BigDecimal("11305.20")), fbe.get(FROM));
        assertEquals(new ProductSales(-7L, new BigDecimal("-1057.80")), fbe.get(TO));
        assertFalse(fbe.containsKey(empty));
        assertEquals(Map.of(FROM, new ProductSales(1L, new BigDecimal("99.99"))),
                ProductPerformanceSalesTable.read(db, MAIN, PNK, periods));
    }

    @Test
    void distinguishesMeasuredZeroUnknownMoneyAndNoEvents() throws SQLException {
        event(FBE, PNK, FROM, 1, "35.40");
        event(FBE, PNK, FROM, -1, "-35.40");
        event(FBE, PNK, TO, 2, "50.00");
        event(FBE, PNK, TO, -1, null);
        var unknown = TO.plusDays(1);
        event(FBE, PNK, unknown, null, null);
        var result = ProductPerformanceSalesTable.read(db, FBE, PNK, Map.of(FROM, FROM, TO, TO, unknown, unknown));
        assertEquals(new ProductSales(0L, new BigDecimal("0.00")), result.get(FROM));
        assertEquals(new ProductSales(1L, null), result.get(TO));
        assertEquals(new ProductSales(null, null), result.get(unknown));
        assertTrue(ProductPerformanceSalesTable.read(db, FBE, " ", Map.of(FROM, TO)).isEmpty());
    }

    private void event(UUID vendor, String pnk, LocalDate date, Integer units, String net) throws SQLException {
        try (var statement = db.prepareStatement("INSERT INTO product_performance_sale_event VALUES (?, ?, ?, ?, ?)")) {
            statement.setObject(1, vendor);
            statement.setString(2, pnk);
            statement.setObject(3, date);
            statement.setObject(4, units, java.sql.Types.INTEGER);
            statement.setBigDecimal(5, net == null ? null : new BigDecimal(net));
            statement.executeUpdate();
        }
    }
}
