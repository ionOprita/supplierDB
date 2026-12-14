package ro.sellfluence.db;

import org.junit.jupiter.api.Test;
import ro.sellfluence.apphelper.MarketStatisticsParser;
import ro.sellfluence.db.StockCategoryReport.MarketLink;
import ro.sellfluence.db.versions.EmagMirrorDBVersion69;

import java.math.BigDecimal;
import java.sql.DriverManager;
import java.time.Instant;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class StockCategoryMarketIntegrationTest {
    @Test
    void seedNeedsTheSameStockWorkbookTabAndTitle() {
        String workbook = "1fNOYIx057225mG-jo71a7U1CD95b7cqDVPScvsHT0ng";
        int tab = 1275205919;
        assertEquals(new MarketLink("11naqFh6cVrBfzIgf_HacI_6XTmbq3fThX7A-F9bNCMg", "RO"),
                StockCategoryMarketLinks.verified(workbook, tab, "Electric generators"));
        assertNull(StockCategoryMarketLinks.verified(workbook, 204, "Electric generators"));
        assertNull(StockCategoryMarketLinks.verified(workbook, tab, "Repurposed category"));
        assertNull(StockCategoryMarketLinks.verified("another-workbook", tab, "Electric generators"));
    }

    @Test
    void ranksWithinOneCurrentCountryRevisionAndUsesStaleMetricsOnlyAsContext() throws Exception {
        var url = System.getenv("ADS_TEST_DB_URL");
        assumeTrue(url != null && !url.isBlank(), "Requires a disposable PostgreSQL database");
        var credentials = new Properties();
        for (String key : List.of("user", "password")) {
            var value = System.getenv("ADS_TEST_DB_" + key.toUpperCase(Locale.ROOT));
            if (value != null) credentials.setProperty(key, value);
        }
        try (var db = DriverManager.getConnection(url, credentials); var sql = db.createStatement()) {
            db.setAutoCommit(false);
            String schema = "stock_market_" + UUID.randomUUID().toString().replace("-", "");
            sql.execute("CREATE SCHEMA " + schema);
            sql.execute("SET LOCAL search_path TO " + schema);
            EmagMirrorDBVersion69.version69(db);

            var current = YearMonth.of(2026, 12);
            MarketReportsTable.store(db, book("mapped", "v1", "2026-10-01T00:00:00Z", List.of(sheet(10, "RO", List.of(
                    period(null, current.minusMonths(1), 900), period("A", current.minusMonths(1), 800))))));
            var recent = new ArrayList<MarketStatisticsParser.Period>();
            for (int monthsAgo = 1; monthsAgo <= 3; monthsAgo++) {
                var month = current.minusMonths(monthsAgo);
                recent.addAll(List.of(period(null, month, 100), period("A", month, 20), period("B", month, 20),
                        period(null, month.minusYears(1), 200), period("A", month.minusYears(1), 80)));
                if (monthsAgo != 3) recent.add(period("C", month, 10));
            }
            // A present today or a future value cannot affect the market signal.
            recent.addAll(List.of(period(null, current, 900), period("A", current, 10), period("C", current, 800),
                    period(null, current.minusYears(1), 300), period("A", current.minusYears(1), 60)));
            MarketReportsTable.store(db, book("mapped", "v2", "2026-11-02T00:00:00Z", List.of(sheet(10, "RO", recent),
                    sheet(20, "HU", List.of(period(null, current.minusMonths(1), 50), period("C", current.minusMonths(1), 30))))));

            var ro = new MarketLink("mapped", "RO");
            var hu = new MarketLink("mapped", "HU");
            var results = StockCategoryMarket.load(db, List.of(ro, hu), List.of("A", "C"), current);
            var romania = results.get(ro);
            assertEquals(current.minusMonths(1), romania.marketAsOf());
            number("300", romania.recentMarketUnits());
            number("600", romania.priorMarketUnits());
            assertEquals(1, romania.products().get("A").rank());
            number("0.2", romania.products().get("A").share());
            number("0.5", romania.products().get("A").shareFactor());
            // B was not requested, but its tie with A is still counted in C's competition rank.
            assertEquals(3, romania.products().get("C").rank());
            assertNull(romania.products().get("C").shareFactor());
            var hungary = results.get(hu);
            assertEquals(current.minusMonths(1), hungary.marketAsOf());
            assertNull(hungary.recentMarketUnits());
            assertNull(hungary.priorMarketUnits());
            assertEquals(1, hungary.products().get("C").rank());
            number("0.6", hungary.products().get("C").share());

            var stale = StockCategoryMarket.load(db, List.of(ro), List.of("A"), current.plusMonths(2)).get(ro);
            assertEquals(current, stale.marketAsOf());
            number("1100", stale.recentMarketUnits());
            number("700", stale.priorMarketUnits());
            assertNull(stale.products().get("A").shareFactor());
            db.rollback();
        }
    }

    private static void number(String expected, BigDecimal actual) {
        assertEquals(0, new BigDecimal(expected).compareTo(actual));
    }

    private static MarketReportsTable.Workbook book(String fileId, String version, String modified,
                                                     List<MarketReportsTable.Sheet> sheets) {
        return new MarketReportsTable.Workbook(fileId, version, "104. Exemplu", "Rapoarte/Update", "104", true,
                Instant.parse(modified), sheets);
    }

    private static MarketReportsTable.Sheet sheet(int id, String country, List<MarketStatisticsParser.Period> periods) {
        var products = List.of("A", "B", "C").stream().map(pnk -> new MarketStatisticsParser.Product(pnk, pnk, "", 6)).toList();
        String title = "Statistici " + country;
        return new MarketReportsTable.Sheet(id, title, new MarketStatisticsParser.Tab(country, products, periods, List.of()));
    }

    private static MarketStatisticsParser.Period period(String pnk, YearMonth month, long units) {
        return new MarketStatisticsParser.Period(pnk, "MONTH", month.atDay(1), units, "G6");
    }
}
