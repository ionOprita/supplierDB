package ro.sellfluence.db;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.List;
import java.util.Properties;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Uses only the explicitly configured disposable database, never the application's database. */
class ProfitCalculatorTableIntegrationTest {
    private static final YearMonth PREVIOUS_MONTH = YearMonth.of(2026, 10);
    private Connection db;
    private String schema;

    @BeforeEach
    void createIsolatedSchema() throws SQLException {
        var url = System.getenv("ADS_TEST_DB_URL");
        assumeTrue(url != null && !url.isBlank(), "ADS_TEST_DB_URL is required for PostgreSQL integration tests");
        var properties = new Properties();
        var user = System.getenv("ADS_TEST_DB_USER");
        var password = System.getenv("ADS_TEST_DB_PASSWORD");
        if (user != null) properties.setProperty("user", user);
        if (password != null) properties.setProperty("password", password);
        db = DriverManager.getConnection(url, properties);
        db.setAutoCommit(false);
        schema = "profit_calculator_test_" + UUID.randomUUID().toString().replace("-", "");
        execute("CREATE SCHEMA " + schema);
        execute("SET search_path TO " + schema);
        execute("""
                CREATE TABLE vendor (id UUID PRIMARY KEY, vendor_group TEXT, company_name TEXT);
                CREATE TABLE product (
                    product_code TEXT PRIMARY KEY, name TEXT, emag_pnk TEXT,
                    vendor UUID REFERENCES vendor(id), category TEXT,
                    retracted BOOLEAN NOT NULL, continue_to_sell BOOLEAN NOT NULL,
                    emag_sale_price_ron NUMERIC, income_profit_tax TEXT, vat_payer BOOLEAN,
                    emag_commission NUMERIC,
                    product_length_mm NUMERIC, product_width_mm NUMERIC,
                    product_height_mm NUMERIC, product_weight_g NUMERIC
                );
                CREATE TABLE emag_order (
                    surrogate_id SERIAL PRIMARY KEY, id TEXT NOT NULL,
                    vendor_id UUID REFERENCES vendor(id), status INTEGER NOT NULL,
                    date TIMESTAMP, is_storno BOOLEAN,
                    UNIQUE (id, vendor_id, status)
                );
                CREATE TABLE product_in_order (
                    id INTEGER NOT NULL, emag_order_surrogate_id INTEGER REFERENCES emag_order(surrogate_id),
                    part_number_key TEXT, quantity INTEGER, initial_qty INTEGER, storno_qty INTEGER,
                    PRIMARY KEY (id, emag_order_surrogate_id)
                );
                """);
    }

    @AfterEach
    void discardIsolatedSchema() throws SQLException {
        if (db != null) {
            try (var connection = db) {
                db.rollback();
                db.setAutoCommit(true);
                if (schema != null) execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
            }
        }
    }

    @Test
    void filtersByGroupAndCategoryAcrossVendorsAndIncludesRetractedProducts() throws SQLException {
        var first = addVendor("S");
        var second = addVendor("\tS\u2003");
        var foreign = addVendor("J");
        addProduct("active", "S. 1 - Active", "PNK1", first, "Trimmers", false, true);
        addProduct("retracted", null, null, second, "\u2003Trimmers\t", true, false);
        addProduct("other-category", "Other", "PNK3", first, "Epilators", false, true);
        addProduct("other-group", "Other group", "PNK4", foreign, "Trimmers", false, true);

        var products = ProfitCalculatorTable.getCategoryProducts(db, "S", "Trimmers", PREVIOUS_MONTH);

        assertEquals(List.of("active", "retracted"), products.stream()
                .map(ProfitCalculatorTable.CategoryProduct::productCode).sorted().toList());
        var retracted = products.stream().filter(product -> product.productCode().equals("retracted"))
                .findFirst().orElseThrow();
        assertTrue(retracted.retracted());
        assertNull(retracted.name());
        assertNull(retracted.pnk());
        assertTrue(ProfitCalculatorTable.getCategoryProducts(db, "S", "Trimmers' OR TRUE --", PREVIOUS_MONTH).isEmpty());
        assertTrue(ProfitCalculatorTable.getCategoryProducts(db, "Z", "Trimmers", PREVIOUS_MONTH).isEmpty());
    }

    @Test
    void readsNullableReferenceValuesAndPreservesZeroPriceAndFalseVatStatus() throws SQLException {
        var vendor = addVendor("S");
        execute("UPDATE vendor SET company_name = 'Sellfusion SRL'");
        addProduct("reference", "S. 1 - Reference", "PNK1", vendor, "Trimmers", false, true);
        addProduct("zero", "S. 2 - Zero", "PNK2", vendor, "Trimmers", false, true);
        addProduct("missing", "S. 3 - Missing", "PNK3", vendor, "Trimmers", false, true);
        setReferenceValues("reference", new BigDecimal("169.99"), "Profit", true);
        setReferenceValues("zero", BigDecimal.ZERO, "Venit", false);
        setCommission("reference", new BigDecimal("0.18"));
        setCommission("zero", BigDecimal.ZERO);

        var products = ProfitCalculatorTable.getCategoryProducts(db, "S", "Trimmers", PREVIOUS_MONTH);
        var reference = products.stream().filter(product -> product.productCode().equals("reference"))
                .findFirst().orElseThrow();
        var zero = products.stream().filter(product -> product.productCode().equals("zero"))
                .findFirst().orElseThrow();
        var missing = products.stream().filter(product -> product.productCode().equals("missing"))
                .findFirst().orElseThrow();

        assertEquals(0, new BigDecimal("169.99").compareTo(reference.emagSalePriceRon()));
        assertEquals("Profit", reference.incomeProfitTax());
        assertEquals("Sellfusion SRL", reference.companyName());
        assertEquals(Boolean.TRUE, reference.vatPayer());
        assertEquals(0, BigDecimal.ZERO.compareTo(zero.emagSalePriceRon()));
        assertEquals("Venit", zero.incomeProfitTax());
        assertEquals(Boolean.FALSE, zero.vatPayer());
        assertNull(missing.emagSalePriceRon());
        assertNull(missing.incomeProfitTax());
        assertNull(missing.vatPayer());
        assertEquals(new BigDecimal("0.18"), reference.emagCommission());
        assertEquals(BigDecimal.ZERO, zero.emagCommission());
        assertNull(missing.emagCommission());
    }

    @Test
    void countsGrossFinalizedLinesBySellingGroupAndCalendarMonthWithoutLosingLineOrAccountIdentity()
            throws SQLException {
        var owner = addVendor("S");
        var sameGroupFbeAccount = addVendor("\tS\u2003");
        var foreignAccount = addVendor("J");
        addProduct("target", "S. 1 - Target", "TARGET", owner, "Trimmers", false, true);

        var first = addOrder("same-order-id", owner, 4, "2026-10-01T00:00:00", false);
        addLine(first, 1, "TARGET", 2, 200, 100);
        addLine(first, 2, "TARGET", 3, 300, 100);
        // Same order ID in a second selected-group account is a distinct sale.
        var fbe = addOrder("same-order-id", sameGroupFbeAccount, 4, "2026-10-31T23:59:59.999999", true);
        addLine(fbe, 1, "TARGET", 7, 700, 100);
        var paired = addOrder("paired", owner, 4, "2026-10-15T12:00:00", false);
        addLine(paired, 1, "TARGET", 3, 300, 100);
        var storno = addOrder("paired", owner, 5, "2026-10-28T12:00:00", true);
        addLine(storno, 1, "TARGET", 0, 3, 3);
        var onlyStorno = addOrder("only-storno", owner, 5, "2026-10-15T12:00:00", true);
        addLine(onlyStorno, 1, "TARGET", 0, 100, 100);
        var foreign = addOrder("same-order-id", foreignAccount, 4, "2026-10-15T12:00:00", false);
        addLine(foreign, 1, "TARGET", 1000, 1000, 0);
        for (var status : List.of(0, 1, 2, 3)) {
            var ignored = addOrder("not-finalized-" + status, owner, status, "2026-10-15T12:00:00", false);
            addLine(ignored, 1, "TARGET", 100, 100, 0);
        }
        var before = addOrder("before-month", owner, 4, "2026-09-30T23:59:59.999999", false);
        addLine(before, 1, "TARGET", 100, 100, 0);
        var after = addOrder("end-exclusive", owner, 4, "2026-11-01T00:00:00", false);
        addLine(after, 1, "TARGET", 100, 100, 0);
        addLine(paired, 2, "DIFFERENT-PNK", 100, 100, 0);

        assertEquals(15L, product("target").previousMonthGrossUnits());
        var september = ProfitCalculatorTable.getCategoryProducts(db, "S", "Trimmers", YearMonth.of(2026, 9));
        assertEquals(100L, september.getFirst().previousMonthGrossUnits());
        var november = ProfitCalculatorTable.getCategoryProducts(db, "S", "Trimmers", YearMonth.of(2026, 11));
        assertEquals(100L, november.getFirst().previousMonthGrossUnits());
    }

    @Test
    void readsProductMeasurementsWithoutReplacingNullOrZeroAndWithoutRounding() throws SQLException {
        var vendor = addVendor("S");
        addProduct("measured", "S. 1 - Measured", "MEASURED", vendor, "Trimmers", false, true);
        addProduct("zero", "S. 2 - Zero measurements", "ZERO", vendor, "Trimmers", false, true);
        addProduct("missing", "S. 3 - Missing measurements", "MISSING", vendor, "Trimmers", false, true);
        execute("""
                UPDATE product SET product_length_mm = 123.4567890123456789,
                    product_width_mm = 45.67890123456789, product_height_mm = 9.876543210987654,
                    product_weight_g = 2000.0000000000000001 WHERE product_code = 'measured';
                UPDATE product SET product_length_mm = 0, product_width_mm = 0,
                    product_height_mm = 0, product_weight_g = 0 WHERE product_code = 'zero';
                """);

        var measured = product("measured");
        assertEquals(new BigDecimal("123.4567890123456789"), measured.productLengthMm());
        assertEquals(new BigDecimal("45.67890123456789"), measured.productWidthMm());
        assertEquals(new BigDecimal("9.876543210987654"), measured.productHeightMm());
        assertEquals(new BigDecimal("2000.0000000000000001"), measured.productWeightG());
        var zero = product("zero");
        assertEquals(BigDecimal.ZERO, zero.productLengthMm());
        assertEquals(BigDecimal.ZERO, zero.productWidthMm());
        assertEquals(BigDecimal.ZERO, zero.productHeightMm());
        assertEquals(BigDecimal.ZERO, zero.productWeightG());
        var missing = product("missing");
        assertNull(missing.productLengthMm());
        assertNull(missing.productWidthMm());
        assertNull(missing.productHeightMm());
        assertNull(missing.productWeightG());
    }

    @Test
    void distinguishesNoMatchingSalesAndTrueZeroFromUnknownFinalizedQuantities() throws SQLException {
        var vendor = addVendor("S");
        addProduct("none", "S. 1 - No sales", "NONE", vendor, "Trimmers", false, true);
        addProduct("zero", "S. 2 - Zero sales", "ZERO", vendor, "Trimmers", false, true);
        addProduct("unknown", "S. 3 - Unknown", "UNKNOWN", vendor, "Trimmers", false, true);
        addProduct("only-storno", "S. 4 - Only storno", "ONLY-STORNO", vendor, "Trimmers", false, true);
        var finalized = addOrder("finalized", vendor, 4, "2026-10-15T12:00:00", false);
        addLine(finalized, 1, "ZERO", 0, 100, 0);
        addLine(finalized, 2, "UNKNOWN", null, 100, 0);
        addLine(finalized, 3, "UNKNOWN", 6, 6, 0);
        var storno = addOrder("storno", vendor, 5, "2026-10-15T12:00:00", true);
        addLine(storno, 1, "ONLY-STORNO", 0, 50, 50);

        assertEquals(0L, product("none").previousMonthGrossUnits());
        assertEquals(0L, product("zero").previousMonthGrossUnits());
        assertEquals(0L, product("only-storno").previousMonthGrossUnits());
        assertNull(product("unknown").previousMonthGrossUnits(), "A partial sum must not hide an unknown quantity");
    }

    private ProfitCalculatorTable.CategoryProduct product(String code) throws SQLException {
        return ProfitCalculatorTable.getCategoryProducts(db, "S", "Trimmers", PREVIOUS_MONTH).stream()
                .filter(product -> product.productCode().equals(code)).findFirst().orElseThrow();
    }

    private void setReferenceValues(String code, BigDecimal price, String taxRegime, Boolean vatPayer)
            throws SQLException {
        try (var statement = db.prepareStatement("""
                UPDATE product SET emag_sale_price_ron = ?, income_profit_tax = ?, vat_payer = ?
                WHERE product_code = ?
                """)) {
            statement.setBigDecimal(1, price);
            statement.setString(2, taxRegime);
            statement.setObject(3, vatPayer);
            statement.setString(4, code);
            statement.executeUpdate();
        }
    }

    private void setCommission(String code, BigDecimal commission) throws SQLException {
        try (var statement = db.prepareStatement("UPDATE product SET emag_commission = ? WHERE product_code = ?")) {
            statement.setBigDecimal(1, commission);
            statement.setString(2, code);
            statement.executeUpdate();
        }
    }

    private int addOrder(String id, UUID seller, int status, String date, boolean isStorno) throws SQLException {
        try (var statement = db.prepareStatement("""
                INSERT INTO emag_order (id, vendor_id, status, date, is_storno)
                VALUES (?, ?, ?, ?, ?) RETURNING surrogate_id
                """)) {
            statement.setString(1, id);
            statement.setObject(2, seller);
            statement.setInt(3, status);
            statement.setTimestamp(4, Timestamp.valueOf(LocalDateTime.parse(date)));
            statement.setBoolean(5, isStorno);
            try (var rows = statement.executeQuery()) {
                rows.next();
                return rows.getInt(1);
            }
        }
    }

    private void addLine(int order, int line, String pnk, Integer quantity, Integer initial, Integer storno)
            throws SQLException {
        try (var statement = db.prepareStatement("""
                INSERT INTO product_in_order
                    (id, emag_order_surrogate_id, part_number_key, quantity, initial_qty, storno_qty)
                VALUES (?, ?, ?, ?, ?, ?)
                """)) {
            statement.setInt(1, line);
            statement.setInt(2, order);
            statement.setString(3, pnk);
            statement.setObject(4, quantity);
            statement.setObject(5, initial);
            statement.setObject(6, storno);
            statement.executeUpdate();
        }
    }

    private UUID addVendor(String group) throws SQLException {
        var id = UUID.randomUUID();
        try (var statement = db.prepareStatement("INSERT INTO vendor (id, vendor_group) VALUES (?, ?)")) {
            statement.setObject(1, id);
            statement.setString(2, group);
            statement.executeUpdate();
        }
        return id;
    }

    private void addProduct(String code, String name, String pnk, UUID vendor, String category,
                            boolean retracted, boolean continueToSell) throws SQLException {
        try (var statement = db.prepareStatement("""
                INSERT INTO product (product_code, name, emag_pnk, vendor, category, retracted, continue_to_sell)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """)) {
            statement.setString(1, code);
            statement.setString(2, name);
            statement.setString(3, pnk);
            statement.setObject(4, vendor);
            statement.setString(5, category);
            statement.setBoolean(6, retracted);
            statement.setBoolean(7, continueToSell);
            statement.executeUpdate();
        }
    }

    private void execute(String sql) throws SQLException {
        try (var statement = db.createStatement()) {
            statement.execute(sql);
        }
    }
}
