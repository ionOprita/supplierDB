package ro.sellfluence.db;

import ch.claudio.db.DB;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import ro.sellfluence.api.API;
import ro.sellfluence.api.ProfitCalculatorCategory;
import ro.sellfluence.api.ProfitCalculatorFbeTariffs;
import ro.sellfluence.api.ProfitCalculatorOverrides;
import ro.sellfluence.api.ProfitCalculatorSettings;
import ro.sellfluence.api.ProfitCalculatorSharedSettings;
import ro.sellfluence.db.ProfitCalculatorFbeTariffTable.Change;
import ro.sellfluence.db.ProfitCalculatorSettingsTable.ConflictException;
import ro.sellfluence.db.ProfitCalculatorTable.OverrideChange;
import ro.sellfluence.db.versions.EmagMirrorDBVersion50;
import ro.sellfluence.db.versions.EmagMirrorDBVersion51;
import ro.sellfluence.db.versions.SetupDB;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.math.MathContext;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Reads actual calculator inputs through the API, mirror, and pooled read transaction. */
class EmagMirrorDBProfitCalculatorCategoryIntegrationTest {
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-11-16T12:00:00Z"), ZoneOffset.UTC);
    private String url;
    private String schema;
    private final Properties properties = new Properties();
    private HikariDataSource pool;
    private DB database;
    private API api;

    @BeforeEach
    void createCommittedCategoryAndTariffFixture() throws SQLException {
        url = System.getenv("ADS_TEST_DB_URL");
        assumeTrue(url != null && !url.isBlank(), "ADS_TEST_DB_URL is required for PostgreSQL integration tests");
        var user = System.getenv("ADS_TEST_DB_USER");
        var password = System.getenv("ADS_TEST_DB_PASSWORD");
        if (user != null) properties.setProperty("user", user);
        if (password != null) properties.setProperty("password", password);
        schema = "profit_category_inputs_" + UUID.randomUUID().toString().replace("-", "");
        try (var db = DriverManager.getConnection(url, properties)) {
            db.setAutoCommit(false);
            try (var statement = db.createStatement()) {
                statement.execute("CREATE SCHEMA " + schema);
                statement.execute("SET search_path TO " + schema);
                statement.execute("""
                        CREATE TABLE version_info (version INTEGER PRIMARY KEY, date TIMESTAMP WITH TIME ZONE);
                        INSERT INTO version_info VALUES (51, current_timestamp);
                        CREATE TABLE vendor (id UUID PRIMARY KEY, vendor_group TEXT, company_name TEXT);
                        CREATE TABLE product (
                            product_code TEXT PRIMARY KEY, name TEXT, emag_pnk TEXT,
                            vendor UUID REFERENCES vendor(id), category TEXT, retracted BOOLEAN NOT NULL,
                            emag_sale_price_ron NUMERIC, income_profit_tax TEXT, vat_payer BOOLEAN,
                            emag_commission NUMERIC, product_length_mm NUMERIC, product_width_mm NUMERIC,
                            product_height_mm NUMERIC, product_weight_g NUMERIC
                        );
                        CREATE TABLE emag_order (
                            surrogate_id INTEGER PRIMARY KEY, id TEXT NOT NULL,
                            vendor_id UUID REFERENCES vendor(id), status INTEGER NOT NULL, date TIMESTAMP,
                            finalization_date TIMESTAMP, modified TIMESTAMP,
                            cashed_co NUMERIC, cashed_cod NUMERIC, shipping_tax NUMERIC, created TIMESTAMP,
                            UNIQUE (id, vendor_id, status)
                        );
                        CREATE TABLE product_in_order (
                            id INTEGER NOT NULL, emag_order_surrogate_id INTEGER REFERENCES emag_order(surrogate_id),
                            part_number_key TEXT, quantity INTEGER, initial_qty INTEGER, product_id INTEGER, mkt_id INTEGER,
                            storno_qty INTEGER, sale_price NUMERIC, vat TEXT,
                            PRIMARY KEY (id, emag_order_surrogate_id)
                        );
                        CREATE TABLE voucher_split (
                            emag_order_surrogate_id INTEGER REFERENCES emag_order(surrogate_id), product_id INTEGER,
                            offered_by TEXT, value NUMERIC, vat_value NUMERIC
                        );
                        CREATE TABLE storno (storno_date TIMESTAMP, order_id TEXT, product_id INTEGER, quantity INTEGER);
                        CREATE TABLE rma_result (emag_id INTEGER PRIMARY KEY, order_id TEXT, request_status INTEGER, date TIMESTAMP);
                        CREATE TABLE emag_returned_products (
                            emag_id INTEGER REFERENCES rma_result(emag_id), product_id INTEGER,
                            product_emag_id INTEGER, quantity INTEGER
                        );
                        INSERT INTO vendor VALUES
                            ('00000000-0000-0000-0000-000000000001', 'S', 'Company S'),
                            ('00000000-0000-0000-0000-000000000002', 'S', 'Company S FBE'),
                            ('00000000-0000-0000-0000-000000000003', 'J', 'Company J'),
                            ('00000000-0000-0000-0000-000000000004', 'K', 'Company K'),
                            ('00000000-0000-0000-0000-000000000005', 'Z', 'Company Z');
                        INSERT INTO product VALUES
                            ('active', 'S. 2 - Active', 'ACTIVE', '00000000-0000-0000-0000-000000000001',
                             'Trimmers', false, 100, 'Profit', true, 0.18, 100, 100, 10, 2000.1),
                            ('retracted', 'S. 1 - Retracted', 'RETRACTED', '00000000-0000-0000-0000-000000000001',
                             'Trimmers', true, 100, 'Profit', true, 0.25, 100, 100, 10, 1000);
                        INSERT INTO emag_order VALUES
                            (1, 'sale', '00000000-0000-0000-0000-000000000001', 4, '2026-10-15 12:00:00'),
                            (2, 'sale', '00000000-0000-0000-0000-000000000001', 5, '2026-10-20 12:00:00'),
                            (3, 'sale', '00000000-0000-0000-0000-000000000002', 4, '2026-10-15 12:00:00'),
                            (4, 'sale', '00000000-0000-0000-0000-000000000003', 4, '2026-10-15 12:00:00'),
                            (5, 'next-month', '00000000-0000-0000-0000-000000000001', 4, '2026-11-01 00:00:00');
                        INSERT INTO product_in_order (id, emag_order_surrogate_id, part_number_key, quantity) VALUES
                            (1, 1, 'ACTIVE', 3), (1, 2, 'ACTIVE', 0), (1, 3, 'ACTIVE', 4),
                            (1, 4, 'ACTIVE', 100), (1, 5, 'ACTIVE', 100);
                        """);
            }
            EmagMirrorDBVersion50.version50(db);
            EmagMirrorDBVersion51.version51(db);
            db.commit();
        }
        var config = new HikariConfig();
        config.setJdbcUrl(url);
        config.setDataSourceProperties(properties);
        config.addDataSourceProperty("options", "-c search_path=" + schema);
        config.setAutoCommit(false);
        config.setMinimumIdle(0);
        config.setMaximumPoolSize(2);
        pool = new HikariDataSource(config);
        database = new DB(pool);
        SetupDB.setupAndUpdateDB(database);
        api = new API(new EmagMirrorDB(database));
    }

    @AfterEach
    void closePoolAndDropFixture() throws SQLException {
        if (pool != null) pool.close();
        if (schema != null) {
            try (var db = DriverManager.getConnection(url, properties); var statement = db.createStatement()) {
                statement.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
            }
        }
    }

    @Test
    void readsFeesAlongsideGrossUnitsAndCommissionAndPreservesActiveFirstOrdering() throws Exception {
        var response = read();
        assertEquals(List.of("active", "retracted"), response.products().stream()
                .map(ProfitCalculatorCategory.Product::productCode).toList());
        var active = response.products().getFirst();
        assertEquals(7L, active.calculated().previousMonthGrossUnits());
        assertEquals(0.0, active.calculated().returnRate());
        assertEquals(0.0, active.calculated().refusalRate());
        amount("2", active.calculated().warehousePreparationCostRon());
        amount("0", active.calculated().refusalCostRon());
        amount("0", active.calculated().defectiveProductCostRon());
        assertNull(active.calculated().parcelPreparationCostRon());
        amount("0.18", active.calculated().effectiveCommissionRate());
        amount("18", active.calculated().commissionCostRon());
        amount("4", active.calculated().fbeProcessingCostRon());
        amount("2.1", active.calculated().fbeReturnCostRon());
        amount("4", active.calculated().fbeWithdrawalCostRon());
        amount("4", active.calculated().fbeDisposalCostRon());
        var retracted = response.products().getLast().calculated();
        assertNull(retracted.returnRate());
        assertNull(retracted.refusalRate());
        assertNull(retracted.fbeProcessingCostRon());
        assertNull(retracted.fbeReturnCostRon());
        assertNull(retracted.fbeWithdrawalCostRon());
        assertNull(retracted.fbeDisposalCostRon());
        assertNull(retracted.warehousePreparationCostRon());
    }

    @Test
    void subsequentReadsAndPreviewsUseSavedTariffEditsAndPreserveMeasurements() throws Exception {
        api.saveProfitCalculatorFbeTariffs(new ProfitCalculatorFbeTariffs.Request(List.of(
                new Change(1, 1, Map.of("orderProcessingFeeRon", "10", "extraOrderFeeRon", "0.125")))));
        var saved = read().products().getFirst();
        amount("10.125", saved.calculated().fbeProcessingCostRon());

        var request = new ProfitCalculatorOverrides.Request("S", "Trimmers", List.of(
                new OverrideChange("active", 0, Map.of("salePriceRon", "120", "fulfillmentSource", "Minulescu"))));
        var response = preview(request);
        var preview = response.products().getFirst();
        amount("10.125", preview.calculated().fbeProcessingCostRon());
        amount("2.1", preview.calculated().fbeReturnCostRon());
        amount("4", preview.calculated().fbeWithdrawalCostRon());
        amount("4", preview.calculated().fbeDisposalCostRon());
        assertEquals(7L, preview.calculated().previousMonthGrossUnits());
        amount("21.6", preview.calculated().commissionCostRon());
        assertEquals("Minulescu", preview.overrides().fulfillmentSource());
        amount("2", preview.calculated().parcelPreparationCostRon());
        amount("100", read().products().getFirst().calculated().effectiveSalePriceRon());
        assertEquals(0, read().products().getFirst().overrideRevision());
    }

    @Test
    void categoryAndPreviewUseTheSameEstimatedLotAndRecalculateExposure() throws Exception {
        executeFixture("""
                INSERT INTO stock_category (vendor_group, sheet_id, title, position, source)
                VALUES ('S', 1, 'Trimmers', 1, '{
                    "firstMonth":"2026-11", "lastMonth":"2026-12", "startAfterDays":0, "delayDays":0,
                    "marketUnits":{"2026-11":1000,"2026-12":1000},
                    "products":[{"name":"S. 2 - Active","company":"Company S","pnk":"ACTIVE","withdrawn":false,
                                 "months":{"2026-11":{"openingStock":120,"imports":40}}}]
                }');
                INSERT INTO stock_category_observation
                    (vendor_group, sheet_id, pnk, month, revision, observed_by, forecast_override, forecast_by, forecast_at)
                VALUES ('S', 1, 'ACTIVE', '2026-11-01', 1, 'fixture', 128, 'fixture', CURRENT_TIMESTAMP);

                INSERT INTO stock_import (id, vendor_group, revision, fields) VALUES
                    ('10000000-0000-0000-0000-000000000001', 'S', 1,
                     '{"reference":"1","method":"SEA","orderDate":"2026-09-01","arrivalDate":"2026-10-01","status":"Livrat"}'),
                    ('10000000-0000-0000-0000-000000000002', 'S', 1,
                     '{"reference":"2","method":"AIR","orderDate":"2026-09-05","shipDate":"2026-09-30",
                       "arrivalDate":"2026-10-10","status":"Livrat","purchaseRate":"5","freightRate":"3",
                       "freightUsd":"100","vatRate":"0.20","costConvention":"sheet"}'),
                    ('10000000-0000-0000-0000-000000000003', 'S', 1,
                     '{"reference":"3","method":"SEA","orderDate":"2026-10-01","arrivalDate":"2026-11-10","status":"Livrat"}');
                INSERT INTO stock_import_line
                    (import_id, position, product_code, pnk, quantity, unit_usd,
                     pieces_per_carton, kg_per_carton, m3_per_carton, duty_rate) VALUES
                    ('10000000-0000-0000-0000-000000000001', 1, 'active', 'ACTIVE', 70, NULL, NULL, NULL, NULL, NULL),
                    ('10000000-0000-0000-0000-000000000002', 1, 'active', 'ACTIVE', 90, 2, 10, 5, 0.05, 0.10),
                    ('10000000-0000-0000-0000-000000000002', 2, NULL, 'SIBLING', 10, 2, 10, 5, 0.05, 0.10),
                    ('10000000-0000-0000-0000-000000000003', 1, NULL, 'ACTIVE', 40, NULL, NULL, NULL, NULL, NULL);
                INSERT INTO emag_order (surrogate_id, id, vendor_id, status, date) VALUES
                    (6, 'future', '00000000-0000-0000-0000-000000000001', 4, '2026-11-17 00:00:00');
                INSERT INTO product_in_order (id, emag_order_surrogate_id, part_number_key, quantity)
                VALUES (1, 6, 'ACTIVE', 400);
                UPDATE profit_calculator_general_settings
                SET monthly_capital_rate = 0.10, average_days_per_month = 10 WHERE vendor_group = 'S';
                """);

        // Of the 60 units in stock, the newest shipment accounts for 40 and the current lot for 20.
        var response = read();
        var loaded = response.products().getFirst().calculated();
        var lot = loaded.stock();
        assertEquals("1", lot.previous().reference());
        assertEquals("2", lot.current().reference());
        assertEquals("AIR", lot.current().method());
        assertEquals("3", lot.next().reference());
        amount("90", lot.current().quantity());
        amount("40", lot.next().quantity());
        amount("20", lot.remainingUnits());
        amount("10", lot.transitDays());
        amount("37", lot.daysSinceDelivery());
        amount("6", lot.nextDaysSinceDelivery());
        amount("10", lot.daysUntilDepletion());
        amount("23.5", lot.averageDaysInStock());
        assertEquals(7L, loaded.previousMonthGrossUnits());
        amount("10", loaded.purchaseCostRon());
        amount("3", loaded.transportCostRon());
        amount("2.86", loaded.importVatCostRon());
        amount("1.3", loaded.customsDutyCostRon());
        assertEquals(1.30, loaded.transitFinancingCostRon().doubleValue(), 1e-12);
        amount("17.16", loaded.exposurePerUnitRon());
        amount("120.12", loaded.previousMonthExposureRon());
        amount("120.12", response.previousMonthExposureRon());
        assertNull(response.products().getLast().calculated().stock());

        var request = new ProfitCalculatorOverrides.Request("S", "Trimmers", List.of(
                new OverrideChange("active", 0, Map.of("purchasePriceUsd", "3", "usdRonRate", "6"))));
        var preview = preview(request);
        var revised = preview.products().getFirst().calculated();
        assertEquals(lot, revised.stock());
        amount("18", revised.purchaseCostRon());
        amount("3", revised.transportCostRon());
        amount("2.86", revised.importVatCostRon());
        amount("1.3", revised.customsDutyCostRon());
        assertEquals(2.10, revised.transitFinancingCostRon().doubleValue(), 1e-12);
        amount("25.16", revised.exposurePerUnitRon());
        amount("176.12", revised.previousMonthExposureRon());
        amount("176.12", preview.previousMonthExposureRon());
        amount("120.12", read().previousMonthExposureRon());
    }

    @Test
    void missingMeasurementKeepsFeesUnknownWithoutHidingOtherResults() throws Exception {
        try (var db = DriverManager.getConnection(url, properties); var statement = db.createStatement()) {
            statement.execute("SET search_path TO " + schema);
            statement.execute("UPDATE product SET product_weight_g = NULL WHERE product_code = 'active'");
        }
        var calculated = read().products().getFirst().calculated();
        assertNull(calculated.fbeProcessingCostRon());
        assertNull(calculated.fbeReturnCostRon());
        assertNull(calculated.fbeWithdrawalCostRon());
        assertNull(calculated.fbeDisposalCostRon());
        assertEquals(7L, calculated.previousMonthGrossUnits());
        amount("18", calculated.commissionCostRon());
    }

    @Test
    void ratesUseAllAccountsAndKeepSixCompletedMonthsAtTheExactThreshold() throws Exception {
        executeFixture("""
                INSERT INTO emag_order VALUES
                    (6, 'before-six', '00000000-0000-0000-0000-000000000001', 4, '2026-04-30 23:59:59'),
                    (7, 'paired', '00000000-0000-0000-0000-000000000003', 4, '2026-05-01 00:00:00'),
                    (8, 'paired', '00000000-0000-0000-0000-000000000003', 5, '2026-05-12 12:00:00');
                INSERT INTO product_in_order VALUES
                    (1, 6, 'ACTIVE', 200, 200, 11, 111),
                    (1, 7, 'ACTIVE', 100, 110, 11, 111),
                    (1, 8, 'ACTIVE', 50, 110, 11, 111);
                INSERT INTO storno VALUES
                    ('2026-06-01 00:00:00', 'paired', 1, 50),
                    ('2026-11-01 00:00:00', 'paired', 1, 50);
                INSERT INTO rma_result VALUES
                    (1, 'paired', 7, '2026-06-01 00:00:00'),
                    (2, 'paired', 7, '2026-11-01 00:00:00'),
                    (3, 'paired', 6, '2026-06-01 00:00:00'),
                    (4, 'paired', 7, '2026-06-01 00:00:00');
                INSERT INTO emag_returned_products VALUES
                    (1, 11, 111, 25), (2, 11, 111, 25), (3, 11, 111, 12), (4, 11, 999, 8);
                """);

        // The legacy PNK count picks 100 units from the colliding 'sale' order and 100 from 'paired'.
        var active = read().products().getFirst().calculated();
        assertEquals(0.125, active.returnRate());
        assertEquals(0.125, active.refusalRate());
        assertEquals(7L, active.previousMonthGrossUnits());

        var request = new ProfitCalculatorOverrides.Request("S", "Trimmers", List.of(
                new OverrideChange("active", 0, Map.of("salePriceRon", "120"))));
        var preview = preview(request).products().getFirst().calculated();
        assertEquals(active.returnRate(), preview.returnRate());
        assertEquals(active.refusalRate(), preview.refusalRate());
        assertEquals(active.previousMonthGrossUnits(), preview.previousMonthGrossUnits());
    }

    @Test
    void stornoRateAboveThresholdUsesTwelveMonthsForBothRates() throws Exception {
        executeFixture("""
                INSERT INTO emag_order VALUES
                    (6, 'before-twelve', '00000000-0000-0000-0000-000000000001', 4, '2025-10-31 23:59:59'),
                    (7, 'storno-only', '00000000-0000-0000-0000-000000000003', 5, '2025-11-01 00:00:00');
                INSERT INTO product_in_order VALUES
                    (1, 6, 'ACTIVE', 400, 400, 11, 111),
                    (1, 7, 'ACTIVE', 0, 100, 11, 111);
                INSERT INTO storno VALUES
                    ('2025-10-31 23:59:59', 'storno-only', 1, 30),
                    ('2025-11-01 00:00:00', 'storno-only', 1, 10),
                    ('2026-05-01 00:00:00', 'storno-only', 1, 30);
                INSERT INTO rma_result VALUES
                    (1, 'storno-only', 7, '2025-11-01 00:00:00'),
                    (2, 'storno-only', 7, '2026-05-01 00:00:00');
                INSERT INTO emag_returned_products VALUES (1, 11, 111, 10), (2, 11, 111, 10);
                """);

        // The short window has 100 units ordered and 30 storned. The long window has 200 and 40.
        var active = read().products().getFirst().calculated();
        assertEquals(0.1, active.returnRate());
        assertEquals(0.1, active.refusalRate());
        assertEquals(7L, active.previousMonthGrossUnits());
    }

    @Test
    void unknownRatesStayBlankAndInvalidCountsDoNotTriggerAnExtendedWindow() throws Exception {
        executeFixture("""
                INSERT INTO product (product_code, name, emag_pnk, vendor, category, retracted) VALUES
                    ('no-sales', 'S. 3 - No sales', 'NO-SALES', '00000000-0000-0000-0000-000000000001', 'Trimmers', false),
                    ('no-pnk', 'S. 4 - No PNK', NULL, '00000000-0000-0000-0000-000000000001', 'Trimmers', false);
                INSERT INTO emag_order VALUES
                    (6, 'before-six', '00000000-0000-0000-0000-000000000001', 4, '2026-04-30 23:59:59'),
                    (7, 'invalid-count', '00000000-0000-0000-0000-000000000001', 5, '2026-05-01 00:00:00');
                INSERT INTO product_in_order VALUES
                    (1, 6, 'ACTIVE', 400, 400, 11, 111),
                    (1, 7, 'ACTIVE', 0, 0, 11, 111);
                INSERT INTO rma_result VALUES (1, 'invalid-count', 7, '2026-05-01 00:00:00');
                INSERT INTO emag_returned_products VALUES (1, 11, 111, 101);
                """);

        // 101 returns and -101 refusals for 100 units are invalid. Zero stornos do not extend the window.
        for (var product : read().products()) {
            assertNull(product.calculated().returnRate(), product.productCode());
            assertNull(product.calculated().refusalRate(), product.productCode());
        }
    }

    @Test
    void dateCalculCountsAllAccountsForTheOwnedCatalogAndDoesNotIncludeOtherGroupsProducts() throws Exception {
        executeFixture("""
                INSERT INTO product (product_code, name, emag_pnk, vendor, category, retracted) VALUES
                    ('j-product', 'J. 1 - Product', 'J-PRODUCT', '00000000-0000-0000-0000-000000000003', NULL, false),
                    ('k-product', 'K. 1 - Product', 'K-PRODUCT', '00000000-0000-0000-0000-000000000004', 'Trimmers', false);
                INSERT INTO emag_order VALUES
                    (6, 'boundary', '00000000-0000-0000-0000-000000000003', 4, '2026-10-01 00:00:00'),
                    (7, 'outside', '00000000-0000-0000-0000-000000000001', 4, '2026-09-30 23:59:59');
                INSERT INTO product_in_order (id, emag_order_surrogate_id, part_number_key, quantity) VALUES
                    (2, 4, 'ACTIVE', 2), (1, 6, 'RETRACTED', 6), (1, 7, 'ACTIVE', 99),
                    (3, 3, 'J-PRODUCT', 15), (4, 3, NULL, 300);
                """);
        var before = Clock.fixed(Instant.parse("2026-10-31T21:59:59Z"), ZoneOffset.UTC);
        var after = Clock.fixed(Instant.parse("2026-10-31T22:00:00Z"), ZoneOffset.UTC);
        assertEquals(99L, api.getProfitCalculatorSettings("S", before).calculated().previousMonthUnits());
        var settings = api.getProfitCalculatorSettings("S", after);
        var totals = settings.calculated();
        assertEquals("2026-10", totals.previousMonth());
        assertEquals(115L, totals.previousMonthUnits());
        assertEquals(15L, api.getProfitCalculatorSettings("J", after).calculated().previousMonthUnits());
        assertEquals(0L, api.getProfitCalculatorSettings("K", after).calculated().previousMonthUnits());
        assertNull(api.getProfitCalculatorSettings("K", after).calculated().accountingCostPerUnitRon());
        assertEquals("0.21", settings.general().values().get("vatRate"));
        amount("33300", new BigDecimal(totals.employeeTotalRon()));
        amount("11015", new BigDecimal(totals.miscellaneousTotalRon()));
        assertEquals(new BigDecimal("1600").divide(BigDecimal.valueOf(115), MathContext.DECIMAL128),
                new BigDecimal(totals.accountingCostPerUnitRon()));
        assertNull(totals.interestCostPerUnitRon());
        var active = read().products().getFirst().calculated();
        assertEquals(7L, active.previousMonthGrossUnits());
        assertEquals(new BigDecimal(totals.accountingCostPerUnitRon()), active.accountingCostPerUnitRon());
        assertEquals(new BigDecimal(totals.employeeCostPerUnitRon()), active.employeeCostPerUnitRon());
        assertEquals(new BigDecimal(totals.miscellaneousCostPerUnitRon()).multiply(new BigDecimal("1.21")),
                active.miscellaneousCostPerUnitRon());
        amount("3.388", active.geniusCostRon());

        var withoutSales = read("K").products().getFirst().calculated();
        assertNull(withoutSales.accountingCostPerUnitRon());
        assertNull(withoutSales.employeeCostPerUnitRon());
        assertNull(withoutSales.miscellaneousCostPerUnitRon());
        amount("3.388", withoutSales.geniusCostRon());

        executeFixture("UPDATE product_in_order SET quantity = NULL WHERE id = 2 AND emag_order_surrogate_id = 4");
        totals = api.getProfitCalculatorSettings("S", after).calculated();
        assertNull(totals.previousMonthUnits());
        assertNull(totals.employeeCostPerUnitRon());
        assertNull(totals.miscellaneousCostPerUnitRon());
        var unknownSales = read().products().getFirst().calculated();
        assertEquals(7L, unknownSales.previousMonthGrossUnits());
        assertNull(unknownSales.accountingCostPerUnitRon());
        assertNull(unknownSales.employeeCostPerUnitRon());
        assertNull(unknownSales.miscellaneousCostPerUnitRon());
        amount("3.388", unknownSales.geniusCostRon());
    }

    @Test
    void settingsSavesAreIndependentAndCategoryPreviewsUseTheCommittedValues() throws Exception {
        var mapper = new ObjectMapper();
        var edit = ProfitCalculatorSettings.parse(mapper, """
                {"vendorGroup":"S","section":"generalCosts","expectedRevision":1,"values":{
                 "packingCostRon":"1","courierCostRon":null,"geniusCostRon":"12",
                 "monthlyAccountingCostRon":"0","warehousePreparationCostRon":"1.250000000000000001"}}
                """);
        api.saveProfitCalculatorSettings(edit);
        assertThrows(ConflictException.class, () -> api.saveProfitCalculatorSettings(edit));
        var employeeEdit = ProfitCalculatorSettings.parse(mapper, """
                {"vendorGroup":"S","section":"employees","expectedRevision":1,"items":[
                 {"label":"Example allocation","amountRon":null},{"label":"Other allocation","amountRon":"0"}]}
                """);
        api.saveProfitCalculatorSettings(employeeEdit);
        SetupDB.setupAndUpdateDB(database);
        var settings = api.getProfitCalculatorSettings("S", CLOCK);
        assertEquals(2, settings.generalCosts().revision());
        assertEquals(2, settings.employees().revision());
        assertEquals(1, settings.general().revision());
        assertEquals(1, settings.miscellaneous().revision());
        assertNull(settings.generalCosts().values().get("courierCostRon"));
        assertEquals("0", settings.calculated().accountingCostPerUnitRon());
        assertNull(settings.employees().items().getFirst().amountRon());
        assertEquals("0", settings.employees().items().getLast().amountRon());
        assertEquals("2", api.getProfitCalculatorSettings("K", CLOCK).generalCosts().values()
                .get("warehousePreparationCostRon"));
        var loaded = read().products().getFirst().calculated();
        amount("1.250000000000000001", loaded.warehousePreparationCostRon());
        amount("5.082", loaded.geniusCostRon());
        amount("0", loaded.accountingCostPerUnitRon());
        amount("0", loaded.employeeCostPerUnitRon());
        var ownWarehousePreview = preview(new ProfitCalculatorOverrides.Request("S", "Trimmers", List.of(
                new OverrideChange("active", 0, Map.of("fulfillmentSource", "Minulescu")))));
        amount("1.250000000000000001", ownWarehousePreview.products().getFirst().calculated().parcelPreparationCostRon());
        var fbePreview = preview(new ProfitCalculatorOverrides.Request("S", "Trimmers", List.of(
                new OverrideChange("active", 0, Map.of("fulfillmentSource", "eMAG")))));
        var preview = fbePreview.products().getFirst().calculated();
        amount("4.84", preview.parcelPreparationCostRon());
        assertEquals(loaded.geniusCostRon(), preview.geniusCostRon());
        assertEquals(loaded.accountingCostPerUnitRon(), preview.accountingCostPerUnitRon());
        assertEquals(loaded.employeeCostPerUnitRon(), preview.employeeCostPerUnitRon());
        assertEquals(loaded.miscellaneousCostPerUnitRon(), preview.miscellaneousCostPerUnitRon());
    }

    @Test
    void sharedVatAppliesAcrossGroupsAndPricePreviewsWithIndependentGroupSettings() throws Exception {
        executeFixture("""
                UPDATE product SET emag_sale_price_ron = 121, income_profit_tax = 'Venit' WHERE product_code = 'active';
                INSERT INTO product (product_code, name, emag_pnk, vendor, category, retracted,
                                     emag_sale_price_ron, income_profit_tax)
                VALUES ('k-product', 'K. 1 - Product', 'K-PRODUCT', '00000000-0000-0000-0000-000000000004',
                        'Trimmers', false, 121, 'Venit');
                UPDATE profit_calculator_general_settings SET vat_rate = 0.09, income_tax_rate = 0.05,
                    monthly_capital_rate = 0.01 WHERE vendor_group = 'K';
                """);
        assertEquals(new ProfitCalculatorSharedSettings.Response(1, "0.21"), api.getProfitCalculatorSharedSettings());
        var s = read().products().getFirst().calculated();
        var k = read("K").products().getFirst().calculated();
        amount("3.39", s.turnoverTaxCostRon());
        amount("5.55", k.turnoverTaxCostRon());
        amount("0", s.transitFinancingCostRon());
        amount("0", s.postDeliveryFinancingCostRon());
        assertNull(k.transitFinancingCostRon());
        assertNull(k.postDeliveryFinancingCostRon());
        amount("3.052", k.geniusCostRon());

        var update = new ProfitCalculatorSharedSettings.Request(1, BigDecimal.ZERO);
        api.saveProfitCalculatorSharedSettings(update);
        assertThrows(ConflictException.class, () -> api.saveProfitCalculatorSharedSettings(update));
        SetupDB.setupAndUpdateDB(database);
        assertEquals(new ProfitCalculatorSharedSettings.Response(2, "0"), api.getProfitCalculatorSharedSettings());
        amount("4.02", read().products().getFirst().calculated().turnoverTaxCostRon());
        amount("6.60", read("K").products().getFirst().calculated().turnoverTaxCostRon());
        amount("3.052", read("K").products().getFirst().calculated().geniusCostRon());

        var change = new ProfitCalculatorOverrides.Request("S", "Trimmers", List.of(
                new OverrideChange("active", 0, Map.of("salePriceRon", "242"))));
        amount("7.65", preview(change).products().getFirst().calculated().turnoverTaxCostRon());
        amount("4.02", read().products().getFirst().calculated().turnoverTaxCostRon());
        api.saveProfitCalculatorOverrides(change);
        var clearPrice = new ProfitCalculatorOverrides.Request("S", "Trimmers", List.of(
                new OverrideChange("active", 1, Collections.singletonMap("salePriceRon", null))));
        amount("4.02", preview(clearPrice).products().getFirst().calculated().turnoverTaxCostRon());
        amount("7.65", read().products().getFirst().calculated().turnoverTaxCostRon());

        api.saveProfitCalculatorSharedSettings(new ProfitCalculatorSharedSettings.Request(2, null));
        assertEquals(new ProfitCalculatorSharedSettings.Response(3, null), api.getProfitCalculatorSharedSettings());
        assertNull(preview(clearPrice).products().getFirst().calculated().turnoverTaxCostRon());
        assertNull(read("K").products().getFirst().calculated().turnoverTaxCostRon());
    }

    @Test
    void replacementRatesRefreshAtomicallyAndDriveCostsInEligibleCategoryPreviews() throws Exception {
        var mirror = new EmagMirrorDB(database);
        var captured = CLOCK.instant();
        var positive = new BigDecimal("0.10");
        var minulescu = new ProfitCalculatorOverrides.Request("S", "Trimmers", List.of(
                new OverrideChange("active", 0, Map.of("fulfillmentSource", "Minulescu"))));
        var fbe = new ProfitCalculatorOverrides.Request("S", "Trimmers", List.of(
                new OverrideChange("active", 0, Map.of("fulfillmentSource", "eMAG"))));
        assertNull(read().products().getFirst().calculated().replacementRate());
        assertNull(read().products().getFirst().calculated().inflationCostRon());

        assertEquals(2, mirror.replaceProfitCalculatorReplacementRates(
                Map.of("ACTIVE", positive, "RETRACTED", BigDecimal.ZERO), captured));
        var loaded = read();
        amount("0.10", loaded.products().getFirst().calculated().replacementRate());
        assertNull(loaded.products().getFirst().calculated().replacementCostRon());
        assertNull(loaded.products().getLast().calculated().replacementRate());
        amount("3.267", preview(minulescu).products().getFirst().calculated().replacementCostRon());
        amount("3.751", preview(fbe).products().getFirst().calculated().replacementCostRon());

        assertThrows(SQLException.class, () -> mirror.replaceProfitCalculatorReplacementRates(
                Map.of("ACTIVE", new BigDecimal("1.01")), captured.plusSeconds(1)));
        amount("0.10", read().products().getFirst().calculated().replacementRate());
        assertEquals(0, mirror.replaceProfitCalculatorReplacementRates(
                Map.of("ACTIVE", BigDecimal.ZERO), captured.minusSeconds(1)));
        amount("0.10", read().products().getFirst().calculated().replacementRate());

        executeFixture("UPDATE profit_calculator_general_settings SET monthly_inflation_rate = 0 WHERE vendor_group = 'S'");
        assertEquals(1, mirror.replaceProfitCalculatorReplacementRates(Map.of("ACTIVE", BigDecimal.ZERO), captured.plusSeconds(2)));
        var zero = read().products().getFirst().calculated();
        amount("0", zero.replacementRate());
        amount("0", zero.replacementCostRon());
        amount("0", zero.inflationCostRon());

        assertEquals(1, mirror.replaceProfitCalculatorReplacementRates(Map.of("active", positive), captured.plusSeconds(3)));
        var unknown = preview(fbe).products().getFirst().calculated();
        assertNull(unknown.replacementRate());
        assertNull(unknown.replacementCostRon());
        amount("0", unknown.inflationCostRon());
    }

    private void executeFixture(String sql) throws SQLException {
        try (var db = DriverManager.getConnection(url, properties); var statement = db.createStatement()) {
            statement.execute("SET search_path TO " + schema);
            statement.execute(sql);
        }
    }

    private ProfitCalculatorCategory.Response read() throws Exception {
        return read("S");
    }

    private ProfitCalculatorCategory.Response read(String vendorGroup) throws Exception {
        // Fix the business calendar without widening the production overload's visibility.
        var method = API.class.getDeclaredMethod("getProfitCalculatorCategory", String.class, String.class, Clock.class);
        method.setAccessible(true);
        return (ProfitCalculatorCategory.Response) method.invoke(api, vendorGroup, "Trimmers", CLOCK);
    }

    private ProfitCalculatorCategory.Response preview(ProfitCalculatorOverrides.Request request) throws Exception {
        var method = API.class.getDeclaredMethod("previewProfitCalculatorCategory",
                ProfitCalculatorOverrides.Request.class, Clock.class);
        method.setAccessible(true);
        return (ProfitCalculatorCategory.Response) method.invoke(api, request, CLOCK);
    }

    private static void amount(String expected, BigDecimal actual) {
        assertEquals(0, new BigDecimal(expected).compareTo(actual));
    }
}
