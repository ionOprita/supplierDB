package ro.sellfluence.db;

import org.junit.jupiter.api.Test;
import ro.sellfluence.db.StockCategoryReport.Category;
import ro.sellfluence.db.StockCategoryReport.Movement;
import ro.sellfluence.db.StockCategoryReport.Observation;
import ro.sellfluence.db.StockCategoryReport.Point;
import ro.sellfluence.db.StockCategoryReport.QuantityOverride;
import ro.sellfluence.db.StockCategoryReport.Shipment;
import ro.sellfluence.db.StockCategoryReport.Source;
import ro.sellfluence.db.StockCategoryReport.SourceProduct;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static ro.sellfluence.db.StockCategoryReport.QuantityOverride.NONE;

class StockCategoryReportTest {
    private static final Category CATEGORY = new Category("S", 9, "Trimmers", 0);
    private static final YearMonth NOV = YearMonth.of(2026, 11);
    private static final YearMonth DEC = NOV.plusMonths(1);
    private static final YearMonth JAN = DEC.plusMonths(1);

    @Test
    void automaticDemandUsesFinalizedHistoryMarketRatiosAndSignedMovements() {
        var source = source(Map.of(
                NOV.toString(), new Movement(n(40), n(-5), n(-3), n(500), n(900)),
                DEC.toString(), new Movement(null, null, null, null, n(999)),
                JAN.toString(), new Movement(null, null, null, n(999), n(123))));
        var points = points(source, DEC.atDay(3), NOV.atDay(1),
                Map.of(NOV.atDay(1), 100L, DEC.atDay(1), 10L), Map.of());
        var historic = points.get(0);
        assertEquals(100L, historic.actualSales());
        assertEquals("finalized", historic.salesBasis());
        number(432, historic.stockEom());
        var current = points.get(1);
        number(999, current.manualSales());
        number(120, current.projectedSales());
        number(312, current.stockEom());
        assertEquals("market_trend", current.salesBasis());
        var future = points.get(2);
        assertNull(future.actualSales());
        assertNull(future.openingStock());
        number(60, future.projectedSales());
        number(252, future.stockEom());
    }

    @Test
    void measuredStockOverridesSheetAnchorAndMeasuredSalesContinueWithNewFinalizations() {
        var source = source(Map.of(
                NOV.toString(), new Movement(null, null, null, n(500), null),
                DEC.toString(), new Movement(null, null, null, n(420), null)));
        var sales = Map.of(NOV.atDay(1), 100L, DEC.atDay(1), 35L);
        var points = points(source, DEC.atDay(12), NOV.atDay(1), sales, Map.of(
                NOV, new Observation(null, 350L, 1, "employee", null, null, null, NONE,
                        new QuantityOverride(-7L, "employee", null)),
                DEC, new Observation(30L, null, 2, "employee", null, DEC.atDay(7), 20L, NONE, NONE)));
        var november = points.get(0);
        number(393, november.calculatedClosingStock());
        number(350, november.stockEom());
        assertEquals("employee", november.stockBasis());
        var december = points.get(1);
        number(350, december.openingStock());
        number(45, december.effectiveSales());
        assertEquals(35L, december.actualSales());
        assertEquals(30L, december.observedSales());
        assertEquals("2026-12-07", december.observationSalesDate());
        assertEquals("prorated", december.salesBasis());
        assertEquals(0, new BigDecimal("139.5").compareTo(december.projectedSales()));
        assertEquals(0, new BigDecimal("210.5").compareTo(december.stockEom()));

        var automatic = points(source, DEC.atDay(12), NOV.atDay(1), sales, Map.of());
        assertEquals("sheet", automatic.get(0).stockBasis());
        number(420, automatic.get(0).stockEom());
        number(35, automatic.get(1).effectiveSales());
    }

    @Test
    void partialHistoryCannotSeedForecastAndAbsentOpeningStockStaysUnknown() {
        var source = source(Map.of());
        var points = points(source, DEC.atDay(3), NOV.atDay(20), Map.of(NOV.atDay(1), 7L), Map.of());
        assertEquals(7L, points.get(0).actualSales());
        assertEquals("unavailable", points.get(0).salesBasis());
        assertNull(points.get(1).projectedSales());
        assertNull(points.get(1).stockEom());
        var observed = points(source, DEC.atDay(3), NOV.atDay(20), Map.of(NOV.atDay(1), 7L),
                Map.of(NOV, new Observation(10L, null, 1, "employee", null, NOV.atEndOfMonth(), null, NONE, NONE)));
        assertEquals("observed", observed.get(0).salesBasis());
        number(12, observed.get(1).projectedSales());
        assertNull(observed.get(1).stockEom());
    }

    @Test
    void shipmentsAddToTheExistingBaseAndCarryThroughMonthsOutsideTheVisibleRange() {
        var source = source(Map.of(
                NOV.toString(), new Movement(null, null, null, n(100), null),
                DEC.toString(), new Movement(n(20), null, null, null, null),
                JAN.toString(), new Movement(n(7), null, null, null, null)));
        var updatedBase = new Observation(null, null, 1, null, null, null, null,
                new QuantityOverride(12L, "employee", null), NONE);
        var first = new Shipment(UUID.randomUUID(), "Transport A", n(350));
        var second = new Shipment(UUID.randomUUID(), "Transport B", n(50));
        var following = new Shipment(UUID.randomUUID(), "Transport C", n(5));
        var shipments = Map.of("PNK", Map.of(DEC, List.of(first, second), JAN, List.of(following)));
        var observations = Map.of("PNK", Map.of(DEC, updatedBase));

        var report = StockCategoryReport.calculate(CATEGORY, source, DEC.atDay(3), DEC, JAN, NOV.atDay(1),
                Map.of(), observations, shipments);
        var december = report.products().getFirst().months().getFirst();
        number(20, december.sheetImports());
        number(12, december.baseImports());
        assertEquals(List.of(first, second), december.shipments());
        number(412, december.imports());
        number(512, december.stockEom());

        var januaryOnly = StockCategoryReport.calculate(CATEGORY, source, DEC.atDay(3), JAN, JAN, NOV.atDay(1),
                Map.of(), observations, shipments).products().getFirst().months().getFirst();
        number(7, januaryOnly.baseImports());
        assertEquals(List.of(following), januaryOnly.shipments());
        number(12, januaryOnly.imports());
        number(524, januaryOnly.stockEom());
    }

    @Test
    void firstDaysForecastIsAtLeastTheQuantityAlreadyFinalized() {
        var points = points(source(Map.of()), DEC.atDay(3), NOV.atDay(1),
                Map.of(NOV.atDay(1), 0L, DEC.atDay(1), 25L), Map.of());
        number(25, points.get(1).projectedSales());
        assertEquals(0, new BigDecimal("12.5").compareTo(points.get(2).projectedSales()));
    }

    @Test
    void missingMarketRatioKeepsTheVerifiedMonthToDateCountVisibleWithoutAssumingFullMonthDemand() {
        var fixture = source(Map.of(DEC.toString(), new Movement(null, null, null, n(100), null)));
        var source = new Source(fixture.spreadsheetId(), fixture.firstMonth(), fixture.lastMonth(),
                fixture.startAfterDays(), fixture.delayDays(), Map.of(DEC.toString(), n(12)), fixture.products());
        var current = points(source, DEC.atDay(3), NOV.atDay(1), Map.of(DEC.atDay(1), 4L),
                Map.of(DEC, new Observation(8L, null, 1, "employee", null, DEC.atDay(2), 3L, NONE, NONE))).get(1);
        assertEquals(4L, current.actualSales());
        assertEquals(8L, current.observedSales());
        number(9, current.effectiveSales());
        assertEquals("unavailable", current.salesBasis());
        assertNull(current.projectedSales());
        assertNull(current.stockEom());
    }

    private static Source source(Map<String, Movement> movements) {
        var product = new SourceProduct("Trimmer", "Company", "PNK", false, movements);
        return new Source("sheet", NOV.toString(), JAN.toString(), 5, new BigDecimal("0.5"),
                Map.of(NOV.toString(), n(100), DEC.toString(), n(120), JAN.toString(), n(60)), List.of(product));
    }

    private static List<Point> points(Source source, LocalDate today, LocalDate coverage,
                                      Map<LocalDate, Long> sales, Map<YearMonth, Observation> observations) {
        return StockCategoryReport.calculate(CATEGORY, source, today, NOV, JAN, coverage,
                Map.of("PNK", sales), Map.of("PNK", observations), Map.of()).products().getFirst().months();
    }

    private static BigDecimal n(long value) { return BigDecimal.valueOf(value); }
    private static void number(long expected, BigDecimal actual) { assertEquals(0, n(expected).compareTo(actual)); }
}
