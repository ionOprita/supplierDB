package ro.sellfluence.db;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import ro.sellfluence.db.OverviewTable.ProductDay;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Uses only an explicitly supplied disposable PostgreSQL database and an isolated schema. */
class OverviewTableIntegrationTest {
    private static final LocalDate THROUGH = LocalDate.of(2026, 11, 3);
    private static final UUID ALPHA = new UUID(0, 1);
    private static final UUID ALPHA_FBE = new UUID(0, 2);
    private static final UUID BETA = new UUID(0, 3);
    private static final UUID FALLBACK_A = new UUID(0, 4);
    private static final UUID FALLBACK_B = new UUID(0, 5);

    private Connection db;
    private String schema;
    private int nextSnapshot = 1;
    private int nextItem = 1;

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
        schema = "overview_test_" + UUID.randomUUID().toString().replace("-", "");
        execute("CREATE SCHEMA " + schema);
        db.setSchema(schema);
        execute("CREATE TABLE vendor (id UUID PRIMARY KEY, vendor_name TEXT, company_name TEXT)");
        execute("CREATE TABLE product (emag_pnk TEXT, name TEXT, vendor UUID)");
        execute("""
                CREATE TABLE emag_order (
                    surrogate_id INTEGER PRIMARY KEY, vendor_id UUID, id TEXT,
                    status INTEGER, date TIMESTAMP, modified TIMESTAMP,
                    UNIQUE (vendor_id, id, status)
                )
                """);
        execute("""
                CREATE TABLE product_in_order (
                    id INTEGER, emag_order_surrogate_id INTEGER, product_id INTEGER, mkt_id INTEGER,
                    part_number_key TEXT, quantity INTEGER, initial_qty INTEGER,
                    PRIMARY KEY (id, emag_order_surrogate_id)
                )
                """);
        execute("CREATE TABLE rma_result (emag_id INTEGER PRIMARY KEY, order_id TEXT, request_status INTEGER, date TIMESTAMP)");
        execute("""
                CREATE TABLE emag_returned_products (
                    id INTEGER PRIMARY KEY, emag_id INTEGER, product_id INTEGER,
                    product_emag_id INTEGER, quantity INTEGER
                )
                """);
        vendor(ALPHA, "Alpha main", "Alpha SRL");
        vendor(ALPHA_FBE, "Alpha FBE", " Alpha SRL ");
        vendor(BETA, "Beta main", "Beta SRL");
        db.commit();
    }

    @AfterEach
    void dropIsolatedSchema() throws SQLException {
        if (db != null) {
            try (var connection = db) {
                db.rollback();
                db.setAutoCommit(true);
                db.setSchema("public");
                if (schema != null) execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
            }
        }
    }

    @Test
    void combinesCompanyAccountsAndKeepsMissingCompanyVendorsSeparateIncludingZeroActivity() throws SQLException {
        vendor(FALLBACK_A, "Same fallback", null);
        vendor(FALLBACK_B, "Same fallback", " \t ");
        item(order(ALPHA, "main", 4, "2026-11-01T00:00:00", null), 101, 201);
        item(order(ALPHA_FBE, "fbe", 4, "2026-11-01T12:00:00", null), 101, 201);
        item(order(FALLBACK_A, "first-fallback", 4, "2026-11-02T12:00:00", null), 101, 201);
        item(order(FALLBACK_B, "second-fallback", 4, "2026-11-03T12:00:00", null), 101, 201);

        var data = OverviewTable.read(db, THROUGH);

        assertEquals("2026-11", data.month());
        assertEquals("2026-11-03", data.throughDate());
        assertEquals(List.of("2026-11-01", "2026-11-02", "2026-11-03"), data.days());
        assertEquals(List.of("Alpha SRL", "Beta SRL", "Same fallback", "Same fallback"),
                data.companies().stream().map(OverviewTable.CompanySeries::name).toList());
        var expectedKeys = List.of("company:Alpha SRL", "company:Beta SRL",
                "vendor:" + FALLBACK_A, "vendor:" + FALLBACK_B);
        assertEquals(expectedKeys, data.companies().stream().map(OverviewTable.CompanySeries::key).toList());
        assertEquals(4L, data.companies().stream().map(OverviewTable.CompanySeries::key).distinct().count());
        assertEquals(expectedKeys, OverviewTable.read(db, THROUGH.minusMonths(1)).companies().stream()
                .map(OverviewTable.CompanySeries::key).toList());
        assertEquals(List.of(2L, 0L, 0L), data.companies().get(0).orders());
        assertEquals(List.of(0L, 0L, 0L), data.companies().get(1).orders());
        assertEquals(List.of(0L, 1L, 0L), data.companies().get(2).orders());
        assertEquals(List.of(0L, 0L, 1L), data.companies().get(3).orders());
        assertTrue(data.companies().stream().allMatch(c -> c.returns().equals(List.of(0L, 0L, 0L))));
        assertEquals(0, data.unassignedReturns());
    }

    @Test
    void keepsFallbackCompanyKeyWhenTheVendorDisplayNameChanges() throws SQLException {
        vendor(FALLBACK_A, "Original display name", null);
        var before = company(OverviewTable.read(db, THROUGH), "Original display name");
        try (var statement = db.prepareStatement("UPDATE vendor SET vendor_name = ? WHERE id = ?")) {
            statement.setString(1, "Renamed display name");
            statement.setObject(2, FALLBACK_A);
            statement.executeUpdate();
        }

        var after = company(OverviewTable.read(db, THROUGH.minusMonths(1)), "Renamed display name");

        assertEquals("vendor:" + FALLBACK_A, before.key());
        assertEquals(before.key(), after.key());
    }

    @Test
    void selectsUnitsOnceForTheMonthThenBucketsTheirSnapshotDatesAndCompanies() throws SQLException {
        quantityOrder(ALPHA, "snapshots", 4, "2026-11-01T09:00:00", "PNK", 4, 4);
        quantityOrder(ALPHA, "snapshots", 5, "2026-11-02T09:00:00", "PNK", 3, 4);
        quantityOrder(ALPHA, "old-sale", 4, "2026-10-31T23:00:00", "PNK", 4, 4);
        quantityOrder(ALPHA, "old-sale", 5, "2026-11-01T12:00:00", "PNK", 1, 4);
        quantityOrder(ALPHA, "returned-only", 5, "2026-11-02T10:00:00", "PNK", 1, 5);
        quantityOrder(ALPHA, "later-canceled", 4, "2026-11-01T10:00:00", "PNK", 2, 2);
        quantityOrder(ALPHA, "later-canceled", 0, "2026-11-02T10:00:00", "PNK", 0, 2);
        quantityOrder(ALPHA, "shared-id", 4, "2026-11-03T12:00:00", "PNK", 3, 3);
        quantityOrder(BETA, "shared-id", 4, "2026-11-03T12:00:00", "PNK", 7, 7);
        var multiple = order(ALPHA, "multiple-products", 4, "2026-11-02T12:00:00", null);
        item(multiple, 101, 201, "PNK", 2, 2);
        item(multiple, 102, 202, "OTHER", 3, 3);
        quantityOrder(ALPHA, "signed", 4, "2026-11-03T13:00:00", "PNK", -2, 10);
        quantityOrder(ALPHA, "zero", 4, "2026-11-03T13:00:00", "PNK", 0, 6);
        quantityOrder(ALPHA, "zero", 5, "2026-11-03T14:00:00", "PNK", 0, 6);
        quantityOrder(ALPHA, "midnight", 4, "2026-11-01T00:00:00", "PNK", 2, 2);
        quantityOrder(ALPHA, "last-second", 4, "2026-11-03T23:59:59", "PNK", 6, 6);
        quantityOrder(ALPHA, "tomorrow", 4, "2026-11-04T00:00:00", "PNK", 11, 11);
        for (int status = 0; status < 4; status++) {
            quantityOrder(ALPHA, "ineligible-" + status, status, "2026-11-02T12:00:00", "PNK", 100, 100);
        }

        var data = OverviewTable.read(db, THROUGH);

        assertEquals(List.of(12L, 10L, 4L), company(data, "Alpha SRL").orders());
        assertEquals(List.of(0L, 0L, 7L), company(data, "Beta SRL").orders());
        var period = Map.of(THROUGH.withDayOfMonth(1), THROUGH);
        var expectedTotal = OrderQuantityTable.countForProductPeriods(db, "PNK", period).get(THROUGH.withDayOfMonth(1))
                + OrderQuantityTable.countForProductPeriods(db, "OTHER", period).get(THROUGH.withDayOfMonth(1));
        assertEquals(expectedTotal,
                data.companies().stream().flatMap(c -> c.orders().stream()).mapToLong(Long::longValue).sum());
    }

    @Test
    void sumsFinalizedReturnedUnitsOncePerRequestRegardlessOfSnapshotsUsingRequestDate() throws SQLException {
        var first = order(ALPHA, "old-order", 4, "2026-10-01T09:00:00", null);
        var returned = order(ALPHA, "old-order", 5, "2026-10-01T09:00:00", "2026-11-02T09:00:00");
        order(ALPHA_FBE, "old-order", 4, "2026-10-01T09:00:00", null);
        item(first, 101, 201);
        item(first, 102, 202);
        item(returned, 101, 201);
        item(returned, 102, 202);
        rma(100, "old-order", 7, "2026-11-01T00:00:00");
        returnedItem(100, 101, 201, 10);
        returnedItem(100, 102, 202, 2);
        rma(101, "old-order", 7, "2026-11-02T12:00:00");
        returnedItem(101, 101, 201, 1);
        rma(102, "old-order", 7, "2026-10-31T23:59:59");
        returnedItem(102, 101, 201, 90);
        rma(103, "old-order", 7, "2026-11-04T00:00:00");
        returnedItem(103, 101, 201, 90);
        rma(104, "old-order", 7, "2026-11-03T23:59:59");
        for (int status = 1; status < 7; status++) {
            rma(110 + status, "old-order", status, "2026-11-03T12:00:00");
            returnedItem(110 + status, 101, 201, 90);
        }

        var data = OverviewTable.read(db, THROUGH);

        assertEquals(List.of(12L, 1L, 0L), company(data, "Alpha SRL").returns());
        assertEquals(List.of(0L, 0L, 0L), company(data, "Alpha SRL").orders());
        assertEquals(List.of(0L, 0L, 0L), company(data, "Beta SRL").returns());
        assertEquals(0, data.unassignedReturns());
    }

    @Test
    void resolvesCollidingOrderIdsOnlyWhenExactlyOneCompanyMatchesEveryReturnedProductAcrossItsSnapshots() throws SQLException {
        var first = order(ALPHA, "collision", 4, "2026-10-01T09:00:00", null);
        var returned = order(ALPHA, "collision", 5, "2026-10-01T09:00:00", null);
        var fbe = order(ALPHA_FBE, "collision", 4, "2026-10-01T09:00:00", null);
        var beta = order(BETA, "collision", 4, "2026-10-01T09:00:00", null);
        item(first, 101, 201);
        item(returned, 102, 202);
        item(fbe, 103, 203);
        item(beta, 101, 201);
        item(beta, 104, 204);
        rma(200, "collision", 7, "2026-11-01T12:00:00");
        returnedItem(200, 101, 201, 1);
        returnedItem(200, 102, 202, 1);
        returnedItem(200, 103, 203, 1);
        rma(201, "collision", 7, "2026-11-02T12:00:00");
        returnedItem(201, 104, 204, 7);

        var data = OverviewTable.read(db, THROUGH);

        assertEquals(List.of(3L, 0L, 0L), company(data, "Alpha SRL").returns());
        assertEquals(List.of(0L, 7L, 0L), company(data, "Beta SRL").returns());
        assertEquals(0, data.unassignedReturns());
    }

    @Test
    void preservesSignedAndZeroReturnedQuantitiesForAssignedAndUnassignedRequests() throws SQLException {
        order(ALPHA, "known-owner", 4, "2026-10-01T09:00:00", null);
        rma(250, "known-owner", 7, "2026-11-01T12:00:00");
        returnedItem(250, 101, 201, 2);
        returnedItem(250, 102, 202, 2);
        returnedItem(250, 103, 203, -5);
        rma(251, "known-owner", 7, "2026-11-02T12:00:00");
        returnedItem(251, 101, 201, 0);
        rma(252, "unknown-owner", 7, "2026-11-01T12:00:00");
        returnedItem(252, 101, 201, -3);

        var data = OverviewTable.read(db, THROUGH);

        assertEquals(List.of(-1L, 0L, 0L), company(data, "Alpha SRL").returns());
        assertEquals(-3, data.unassignedReturns());
    }

    @Test
    void includesCatalogAndObservedCompanyMembershipAndOnlyNonzeroProductDays() throws SQLException {
        product("CATALOG", "Archived option", ALPHA);
        product("MINE", "Named product", BETA);
        product("TIE-B", "Same name", BETA);
        product("TIE-A", "Same name", ALPHA);
        product(" ", "Unlinked product", ALPHA);
        quantityOrder(ALPHA_FBE, "alpha-sale", 4, "2026-11-01T10:00:00", "MINE", 2, 2);
        quantityOrder(ALPHA, "zero", 4, "2026-11-02T10:00:00", "MINE", 0, 0);
        quantityOrder(BETA, "beta-sale", 4, "2026-11-03T10:00:00", "UNCATALOGUED", -2, 2);
        var old = order(ALPHA, "old-mine", 4, "2026-10-01T09:00:00", null);
        item(old, 101, 201, "MINE", 2, 2);
        rma(400, "old-mine", 7, "2026-11-01T11:00:00");
        returnedItem(400, 101, 201, -1);

        var data = OverviewTable.read(db, THROUGH);

        assertEquals(List.of("CATALOG", "MINE", "TIE-A", "TIE-B", "UNCATALOGUED"),
                data.products().stream().map(OverviewTable.ProductSeries::pnk).toList());
        var catalog = product(data, "CATALOG");
        assertEquals(List.of("company:Alpha SRL"), catalog.companyKeys());
        assertTrue(catalog.days().isEmpty());
        var mine = product(data, "MINE");
        assertEquals(List.of("company:Alpha SRL", "company:Beta SRL"), mine.companyKeys());
        assertEquals(List.of(new ProductDay("company:Alpha SRL", 1, 2, -1)), mine.days());
        var historical = product(data, "UNCATALOGUED");
        assertEquals("UNCATALOGUED", historical.name());
        assertEquals(List.of("company:Beta SRL"), historical.companyKeys());
        assertEquals(List.of(new ProductDay("company:Beta SRL", 3, -2, 0)), historical.days());
        assertEquals(List.of(2L, 0L, 0L), company(data, "Alpha SRL").orders());
        assertEquals(List.of(-1L, 0L, 0L), company(data, "Alpha SRL").returns());
    }

    @Test
    void productSeriesUsesOneStableLineWhenTheSelectedOrderSnapshotRepeatsAPnk() throws SQLException {
        int snapshot = order(ALPHA, "repeated-pnk", 4, "2026-11-02T10:00:00", null);
        item(snapshot, 101, 201, "REPEATED", 2, 2);
        item(snapshot, 101, 201, "REPEATED", 7, 7);

        var data = OverviewTable.read(db, THROUGH);

        assertEquals(List.of(new ProductDay("company:Alpha SRL", 2, 2, 0)), product(data, "REPEATED").days());
        assertTrue(List.of(2L, 7L).contains(company(data, "Alpha SRL").orders().get(1)));
    }

    @Test
    void attributesReturnLinesAfterResolvingTheirWholeRequestAndCountsEachLineOnce() throws SQLException {
        var alpha = order(ALPHA, "shared-id", 4, "2026-10-01T09:00:00", null);
        var alphaReturned = order(ALPHA, "shared-id", 5, "2026-10-01T09:00:00", null);
        var beta = order(BETA, "shared-id", 4, "2026-10-01T09:00:00", null);
        item(alpha, 101, 201, "ALPHA-ITEM", 1, 1);
        item(alphaReturned, 101, 201, "ALPHA-ITEM", 1, 1);
        item(alphaReturned, 102, 202, "ALPHA-OTHER", 1, 1);
        item(beta, 101, 201, "BETA-ITEM", 1, 1);
        rma(410, "shared-id", 7, "2026-11-01T12:00:00");
        returnedItem(410, 101, 201, 2);
        returnedItem(410, 101, 201, 2);
        returnedItem(410, 102, 202, 3);

        rma(411, "shared-id", 7, "2026-11-02T12:00:00");
        returnedItem(411, 101, 201, 6);

        var before = order(ALPHA, "conflicting-pnk", 4, "2026-10-02T09:00:00", null);
        var after = order(ALPHA, "conflicting-pnk", 5, "2026-10-02T09:00:00", null);
        item(before, 105, 205, "PNK-BEFORE", 1, 1);
        item(after, 105, 205, "PNK-AFTER", 1, 1);
        rma(412, "conflicting-pnk", 7, "2026-11-03T12:00:00");
        returnedItem(412, 105, 205, 4);
        returnedItem(412, 105, 999, 5);

        var data = OverviewTable.read(db, THROUGH);

        assertEquals(6, data.unassignedReturns());
        assertEquals(List.of(7L, 0L, 9L), company(data, "Alpha SRL").returns());
        assertEquals(List.of(0L, 0L, 0L), company(data, "Beta SRL").returns());
        assertEquals(List.of("ALPHA-ITEM", "ALPHA-OTHER"),
                data.products().stream().map(OverviewTable.ProductSeries::pnk).toList());
        assertEquals(List.of(new ProductDay("company:Alpha SRL", 1, 0, 4)), product(data, "ALPHA-ITEM").days());
        assertEquals(List.of(new ProductDay("company:Alpha SRL", 1, 0, 3)), product(data, "ALPHA-OTHER").days());
    }

    @Test
    void reportsMissingAndAmbiguousOwnersWithoutArbitraryAssignment() throws SQLException {
        var alpha = order(ALPHA, "collision", 4, "2026-10-01T09:00:00", null);
        var beta = order(BETA, "collision", 4, "2026-10-01T09:00:00", null);
        item(alpha, 101, 201);
        item(beta, 101, 201);
        rma(300, "missing-order", 7, "2026-11-01T12:00:00");
        returnedItem(300, 999, 999, 4);
        rma(301, "collision", 7, "2026-11-01T12:00:00");
        rma(302, "collision", 7, "2026-11-02T12:00:00");
        returnedItem(302, 101, 201, 5);
        rma(303, "collision", 7, "2026-11-03T12:00:00");
        returnedItem(303, 101, 999, 6);

        var data = OverviewTable.read(db, THROUGH);

        assertEquals(15, data.unassignedReturns());
        assertTrue(data.companies().stream().allMatch(c -> c.returns().equals(List.of(0L, 0L, 0L))));
    }

    @Test
    void includesLeapDayAndSupportsAnEmptyCompanyList() throws SQLException {
        item(order(ALPHA, "leap-day", 4, "2028-02-29T23:59:59", null), 101, 201);
        item(order(ALPHA, "march", 4, "2028-03-01T00:00:00", null), 101, 201);

        var data = OverviewTable.read(db, LocalDate.of(2028, 2, 29));

        assertEquals("2028-02", data.month());
        assertEquals(29, data.days().size());
        assertEquals("2028-02-29", data.days().getLast());
        assertEquals(1L, company(data, "Alpha SRL").orders().getLast());
        assertEquals(1L, company(data, "Alpha SRL").orders().stream().mapToLong(Long::longValue).sum());
        execute("DELETE FROM vendor");
        assertTrue(OverviewTable.read(db, THROUGH).companies().isEmpty());
    }

    @Test
    void rangeKeepsMonthlySnapshotSelectionAndClipsOnlyTheSelectedEventDates() throws SQLException {
        var october = order(ALPHA, "shared-across-months", 4, "2026-10-30T00:00:00", null);
        var november = order(ALPHA, "shared-across-months", 5, "2026-11-01T10:00:00", null);
        item(october, 101, 201, "PAIRED", 4, 4);
        item(november, 101, 201, "PAIRED", 2, 9);

        quantityOrder(ALPHA, "before-start", 4, "2026-10-29T23:59:59", "BEFORE-START", 1, 1);
        quantityOrder(ALPHA, "before-start", 5, "2026-10-31T12:00:00", "BEFORE-START", 1, 30);
        quantityOrder(ALPHA, "after-end", 5, "2026-11-02T10:00:00", "AFTER-END", 1, 30);
        quantityOrder(ALPHA, "after-end", 4, "2026-11-03T00:00:00", "AFTER-END", 1, 1);
        quantityOrder(ALPHA, "after-today", 5, "2026-11-02T12:00:00", "AVAILABLE", 1, 8);
        quantityOrder(ALPHA, "after-today", 4, "2026-11-04T00:00:00", "AVAILABLE", 1, 1);

        rma(510, "shared-across-months", 7, "2026-10-31T00:00:00");
        returnedItem(510, 101, 201, 2);
        rma(511, "shared-across-months", 7, "2026-11-02T23:59:59");
        returnedItem(511, 101, 201, 3);
        rma(512, "shared-across-months", 7, "2026-11-03T00:00:00");
        returnedItem(512, 101, 201, 35);
        rma(513, "unknown-owner", 7, "2026-10-29T23:59:59");
        returnedItem(513, 105, 205, 50);
        rma(514, "unknown-owner", 7, "2026-11-01T12:00:00");
        returnedItem(514, 105, 205, 5);

        var range = OverviewTable.readRange(db, LocalDate.of(2026, 10, 30), THROUGH.minusDays(1), THROUGH);

        assertEquals("2026-10-30", range.fromDate());
        assertEquals("2026-11-02", range.throughDate());
        assertEquals(List.of("2026-10-30", "2026-10-31", "2026-11-01", "2026-11-02"), range.days());
        var company = range.companies().stream().filter(c -> c.name().equals("Alpha SRL")).findFirst().orElseThrow();
        assertEquals(List.of(4L, 0L, 9L, 8L), company.orders());
        assertEquals(List.of(0L, 2L, 0L, 3L), company.returns());
        assertEquals(5, range.unassignedReturns());
        assertEquals(List.of("AVAILABLE", "PAIRED"), range.products().stream().map(OverviewTable.ProductSeries::pnk).toList());
        assertEquals(List.of(new ProductDay("company:Alpha SRL", 4, 8, 0)), range.products().getFirst().days());
        assertEquals(List.of(new ProductDay("company:Alpha SRL", 1, 4, 0),
                new ProductDay("company:Alpha SRL", 2, 0, 2), new ProductDay("company:Alpha SRL", 3, 9, 0),
                new ProductDay("company:Alpha SRL", 4, 0, 3)), range.products().getLast().days());
    }

    @Test
    void fullLeapMonthRangeHasIdenticalCountsAndProductsToMonthMode() throws SQLException {
        var sale = order(ALPHA, "leap-day", 4, "2028-02-29T23:59:59", null);
        item(sale, 101, 201, "LEAP", 4, 4);
        rma(520, "leap-day", 7, "2028-02-29T23:59:59");
        returnedItem(520, 101, 201, 1);
        rma(521, "unknown-owner", 7, "2028-02-01T00:00:00");
        returnedItem(521, 105, 205, 3);
        var leapDay = LocalDate.of(2028, 2, 29);

        var month = OverviewTable.read(db, leapDay);
        var range = OverviewTable.readRange(db, leapDay.withDayOfMonth(1), leapDay, leapDay.plusDays(2));

        assertEquals(29, range.days().size());
        assertEquals(List.of(new ProductDay("company:Alpha SRL", 29, 4, 1)), range.products().getFirst().days());
        assertEquals(new OverviewTable.RangeData("2028-02-01", month.throughDate(), month.days(), month.companies(),
                month.unassignedReturns(), month.products()), range);
    }

    private static OverviewTable.CompanySeries company(OverviewTable.OverviewData data, String name) {
        return data.companies().stream().filter(c -> c.name().equals(name)).findFirst().orElseThrow();
    }

    private static OverviewTable.ProductSeries product(OverviewTable.OverviewData data, String pnk) {
        return data.products().stream().filter(p -> p.pnk().equals(pnk)).findFirst().orElseThrow();
    }

    private void product(String pnk, String name, UUID vendor) throws SQLException {
        try (var statement = db.prepareStatement("INSERT INTO product VALUES (?, ?, ?)")) {
            statement.setString(1, pnk);
            statement.setString(2, name);
            statement.setObject(3, vendor);
            statement.executeUpdate();
        }
    }

    private void vendor(UUID id, String name, String company) throws SQLException {
        try (var statement = db.prepareStatement("INSERT INTO vendor VALUES (?, ?, ?)")) {
            statement.setObject(1, id);
            statement.setString(2, name);
            statement.setString(3, company);
            statement.executeUpdate();
        }
    }

    private int order(UUID vendor, String id, int status, String date, String modified) throws SQLException {
        var surrogate = nextSnapshot++;
        try (var statement = db.prepareStatement("INSERT INTO emag_order VALUES (?, ?, ?, ?, ?, ?)")) {
            statement.setInt(1, surrogate);
            statement.setObject(2, vendor);
            statement.setString(3, id);
            statement.setInt(4, status);
            statement.setTimestamp(5, Timestamp.valueOf(LocalDateTime.parse(date)));
            statement.setTimestamp(6, modified == null ? null : Timestamp.valueOf(LocalDateTime.parse(modified)));
            statement.executeUpdate();
        }
        return surrogate;
    }

    private void item(int surrogate, int product, int marketplaceProduct) throws SQLException {
        item(surrogate, product, marketplaceProduct, "PNK" + product, 1, 1);
    }

    private void quantityOrder(UUID vendor, String id, int status, String date,
                               String pnk, Integer quantity, Integer initial) throws SQLException {
        var surrogate = order(vendor, id, status, date, null);
        item(surrogate, 1000 + nextItem, 2000 + nextItem, pnk, quantity, initial);
    }

    private void item(int surrogate, int product, int marketplaceProduct,
                      String pnk, Integer quantity, Integer initial) throws SQLException {
        try (var statement = db.prepareStatement("INSERT INTO product_in_order VALUES (?, ?, ?, ?, ?, ?, ?)")) {
            statement.setInt(1, nextItem++);
            statement.setInt(2, surrogate);
            statement.setInt(3, product);
            statement.setInt(4, marketplaceProduct);
            statement.setString(5, pnk);
            statement.setObject(6, quantity);
            statement.setObject(7, initial);
            statement.executeUpdate();
        }
    }

    private void rma(int id, String order, int status, String date) throws SQLException {
        try (var statement = db.prepareStatement("INSERT INTO rma_result VALUES (?, ?, ?, ?)")) {
            statement.setInt(1, id);
            statement.setString(2, order);
            statement.setInt(3, status);
            statement.setTimestamp(4, Timestamp.valueOf(LocalDateTime.parse(date)));
            statement.executeUpdate();
        }
    }

    private void returnedItem(int rma, int product, int marketplaceProduct, int quantity) throws SQLException {
        try (var statement = db.prepareStatement("INSERT INTO emag_returned_products VALUES (?, ?, ?, ?, ?)")) {
            statement.setInt(1, nextItem++);
            statement.setInt(2, rma);
            statement.setInt(3, product);
            statement.setInt(4, marketplaceProduct);
            statement.setInt(5, quantity);
            statement.executeUpdate();
        }
    }

    private void execute(String sql) throws SQLException {
        try (var statement = db.createStatement()) {
            statement.execute(sql);
        }
    }
}
