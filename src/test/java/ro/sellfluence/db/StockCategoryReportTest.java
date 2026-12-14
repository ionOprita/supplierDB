package ro.sellfluence.db;

import org.junit.jupiter.api.Test;
import ro.sellfluence.db.StockCategoryReport.Category;
import ro.sellfluence.db.StockCategoryReport.ClosingAdjustment;
import ro.sellfluence.db.StockCategoryReport.ForecastFormula;
import ro.sellfluence.db.StockCategoryReport.ForecastMarket;
import ro.sellfluence.db.StockCategoryReport.MarketProduct;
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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static ro.sellfluence.db.StockCategoryReport.QuantityOverride.NONE;

class StockCategoryReportTest {
    private static final Category CATEGORY = new Category("S", 9, "Trimmers", 0);
    private static final YearMonth NOV = YearMonth.of(2026, 11);
    private static final YearMonth DEC = NOV.plusMonths(1);
    private static final YearMonth JAN = DEC.plusMonths(1);

    @Test
    void categoryStockTotalsSumExactBalancesAndRequireEveryProduct() {
        var source = StockCategoryReport.parseSource("""
                {"firstMonth":"2026-11","lastMonth":"2026-12","startAfterDays":0,"delayDays":0,"marketUnits":{},
                 "products":[{"name":"Trimmer","pnk":"A","months":{"2026-11":{"openingStock":4.1}}},
                             {"name":"Shaver","pnk":"B","months":{"2026-11":{"openingStock":0.3}}},
                             {"name":"Unlinked product","months":{"2026-12":{"openingStock":0.1}}}]}
                """);
        var report = StockCategoryReport.calculate(CATEGORY, source, DEC.atDay(10), NOV, DEC, NOV.atDay(1),
                Map.of(), Map.of(), Map.of());
        assertEquals("4.5", report.months().getFirst().stockTotalExact());
        assertNull(report.months().getFirst().sheetMarketShare());
        assertNotNull(report.products().getFirst().months().getLast().stockEom());
        assertNull(report.products().getLast().months().getLast().stockEom());
        assertNull(report.months().getLast().stockTotalExact());

        var empty = new Source(null, NOV.toString(), DEC.toString(), 0, BigDecimal.ZERO, Map.of(), List.of());
        var emptyReport = StockCategoryReport.calculate(CATEGORY, empty, DEC.atDay(10), NOV, DEC, NOV.atDay(1),
                Map.of(), Map.of(), Map.of());
        assertNull(emptyReport.months().getFirst().stockTotalExact());
    }

    @Test
    void returnsTheImportedMarketShareForItsOwnMonthWithoutRecalculatingIt() {
        var source = StockCategoryReport.parseSource("""
                {"firstMonth":"2026-11","lastMonth":"2027-01","startAfterDays":0,"delayDays":0,"marketUnits":{},
                 "sheetMarketShare":{"2026-12":0,"2027-01":0.16789},"products":[]}
                """);
        var report = StockCategoryReport.calculate(CATEGORY, source, NOV.atDay(10), NOV, JAN, null,
                Map.of(), Map.of(), Map.of());
        assertNull(report.months().getFirst().sheetMarketShare());
        assertEquals(BigDecimal.ZERO, report.months().get(1).sheetMarketShare());
        assertEquals(new BigDecimal("0.16789"), report.months().getLast().sheetMarketShare());
    }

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
        assertNull(historic.forecastFormula());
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
        var points = StockCategoryReport.calculate(CATEGORY, source(Map.of()), DEC.atDay(3), DEC, JAN, NOV.atDay(1),
                Map.of("PNK", Map.of(NOV.atDay(1), 10L, DEC.atDay(1), 25L)), Map.of(), Map.of())
                .products().getFirst().months();
        var current = points.getFirst();
        assertEquals(new ForecastFormula(n(10), n(120), n(100), n(25)), current.forecastFormula());
        number(25, current.projectedSales());
        var future = points.getLast();
        assertEquals(new ForecastFormula(n(25), n(60), n(120), null), future.forecastFormula());
        assertEquals(0, new BigDecimal("12.5").compareTo(future.projectedSales()));
    }

    @Test
    void manualForecastDrivesDemandAndStockUntilTheMonthEnds() {
        var source = source(Map.of(NOV.toString(), new Movement(null, null, null, n(200), null)));
        var sales = Map.of(NOV.atDay(1), 10L, DEC.atDay(1), 8L);
        var overrides = Map.of(DEC, new Observation(null, null, 1, null, null, null, null,
                NONE, NONE, null, 0, null, 20L));
        var future = points(source, NOV.atDay(7), NOV.atDay(1), sales, overrides);
        var december = future.get(1);
        number(72, december.baseMonthlySales());
        assertEquals("manual_forecast", december.salesBasis());
        assertEquals(20L, december.forecastOverride());
        assertNull(december.actualSales());
        number(20, december.projectedSales());
        number(120, december.stockEom());
        number(10, future.getLast().projectedSales());
        number(110, future.getLast().stockEom());

        var inDecember = points(source, DEC.atDay(3), NOV.atDay(1), sales, overrides);
        var current = inDecember.get(1);
        assertEquals(20L, current.forecastOverride());
        assertEquals(8L, current.actualSales());
        number(12, current.baseMonthlySales());
        number(20, current.projectedSales());
        number(170, current.stockEom());
        number(10, inDecember.getLast().projectedSales());
        var past = points(source, JAN.atDay(3), NOV.atDay(1), sales, overrides).get(1);
        assertNull(past.forecastOverride());
        assertNull(past.projectedSales());
        number(8, past.usedMonthlySales());
    }

    @Test
    void clearingCurrentForecastRestoresExistingSalesCorrections() {
        var source = source(Map.of(DEC.toString(), new Movement(null, null, null, n(100), null)));
        var sales = Map.of(DEC.atDay(1), 15L);
        var manual = new Observation(null, null, 2, null, null, null, null, NONE, NONE, 47L, 3, null, 30L);
        var corrected = new Observation(null, null, 3, null, null, null, null, NONE, NONE, 47L, 3);
        var current = points(source, DEC.atDay(10), NOV.atDay(1), sales, Map.of(DEC, manual)).get(1);
        assertEquals(15L, current.actualSales());
        number(47, current.baseMonthlySales());
        number(30, current.projectedSales());
        number(70, current.stockEom());
        var afterReset = points(source, DEC.atDay(10), NOV.atDay(1), sales, Map.of(DEC, corrected)).get(1);
        assertEquals(15L, afterReset.actualSales());
        assertNull(afterReset.forecastOverride());
        number(50, afterReset.projectedSales());
        number(50, afterReset.stockEom());
    }

    @Test
    void zeroForecastSuppliesMissingDemandWithoutChangingFinalizedSales() {
        var zero = new Observation(null, null, 1, null, null, null, null, NONE, NONE, null, 0, null, 0L);
        var source = source(Map.of());
        var observations = Map.of(NOV, closing(100L, null), DEC, zero);
        var future = points(source, NOV.atDay(3), null, Map.of(), observations);
        assertNull(future.get(1).baseMonthlySales());
        assertNull(future.get(1).actualSales());
        number(0, future.get(1).projectedSales());
        number(100, future.get(1).stockEom());
        number(100, future.getLast().stockEom());
        var cleared = points(source, NOV.atDay(3), null, Map.of(), Map.of(NOV, closing(100L, null)));
        assertNull(cleared.get(1).projectedSales());
        assertNull(cleared.get(1).stockEom());
    }

    @Test
    void proratedForecastExplainsTheEffectiveDayCountAndSalesBeforeAdjustments() {
        var corrections = Map.of(DEC, new Observation(null, null, 1, "employee", null, null, null,
                NONE, NONE, null, 3));
        var december = points(source(Map.of()), DEC.atDay(7), NOV.atDay(1),
                Map.of(DEC.atDay(1), 15L), corrections).get(1);
        assertEquals("prorated", december.salesBasis());
        assertEquals(new ForecastFormula(n(15), n(31), n(5), null), december.forecastFormula());
        number(93, december.baseMonthlySales());
        number(96, december.usedMonthlySales());
    }

    @Test
    void fixedMonthlySalesTakePrecedenceOverChangingOrdersAndDriveTheStockProjection() {
        var source = source(Map.of(DEC.toString(), new Movement(null, null, n(-5), n(100), null)));
        var corrections = Map.of(DEC, new Observation(null, null, 3, "employee", null, null, null,
                NONE, NONE, 47L, 5L));

        var current = points(source, DEC.atDay(12), NOV.atDay(1), Map.of(DEC.atDay(1), 20L), corrections);
        var december = current.get(1);
        assertEquals("fixed", december.salesBasis());
        assertNull(december.forecastFormula());
        assertEquals(20L, december.actualSales());
        number(20, december.effectiveSales());
        number(47, december.baseMonthlySales());
        number(52, december.usedMonthlySales());
        number(52, december.projectedSales());
        number(43, december.stockEom());
        number(26, current.get(2).usedMonthlySales());
        number(17, current.get(2).stockEom());

        var closed = points(source, JAN.atDay(10), NOV.atDay(1), Map.of(DEC.atDay(1), 80L), corrections).get(1);
        assertEquals(80L, closed.actualSales());
        number(52, closed.usedMonthlySales());
        number(43, closed.stockEom());
    }

    @Test
    void salesAdjustmentChangesTheMonthlyEstimateOnceWhileFinalizedSalesStayUnchanged() {
        var source = source(Map.of(DEC.toString(), new Movement(null, null, null, n(100), null)));
        var sales = Map.of(NOV.atDay(1), 50L, DEC.atDay(1), 20L);
        var corrections = Map.of(DEC, new Observation(null, null, 1, "employee", null, null, null,
                NONE, NONE, null, 3L));

        var current = points(source, DEC.atDay(3), NOV.atDay(1), sales, corrections);
        var december = current.get(1);
        assertEquals(20L, december.actualSales());
        number(20, december.effectiveSales());
        number(60, december.baseMonthlySales());
        number(63, december.usedMonthlySales());
        number(37, december.stockEom());
        assertEquals(0, new BigDecimal("31.5").compareTo(current.get(2).usedMonthlySales()));

        var closed = points(source, JAN.atDay(2), NOV.atDay(1), sales, corrections).get(1);
        number(20, closed.baseMonthlySales());
        number(23, closed.usedMonthlySales());
        number(77, closed.stockEom());
    }

    @Test
    void salesAdjustmentPreservesUnknownDemandAndFloorsNegativeTotalsAtZero() {
        var source = source(Map.of(DEC.toString(), new Movement(null, null, null, n(100), null)));
        var corrections = Map.of(DEC, new Observation(null, null, 1, "employee", null, null, null,
                NONE, NONE, null, -8L));
        var unknown = points(source, DEC.atDay(3), null, Map.of(), corrections).get(1);
        assertNull(unknown.baseMonthlySales());
        assertNull(unknown.forecastFormula());
        assertNull(unknown.usedMonthlySales());
        assertNull(unknown.stockEom());

        var zero = points(source, DEC.atDay(3), NOV.atDay(1), Map.of(DEC.atDay(1), 4L), corrections).get(1);
        number(4, zero.baseMonthlySales());
        number(0, zero.usedMonthlySales());
        number(100, zero.stockEom());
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

    @Test
    void replacingTheClosingBalanceTracksNewShipmentsAndPropagatesOnce() {
        var source = source(Map.of(DEC.toString(), new Movement(n(32), null, null, n(800), null)));
        var sales = Map.of(DEC.atDay(1), 20L);
        var today = JAN.atDay(1);
        var automatic = points(source, today, NOV.atDay(1), sales, Map.of()).get(1);
        number(812, automatic.stockEom());
        var correction = closing(null, automatic.closingAdjustmentFor(800));
        var edited = points(source, today, NOV.atDay(1), sales, Map.of(DEC, correction));
        number(800, edited.get(1).stockEom());
        number(800, edited.get(2).openingForCalculation());

        var shipment = Map.of("PNK", Map.of(DEC, List.of(new Shipment(UUID.randomUUID(), "Import", n(10)))));
        var withShipment = StockCategoryReport.calculate(CATEGORY, source, today, DEC, JAN, NOV.atDay(1),
                Map.of("PNK", sales), Map.of("PNK", Map.of(DEC, correction)), shipment).products().getFirst().months();
        var december = withShipment.getFirst();
        number(810, december.stockEom());
        number(822, december.calculatedClosingStock());
        assertEquals("adjusted", december.stockBasis());
        number(810, withShipment.getLast().openingForCalculation());
        number(800, withShipment.getLast().stockEom()); // January demand is 10.

        var replacement = closing(null, december.closingAdjustmentFor(805));
        var reedited = StockCategoryReport.calculate(CATEGORY, source, today, JAN, JAN, NOV.atDay(1),
                Map.of("PNK", sales), Map.of("PNK", Map.of(DEC, replacement)), shipment).products().getFirst().months().getFirst();
        number(805, reedited.openingForCalculation());
        number(795, reedited.stockEom());
    }

    @Test
    void historicalEditSupersedesOnlyItsOwnInventoryAndImmediateOpening() {
        var source = source(Map.of(NOV.toString(), new Movement(null, null, null, n(60), null),
                DEC.toString(), new Movement(null, null, null, n(69), null),
                JAN.toString(), new Movement(null, null, null, n(72), null)));
        var sales = Map.of(NOV.atDay(1), 10L);
        var today = JAN.atDay(2);
        var historic = closing(47L, null);
        var original = points(source, today, NOV.atDay(1), sales, Map.of(NOV, historic)).getFirst();
        number(50, original.calculatedClosingStock());
        number(47, original.stockEom());
        var correction = closing(47L, original.closingAdjustmentFor(45));
        var edited = points(source, today, NOV.atDay(1), sales, Map.of(NOV, correction));
        number(45, edited.getFirst().stockEom());
        number(45, edited.get(1).openingForCalculation());

        var shipment = Map.of("PNK", Map.of(NOV, List.of(new Shipment(UUID.randomUUID(), "Import", n(10)))));
        var added = StockCategoryReport.calculate(CATEGORY, source, today, NOV, JAN, NOV.atDay(1),
                Map.of("PNK", sales), Map.of("PNK", Map.of(NOV, correction)), shipment).products().getFirst().months();
        number(55, added.getFirst().stockEom());
        number(55, added.get(1).openingForCalculation());
        assertNull(added.get(1).openingStock()); // The carried balance supplants the physical count at this boundary.
        number(72, added.get(1).stockEom());
        number(72, added.getLast().openingForCalculation());
        var cleared = StockCategoryReport.calculate(CATEGORY, source, today, NOV, JAN, NOV.atDay(1),
                Map.of("PNK", sales), Map.of("PNK", Map.of(NOV, historic)), shipment).products().getFirst().months();
        number(47, cleared.getFirst().stockEom());
        number(47, cleared.get(1).openingForCalculation());
    }

    @Test
    void futureClosingSetToZeroKeepsFullPrecisionWhenTheMonthBegins() {
        var source = source(Map.of(NOV.toString(), new Movement(null, null, null, n(6), null),
                JAN.toString(), new Movement(null, null, null, n(10), null)));
        var future = points(source, DEC.atDay(3), NOV.atDay(1), Map.of(), Map.of()).getLast();
        number(6, future.stockEom());
        assertEquals("6", future.stockEomExact());
        var correction = Map.of(JAN, closing(null, future.closingAdjustmentFor(0)));
        var edited = points(source, DEC.atDay(3), NOV.atDay(1), Map.of(), correction).getLast();
        number(0, edited.stockEom());
        var current = points(source, JAN.atDay(9), NOV.atDay(1), Map.of(JAN.atDay(1), 2L), correction).getLast();
        number(10, current.openingForCalculation());
        assertEquals("-4.857143", current.stockEomExact()); // Opening increased by 4, monthly demand by 8.857143.
    }

    @Test
    void missingComponentsOfAKnownPhysicalCountAreNotTreatedAsZeroMovements() {
        var source = source(Map.of());
        var unknown = points(source, DEC.atDay(3), null, Map.of(), Map.of()).getFirst();
        assertNull(unknown.stockEomExact());
        var known = points(source, DEC.atDay(3), null, Map.of(), Map.of(NOV, closing(0L, null))).getFirst();
        number(0, known.stockEom());
        assertNull(known.openingForCalculation());
        assertNull(known.usedMonthlySales());
        var correction = closing(0L, known.closingAdjustmentFor(4));
        var updated = source(Map.of(NOV.toString(), new Movement(n(10), null, null, n(100), null)));
        var points = points(updated, DEC.atDay(3), NOV.atDay(1), Map.of(NOV.atDay(1), 20L), Map.of(NOV, correction));
        number(14, points.getFirst().stockEom());
        number(14, points.get(1).openingForCalculation());
    }

    @Test
    void laterFinalizedSalesMoveAnEditedInventoryEvenWithPartialMonthHistory() {
        var source = source(Map.of());
        var coverage = NOV.atDay(10);
        var today = DEC.atDay(3);
        var known = points(source, today, coverage, Map.of(NOV.atDay(1), 4L),
                Map.of(NOV, closing(47L, null))).getFirst();
        assertNull(known.usedMonthlySales());
        number(47, known.stockEom());
        var edited = closing(47L, known.closingAdjustmentFor(45));
        var later = points(source, today, coverage, Map.of(NOV.atDay(1), 7L), Map.of(NOV, edited));
        number(42, later.getFirst().stockEom());
        number(42, later.get(1).openingForCalculation());
    }

    private static Observation closing(Long physicalCount, ClosingAdjustment adjustment) {
        return new Observation(null, physicalCount, 1, null, null, null, null, NONE, NONE, null, 0, adjustment, null);
    }

    @Test
    void calibratesSeasonalDemandAndCarriesBothStockScenariosAcrossMonths() {
        var source = source(Map.of(DEC.toString(), new Movement(n(40), n(-5), n(-3), n(500), null)));
        var orders = new HashMap<LocalDate, Long>();
        long[] observedErrors = {0, 1, 2, 3, 4, 5, 6, 7, 20, 90, 10, 0};
        for (int i = 1; i <= 24; i++) {
            long sales = 100L + (i <= observedErrors.length ? observedErrors[i - 1] : 0L);
            orders.put(DEC.minusMonths(i).atDay(1), sales);
        }
        orders.put(DEC.atDay(1), 10L);
        var market = new ForecastMarket(n(1200), n(1000),
                Map.of("PNK", new MarketProduct(4, new BigDecimal("0.22"), new BigDecimal("1.10"))), NOV);
        var points = forecastPoints(source, DEC.atDay(3), DEC.minusMonths(24).atDay(1), orders, Map.of(), market, Set.of());

        var current = points.getFirst();
        assertEquals("seasonal", current.salesBasis());
        assertEquals("green", current.forecast().confidence());
        assertEquals(4, current.forecast().rank());
        assertEquals("2026-11", current.forecast().marketAsOf());
        number(100, current.forecast().lastYearSales());
        number(132, current.usedMonthlySales());
        number(122, current.forecast().lower());
        number(142, current.forecast().upper());
        number("171.6", current.forecast().highDemand());
        number(400, current.stockEom());
        number("360.4", current.prudentStockEom());
        number(410, current.optimisticStockEom());

        var january = points.getLast();
        number("145.2", january.usedMonthlySales());
        number("171.64", january.prudentStockEom());
        number("274.8", january.optimisticStockEom());

        var stale = new ForecastMarket(n(1200), n(1000), market.products(), NOV.minusMonths(1));
        var staleForecast = forecastPoints(source, DEC.atDay(3), DEC.minusMonths(24).atDay(1), orders,
                Map.of(), stale, Set.of()).getFirst();
        assertEquals("yellow", staleForecast.forecast().confidence());
        number(100, staleForecast.usedMonthlySales());
    }

    @Test
    void combinesKnownSalesWithSeasonalPaceWithoutApplyingStaleMarketFactors() {
        var lastYear = DEC.minusYears(1).atDay(1);
        var market = new ForecastMarket(n(2000), n(1000),
                Map.of("PNK", new MarketProduct(2, new BigDecimal("0.24"), n(2))), NOV.minusMonths(4));
        var current = forecastPoints(source(Map.of()), DEC.atDay(12), lastYear,
                Map.of(lastYear, 100L, DEC.atDay(1), 20L), Map.of(), market, Set.of()).getFirst();

        assertEquals("seasonal_to_date", current.salesBasis());
        number("87.741935", current.usedMonthlySales());
        number(2000, current.forecast().recentMarketUnits());
        assertEquals(2, current.forecast().rank());
        assertEquals("red", current.forecast().confidence());
        assertEquals("2026-07", current.forecast().marketAsOf());
    }

    @Test
    void recentOwnFallbackIgnoresIncompleteMonthsAndSurrendersToCurrentProration() {
        var september = DEC.minusMonths(3);
        var october = DEC.minusMonths(2);
        var sales = Map.of(september.atDay(1), 30L, october.atDay(1), 999L, DEC.atDay(1), 12L, JAN.atDay(1), 1000L);
        var market = new ForecastMarket(n(2000), n(1000), Map.of(), NOV);
        var early = forecastPoints(source(Map.of()), DEC.atDay(3), september.atDay(1), sales,
                Map.of(), market, Set.of(october));
        var late = forecastPoints(source(Map.of()), DEC.atDay(12), september.atDay(1), sales,
                Map.of(), market, Set.of(october));

        assertEquals("recent_own", early.getFirst().salesBasis());
        assertNull(early.getFirst().forecast().lastYearSales());
        number(15, early.getFirst().usedMonthlySales());
        number(12, early.getFirst().forecast().lower());
        assertEquals("prorated", late.getFirst().salesBasis());
        number("37.2", late.getFirst().usedMonthlySales());
        number(15, late.getLast().usedMonthlySales());
        assertNull(late.getLast().actualSales());
    }

    @Test
    void manualDemandCollapsesTheIntervalAndObservedStockReanchorsBothScenarios() {
        var source = source(Map.of(DEC.toString(), new Movement(null, null, null, n(500), null)));
        var lastYear = DEC.minusYears(1).atDay(1);
        var january = new Observation(null, 300L, 3, null, null, null, null, NONE, NONE, 60L, 0, null, 40L);
        var points = forecastPoints(source, DEC.atDay(3), lastYear,
                Map.of(lastYear, 100L, JAN.minusYears(1).atDay(1), 110L), Map.of(JAN, january),
                ForecastMarket.EMPTY, Set.of());
        assertTrue(points.getFirst().prudentStockEom().compareTo(points.getFirst().optimisticStockEom()) < 0);

        var fixed = points.getLast();
        assertEquals("manual", fixed.forecast().confidence());
        assertEquals("manual_forecast", fixed.forecast().basis());
        number(40, fixed.usedMonthlySales());
        number(40, fixed.forecast().lower());
        number(40, fixed.forecast().highDemand());
        number(300, fixed.prudentStockEom());
        number(300, fixed.optimisticStockEom());
    }

    private static List<Point> forecastPoints(Source source, LocalDate today, LocalDate coverage,
                                              Map<LocalDate, Long> sales, Map<YearMonth, Observation> observations,
                                              ForecastMarket market, Set<YearMonth> incomplete) {
        return StockCategoryReport.calculate(CATEGORY, source, today, DEC, JAN, coverage, Map.of("PNK", sales),
                Map.of("PNK", observations), Map.of(), market, Map.of("PNK", incomplete)).products().getFirst().months();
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
    private static void number(String expected, BigDecimal actual) {
        assertEquals(0, new BigDecimal(expected).compareTo(actual));
    }
}
