package ro.sellfluence.db;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import ro.sellfluence.apphelper.MarketStatisticsParser.Period;
import ro.sellfluence.apphelper.MarketStatisticsParser.Product;
import ro.sellfluence.apphelper.MarketStatisticsParser.Tab;
import ro.sellfluence.db.MarketReportsTable.Sheet;
import ro.sellfluence.db.MarketReportsTable.Workbook;
import ro.sellfluence.db.versions.EmagMirrorDBVersion68;
import ro.sellfluence.db.versions.EmagMirrorDBVersion69;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class MarketReportsTableIntegrationTest {
    private Connection db;
    private static final Product P = new Product("PNK", "A\tB\nC\\D", null, 8);
    private static final Product Q = new Product("OTHER", "Competitor", null, 9);

    @BeforeEach
    void start() throws Exception {
        var url = System.getenv("ADS_TEST_DB_URL");
        assumeTrue(url != null && !url.isBlank(), "Requires a disposable PostgreSQL database");
        var config = new Properties();
        for (String key : List.of("user", "password")) {
            String value = System.getenv("ADS_TEST_DB_" + key.toUpperCase(java.util.Locale.ROOT));
            if (value != null) config.setProperty(key, value);
        }
        db = DriverManager.getConnection(url, config);
        db.setAutoCommit(false);
        String schema = "market_test_" + UUID.randomUUID().toString().replace("-", "");
        try (var s = db.createStatement()) {
            s.execute("CREATE SCHEMA " + schema);
            s.execute("SET LOCAL search_path TO " + schema);
        }
        EmagMirrorDBVersion68.version68(db);
        EmagMirrorDBVersion69.version69(db);
    }

    @AfterEach
    void cleanup() throws Exception {
        if (db != null) try (var connection = db) { connection.rollback(); }
    }

    @Test
    void prefersOneSourceForTheEntireMonthAndComputesComparableGrowth() throws Exception {
        var archive = book("archive", "v2", false, 12, List.of(
                point(null, 1, 200), point("PNK", 1, 17), point("OTHER", 1, 10),
                point(null, 2, 150), point("PNK", 2, 20), point("OTHER", 2, 3),
                point(null, 3, 10), point("PNK", 3, 5), point("OTHER", 3, -1)));
        var update = book("update", "v1", true, 1, List.of(point(null, 1, 100), point("PNK", 1, 10),
                point("OTHER", 2, 8), point(null, 4, 0), point("PNK", 4, 0),
                point(null, 5, 50), point("PNK", 5, 10), point("PNK", 7, 3)));
        assertTrue(MarketReportsTable.store(db, update));
        assertTrue(MarketReportsTable.store(db, archive));
        assertFalse(MarketReportsTable.store(db, archive));
        assertTrue(MarketReportsTable.isCurrent(db, "archive", "v2"));
        assertEquals(List.of("100", "150", "10", "0", "50", "?"),
                values("SELECT units FROM market_category_month ORDER BY month"));
        assertEquals(List.of("?", "50", "-140", "-10", "?", "?"),
                values("SELECT mom_units FROM market_category_month ORDER BY month"));
        assertEquals(List.of("10", "20", "5", "0", "10", "3"),
                values("SELECT units FROM market_product_month WHERE pnk='PNK' ORDER BY month"));
        assertEquals(List.of("?", "10", "-15", "-5", "?", "?"),
                values("SELECT mom_units FROM market_product_month WHERE pnk='PNK' ORDER BY month"));
        assertEquals(List.of("3", "-1"), values("SELECT units FROM market_product_month WHERE pnk='OTHER' ORDER BY month"));
        assertEquals(List.of(P.name()), values("SELECT distinct name FROM market_product_month WHERE pnk='PNK'"));
        assertEquals(List.of("90"), values("""
                SELECT difference FROM market_report_month_audit a JOIN market_report_selected_month s USING(sheet_id,month)
                WHERE month=DATE '2026-01-01'
                """));
        assertEquals(List.of("update/17/F8/100 vs archive/17/F8/200"), values("""
                SELECT concat_ws('/',selected_file,selected_tab,selected_cell,selected_units) || ' vs ' ||
                    concat_ws('/',other_file,other_tab,other_cell,other_units) FROM market_report_overlap
                """));
        assertEquals(new MarketReportsTable.Counts(2, 6, 8, 2, 1), MarketReportsTable.counts(db));
        var firstPage = MarketReportsTable.diagnostics(db, 0, 1);
        assertTrue(firstPage.more());
        var overlap = firstPage.issues().getFirst();
        assertEquals("update", overlap.fileId());
        assertEquals("archive", overlap.otherFileId());
        assertEquals("F8", overlap.otherCell());
        assertTrue(overlap.message().contains("100"));
        var warnings = MarketReportsTable.diagnostics(db, 1, 2);
        assertFalse(warnings.more());
        assertEquals(2, warnings.issues().size());
        assertEquals("B7", warnings.issues().getFirst().cell());
        assertNull(warnings.issues().getFirst().otherFileId());
    }

    @Test
    void failedWorkbookRollsBackAndLateOlderRevisionCannotReplaceNewerData() throws Exception {
        var newest = book("f", "v2", false, 7, List.of(point(null, 1, 20)));
        var stale = book("f", "v1", false, 5, List.of(point(null, 1, 10)));
        MarketReportsTable.store(db, newest);
        MarketReportsTable.store(db, stale);
        var save = db.setSavepoint();
        var invalid = book("f", "v3", false, 8, List.of(point("UNDECLARED", 1, 50)));
        assertThrows(SQLException.class, () -> MarketReportsTable.store(db, invalid));
        db.rollback(save);
        assertFalse(MarketReportsTable.isCurrent(db, "f", "v3"));
        assertEquals(List.of("20"), values("SELECT units FROM market_category_month"));
        assertEquals(List.of("10", "20"), values("SELECT units FROM market_report_month ORDER BY units"));
    }

    @Test
    void upgradesTheLegacyMarketSchemaAndRefreshesAnUnchangedWorkbook() throws Exception {
        MarketReportsTable.store(db, book("legacy", "1/source", false, 1, List.of(point(null, 1, 20))));
        try (var s = db.createStatement()) {
            s.execute("ALTER TABLE market_report_product DROP COLUMN average_price, DROP COLUMN units_per_order, DROP COLUMN monthly_gmv");
            s.execute("DROP TABLE profit_calculator_simulation");
        }

        EmagMirrorDBVersion69.version69(db);

        var old = MikiReports.report(db, "legacy", null, null, null, 1);
        assertEquals(BigInteger.valueOf(20), old.categoryTotals().getFirst().units());
        assertNull(old.products().getFirst().monthlyGmv());
        assertEquals(List.of("1"), values("SELECT id FROM profit_calculator_simulation"));

        var product = new Product(P.pnk(), P.name(), P.link(), P.row(), null, BigDecimal.ONE, BigDecimal.TEN);
        var sheet = new Sheet(17, "Statistici RO", new Tab("RO", List.of(product), List.of(point(null, 1, 20)), List.of()));
        var refresh = new Workbook("legacy", "2/source", "legacy", "folder", "Generators", false,
                Instant.parse("2026-12-01T10:00:00Z"), List.of(sheet));
        assertTrue(MarketReportsTable.store(db, refresh));
        var refreshed = MikiReports.report(db, "legacy", null, null, null, 1).products().getFirst();
        assertEquals(BigDecimal.TEN, refreshed.monthlyGmv());
        assertEquals(BigDecimal.ZERO, refreshed.returnPercent());
    }

    @Test
    void mikiResolvesCurrentWorkbookAndCountryIndependentlyOfCategoryCode() throws Exception {
        var archive = new Sheet(17, "Statistici RO", new Tab("RO", List.of(P), List.of(point(null, 1, 1)), List.of()));
        var hu = new Sheet(3, "Statistici HU", new Tab("HU", List.of(Q), List.of(point(null, 1, 12)), List.of()));
        var ro = new Sheet(17, "Statistici RO", new Tab("RO", List.of(P), List.of(point(null, 1, 20)), List.of()));
        var bg = new Sheet(0, "Statistici BG", new Tab("BG", List.of(Q), List.of(point(null, 1, 30)), List.of()));
        MarketReportsTable.store(db, new Workbook("coase", "v1", "247. Coase Archive", "Archive",
                "247", false, Instant.parse("2026-12-01T10:00:00Z"), List.of(archive)));
        MarketReportsTable.store(db, new Workbook("coase", "v2", "247. Coase", "Update",
                "247", true, Instant.parse("2026-12-02T10:00:00Z"), List.of(hu, ro)));
        MarketReportsTable.store(db, new Workbook("qmobili", "v1", "247. Qmobili", "Archive",
                "247", false, Instant.parse("2026-12-01T10:00:00Z"), List.of(bg)));

        assertEquals(List.of("coase", "qmobili"),
                MikiReports.catalog(db, "247.").stream().map(MikiReports.WorkbookOption::fileId).toList());
        assertEquals(List.of("Update"),
                MikiReports.catalog(db, "COASE").stream().map(MikiReports.WorkbookOption::folderPath).toList());
        var report = MikiReports.report(db, "coase", null, null, null, 1);
        assertEquals("RO", report.selectedSheet().country());
        assertEquals(List.of("RO", "HU"), report.sheets().stream().map(MikiReports.SheetOption::country).toList());
        assertEquals("https://docs.google.com/spreadsheets/d/coase/edit#gid=17", report.sourceUrl());
        assertEquals(BigInteger.valueOf(20), report.categoryTotals().getFirst().units());
        assertEquals(BigInteger.valueOf(12), MikiReports.report(db, "coase", 3, 2026, null, 1)
                .categoryTotals().getFirst().units());
        assertEquals("BG", MikiReports.report(db, "qmobili", null, null, null, 1).selectedSheet().country());
        assertThrows(MikiReports.NotFound.class, () -> MikiReports.report(db, "coase", 0, null, null, 1));
        assertThrows(IllegalArgumentException.class, () -> MikiReports.report(db, "coase", 3, 2025, null, 1));
    }

    @Test
    void mikiKeepsNumbersAndPublishedTotalsIndependentOfProductPagingAndSearching() throws Exception {
        var products = new ArrayList<Product>();
        products.add(new Product("Z-FIRST", "Lampa 15%", "https://www.emag.ro/product", 4,
                new BigDecimal("34.50"), new BigDecimal("0.93"), new BigDecimal("1234.56")));
        products.add(new Product("A-SECOND", "Alt produs", "https://emag.ro.evil/product", 5,
                null, new BigDecimal("1.04"), BigDecimal.ZERO));
        for (int i = 0; i < 99; i++) products.add(new Product("ITEM-" + i, "Item", null, i + 6));
        var dates = List.of(
                new Period(null, "MONTH", LocalDate.of(2025, 12, 1), 100, "D4"),
                point(null, 1, 200), point("Z-FIRST", 1, -2),
                point("Z-FIRST", 2, 6), point(null, 3, 0), point("Z-FIRST", 3, 0));
        var sheet = new Sheet(12, "Statistici RO", new Tab("RO", products, dates, List.of()));
        MarketReportsTable.store(db, new Workbook("lamps", "v1", "8. Lămpi", "Folder",
                "8", false, Instant.parse("2026-12-01T10:00:00Z"), List.of(sheet)));

        var page = MikiReports.report(db, "lamps", null, 2026, null, 1);
        assertEquals(List.of(2025, 2026), page.availableYears());
        assertEquals(17, page.columns().size());
        assertEquals(101, page.totalProducts());
        assertEquals(2, page.totalPages());
        assertEquals(100, page.products().size());
        assertEquals("Z-FIRST", page.products().getFirst().pnk());
        assertEquals("A-SECOND", page.products().get(1).pnk());
        assertNull(page.products().get(1).link());
        var firstProduct = page.products().getFirst();
        assertEquals(new BigDecimal("34.50"), firstProduct.averagePrice());
        assertEquals(new BigDecimal("7"), firstProduct.returnPercent());
        assertEquals(new BigDecimal("1234.56"), firstProduct.monthlyGmv());
        assertEquals(new BigDecimal("123.456"), firstProduct.monthlyProfit());
        assertNull(page.products().get(1).returnPercent());
        assertEquals(BigDecimal.ZERO, page.products().get(1).monthlyProfit().stripTrailingZeros());
        assertNull(page.products().get(2).monthlyProfit());
        var market = page.categoryTotals();
        assertEquals(new BigDecimal("100.00"), market.getFirst().growthPercent());
        assertNull(market.get(1).units());
        assertEquals(BigInteger.ZERO, market.get(2).units());
        assertNull(market.get(2).growthPercent());
        assertEquals(new MikiReports.Cell(BigInteger.valueOf(200), true, null), market.get(12));
        assertEquals(new MikiReports.Cell(null, false, null), market.get(13));
        var cells = page.products().getFirst().cells();
        assertEquals(BigInteger.valueOf(-2), cells.getFirst().units());
        assertEquals(BigInteger.ZERO, cells.get(2).units());
        assertEquals(new MikiReports.Cell(BigInteger.valueOf(4), false, null), cells.get(12));
        assertEquals(new MikiReports.Cell(BigInteger.valueOf(4), true, null), cells.get(16));
        assertEquals("https://www.emag.ro/product", page.products().getFirst().link());

        var lastPage = MikiReports.report(db, "lamps", null, 2026, null, 1000);
        assertEquals(2, lastPage.page());
        assertEquals(List.of("ITEM-98"), lastPage.products().stream().map(MikiReports.ProductRow::pnk).toList());
        assertEquals(market, lastPage.categoryTotals());
        var searched = MikiReports.report(db, "lamps", null, 2026, "15%", 1);
        assertEquals(1, searched.totalProducts());
        assertEquals("Z-FIRST", searched.products().getFirst().pnk());
        assertEquals(market, searched.categoryTotals());
    }

    @Test
    void successfulUpdateReplacesAllLegacyRevisionsWithoutAffectingAnotherCategoryWithTheSameCode() throws Exception {
        var archiveName = "247. RO - Coase electrice și motocoase";
        var updateName = "247. Coase electrice si Motocoase - RO-HU-BG N";
        var older = namedWorkbook("older", "v1", archiveName, "247", false, 1,
                countrySheet(17, "RO", point(null, 4, 60), point("PNK", 4, 5)));
        var latestLegacy = namedWorkbook("older", "v2", archiveName, "247", false, 2,
                countrySheet(17, "RO", point(null, 2, 80), point("PNK", 2, 9)));
        var sameCode = namedWorkbook("qmobili", "v1", "247. Qmobili - RO-HU-BG", "247", false, 2,
                countrySheet(17, "RO", point(null, 3, 100), point("PNK", 3, 12)));
        assertTrue(MarketReportsTable.store(db, older));
        assertTrue(MarketReportsTable.store(db, latestLegacy));
        assertTrue(MarketReportsTable.store(db, sameCode));
        var legacySheetIds = values("""
                SELECT s.id FROM market_report_sheet s JOIN market_report_revision r ON r.id=s.revision_id
                WHERE r.file_id='older' ORDER BY s.id
                """);
        assertEquals(2, legacySheetIds.size());

        var beforeEmptyUpdate = db.setSavepoint();
        MarketReportsTable.store(db, namedWorkbook("empty-update", "v1", updateName, "247", true, 3,
                countrySheet(18, "RO")));
        assertTrue(MarketReportsTable.isCurrent(db, "older", "v2"));
        assertTrue(MarketReportsTable.previewSuperseded(db).isEmpty());
        db.rollback(beforeEmptyUpdate);

        var validSheet = countrySheet(18, "RO", point(null, 1, 200), point("PNK", 1, 25));
        var invalidUpdate = namedWorkbook("updated", "v1", updateName, "247", true, 3,
                validSheet, countrySheet(19, "HU", point("UNDECLARED", 1, 50)));
        var beforeUpdate = db.setSavepoint();
        assertThrows(SQLException.class, () -> MarketReportsTable.store(db, invalidUpdate));
        db.rollback(beforeUpdate);
        assertTrue(MarketReportsTable.isCurrent(db, "older", "v1"));
        assertTrue(MarketReportsTable.isCurrent(db, "older", "v2"));
        assertFalse(MarketReportsTable.isCurrent(db, "updated", "v1"));
        assertTrue(MarketReportsTable.previewSuperseded(db).isEmpty());

        var update = namedWorkbook("updated", "v1", updateName, "247", true, 3, validSheet);
        assertTrue(MarketReportsTable.store(db, update));
        assertEquals(List.of("qmobili/v1", "updated/v1"),
                values("SELECT file_id || '/' || version FROM market_report_revision ORDER BY file_id"));
        var deletedIds = String.join(",", legacySheetIds);
        assertEquals(List.of("0"), values("SELECT count(*) FROM market_report_sheet WHERE id IN (" + deletedIds + ")"));
        for (String table : List.of("market_report_month", "market_report_product", "market_report_product_month")) {
            assertEquals(List.of("0"), values("SELECT count(*) FROM " + table + " WHERE sheet_id IN (" + deletedIds + ")"),
                    table);
        }
        assertEquals(List.of("2026-01-01", "2026-03-01"),
                values("SELECT month FROM market_report_month ORDER BY month"));
        assertEquals(List.of("updated", "qmobili"),
                MikiReports.catalog(db, "247").stream().map(MikiReports.WorkbookOption::fileId).toList());
        assertThrows(MikiReports.NotFound.class, () -> MikiReports.report(db, "older", null, null, null, 1));

        assertFalse(MarketReportsTable.store(db, latestLegacy));
        var newLegacyRevision = namedWorkbook("older", "v3", archiveName, "247", false, 4,
                countrySheet(17, "RO", point(null, 2, 90), point("PNK", 2, 11)));
        assertFalse(MarketReportsTable.store(db, newLegacyRevision));
        assertFalse(MarketReportsTable.isCurrent(db, "older", "v3"));
        assertFalse(MarketReportsTable.store(db, update));
    }

    @Test
    void cleanupPreviewsTheCode38AliasAndDataLossThenPrunesOnlyOnce() throws Exception {
        var older = namedWorkbook("trimmer", "v1", "38. Perii, trimmer si clesti animale - RO-HU-BG", "38", false, 1,
                countrySheet(17, "RO", point(null, 1, 60), point("PNK", 1, 5),
                        point(null, 2, 0), point("PNK", 3, 9)));
        var current = namedWorkbook("trimere", "v1", "38. Perii, trimere si clesti animale - RO-HU-BG - N", "38", false, 2,
                countrySheet(18, "RO", point(null, 1, 80), point("PNK", 1, 8)));
        assertTrue(MarketReportsTable.store(db, older));
        assertTrue(MarketReportsTable.store(db, current));
        // Simulate records imported before supersession was enforced during storage.
        try (var s = db.createStatement()) {
            s.executeUpdate("UPDATE market_report_revision SET is_update=true, folder_path='Update' WHERE file_id='trimere'");
        }
        var beforePreview = MarketReportsTable.counts(db);
        var preview = MarketReportsTable.previewSuperseded(db);
        assertEquals(List.of(new MarketReportsTable.SupersededReport(
                "trimmer", older.fileName(), older.folderPath(), "trimere", current.fileName(), "Update",
                List.of(new MarketReportsTable.LostMonth("RO", LocalDate.of(2026, 2, 1), true, false),
                        new MarketReportsTable.LostMonth("RO", LocalDate.of(2026, 3, 1), false, true)))), preview);
        assertEquals(beforePreview, MarketReportsTable.counts(db));
        assertTrue(MarketReportsTable.isCurrent(db, "trimmer", "v1"));
        assertTrue(MarketReportsTable.isSuperseded(db, "trimmer", older.fileName(), "38", false));

        assertEquals(preview, MarketReportsTable.pruneSuperseded(db));
        assertEquals(List.of("trimere"), values("SELECT file_id FROM market_report_revision"));
        assertEquals(List.of("2026-01-01"), values("SELECT month FROM market_report_month"));
        assertTrue(MarketReportsTable.previewSuperseded(db).isEmpty());
        assertTrue(MarketReportsTable.pruneSuperseded(db).isEmpty());
    }

    private static Workbook namedWorkbook(String id, String version, String name, String category, boolean update,
                                          int day, Sheet... sheets) {
        return new Workbook(id, version, name, update ? "Rapoarte/Update" : "Rapoarte/Varianta 2023", category, update,
                Instant.parse("2026-12-%02dT10:00:00Z".formatted(day)), List.of(sheets));
    }

    private static Sheet countrySheet(int sourceSheetId, String country, Period... periods) {
        return new Sheet(sourceSheetId, "Statistici " + country,
                new Tab(country, List.of(P, Q), List.of(periods), List.of()));
    }

    private static Period point(String pnk, int month, int units) {
        return new Period(pnk, "MONTH", LocalDate.of(2026, month, 1), units, "F8");
    }

    private static Workbook book(String file, String version, boolean update, int day, List<Period> periods) {
        var sheet = new Sheet(17, "January RO", new Tab("RO", List.of(P, Q), periods, List.of("Invalid units at B7")));
        return new Workbook(file, version, file, "folder", "Generators", update,
                Instant.parse("2026-12-%02dT10:00:00Z".formatted(day)), List.of(sheet));
    }

    private List<String> values(String query) throws SQLException {
        var result = new ArrayList<String>();
        try (var s = db.createStatement(); var r = s.executeQuery(query)) {
            while (r.next()) result.add(java.util.Objects.toString(r.getString(1), "?"));
        }
        return result;
    }
}
