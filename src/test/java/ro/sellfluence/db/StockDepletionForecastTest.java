package ro.sellfluence.db;

import org.junit.jupiter.api.Test;
import ro.sellfluence.db.StockCategoryReport.Category;
import ro.sellfluence.db.StockCategoryReport.Movement;
import ro.sellfluence.db.StockCategoryReport.Observation;
import ro.sellfluence.db.StockCategoryReport.Point;
import ro.sellfluence.db.StockCategoryReport.Shipment;
import ro.sellfluence.db.StockCategoryReport.Source;
import ro.sellfluence.db.StockCategoryReport.SourceProduct;
import ro.sellfluence.db.StockDepletionForecast.DeliveryWindow;
import ro.sellfluence.db.StockDepletionForecast.Estimate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static ro.sellfluence.db.StockCategoryReport.QuantityOverride.NONE;

class StockDepletionForecastTest {
    private static final YearMonth MARCH = YearMonth.of(2027, 3);
    private static final LocalDate FIRST = MARCH.atDay(1);
    private static final UUID ID = UUID.fromString("00000000-0000-0000-0000-000000000057");

    @Test
    void flagsATemporaryStockoutEvenWhenTheMonthEndsPositive() {
        var points = points(FIRST, 10, 0L, Map.of(MARCH, forecast(31)), Map.of(MARCH, shipment(50)));
        assertEquals(29, points.getFirst().stockEom().intValueExact());
        assertEquals(exact(10), estimate(FIRST, points, on(20)));
        assertEquals(new Estimate("covered", null, null), estimate(FIRST, points, on(10)));
    }

    @Test
    void usesBothDeliveryLimitsAndShowsPossibleWhenAnEarlyArrivalAvoidsDepletion() {
        var small = points(FIRST, 10, 0L, Map.of(MARCH, forecast(31)), Map.of(MARCH, shipment(5)));
        var window = new DeliveryWindow(MARCH.atDay(8), MARCH.atDay(12));
        assertEquals(new Estimate("range", MARCH.atDay(10), MARCH.atDay(15)), estimate(FIRST, small, window));
        var large = points(FIRST, 10, 0L, Map.of(MARCH, forecast(31)), Map.of(MARCH, shipment(50)));
        assertEquals(new Estimate("possible", MARCH.atDay(10), null), estimate(FIRST, large, null));
    }

    @Test
    void distributesOnlyRemainingSalesAndRecognizesStockAlreadySoldToday() {
        var today = MARCH.atDay(21);
        var points = points(today, 30, 19L, Map.of(MARCH, forecast(41)), Map.of());
        assertEquals(exact(26), estimate(today, points, null));
        var sold = points(today, 19, 19L, Map.of(MARCH, forecast(10)), Map.of());
        assertEquals(exact(21), estimate(today, sold, null));
    }

    @Test
    void partialSalesHistoryCannotDetermineRemainingStockUnlessKnownSalesAlreadyExhaustIt() {
        var today = MARCH.atDay(11);
        var forecast = Map.of(MARCH, forecast(31));
        var partial = points(today, 20, 1L, forecast, Map.of());
        assertEquals(new Estimate("unknown", null, null), StockDepletionForecast.estimate(today, partial, Map.of(), false));
        var exhausted = points(today, 20, 20L, forecast, Map.of());
        assertEquals(exact(11), StockDepletionForecast.estimate(today, exhausted, Map.of(), false));
    }

    @Test
    void distinguishesMissingInputsFromAPositiveBalanceWithNoProjectedSales() {
        var today = MARCH.atDay(11);
        var missing = points(today, 30, null, Map.of(MARCH, forecast(0)), Map.of());
        assertEquals(new Estimate("unknown", null, null), estimate(today, missing, null));
        var covered = points(today, 30, 0L, Map.of(MARCH, forecast(0)), Map.of());
        assertEquals(new Estimate("covered", null, null), estimate(today, covered, null));
        assertEquals(new Estimate("unknown", null, null), estimate(today, List.of(), null));
    }

    @Test
    void matchesTheFullUnroundedForecastBeyondTheVisibleSevenMonths() {
        var forecasts = new HashMap<YearMonth, Observation>();
        for (int month = 0; month < 8; month++) forecasts.put(MARCH.plusMonths(month), forecast(1));
        var points = points(FIRST, 8, 0L, forecasts, Map.of());
        var date = MARCH.plusMonths(7).atEndOfMonth();
        assertEquals(new Estimate("date", date, date), estimate(FIRST, points, null));
    }

    @Test
    void usesTheDeliveryDayAcrossPlannedMonthsAndRespectsAPhysicalOpeningCount() {
        var april = MARCH.plusMonths(1);
        var forecasts = Map.of(MARCH, forecast(31), april, forecast(30));
        var points = points(FIRST, 10, 0L, forecasts, Map.of(april, shipment(30)));
        var date = april.atDay(9);
        assertEquals(new Estimate("date", date, date), estimate(FIRST, points, on(5)));
        var priorReceipt = FIRST.minusDays(2);
        assertEquals(exact(10), estimate(FIRST, points, new DeliveryWindow(priorReceipt, priorReceipt)));
    }

    @Test
    void treatsTheDayOfAnUnscheduledBalanceAdjustmentAsUncertain() {
        var observation = new Observation(null, 0L, 1, "employee", null, null, null, NONE, NONE, 0L, 0);
        var points = points(FIRST, 20, 0L, Map.of(MARCH, observation), Map.of());
        assertEquals(new Estimate("range", FIRST, MARCH.atEndOfMonth()), estimate(FIRST, points, null));
    }

    private static Estimate estimate(LocalDate today, List<Point> points, DeliveryWindow window) {
        return StockDepletionForecast.estimate(today, points, window == null ? Map.of() : Map.of(ID, window), true);
    }

    private static Estimate exact(int marchDay) {
        return new Estimate("date", MARCH.atDay(marchDay), MARCH.atDay(marchDay));
    }

    private static DeliveryWindow on(int day) {
        return new DeliveryWindow(MARCH.atDay(day), MARCH.atDay(day));
    }

    private static Observation forecast(long units) {
        return new Observation(null, null, 1, "employee", null, null, null, NONE, NONE, units, 0);
    }

    private static List<Shipment> shipment(long units) {
        return List.of(new Shipment(ID, "57", BigDecimal.valueOf(units)));
    }

    private static List<Point> points(LocalDate today, long opening, Long sold,
                                      Map<YearMonth, Observation> forecasts, Map<YearMonth, List<Shipment>> receipts) {
        var last = forecasts.keySet().stream().max(YearMonth::compareTo).orElseThrow();
        var movement = new Movement(null, null, null, BigDecimal.valueOf(opening), null);
        var product = new SourceProduct("Trimmer", null, "PNK", false, Map.of(MARCH.toString(), movement));
        var source = new Source(null, MARCH.toString(), last.toString(), 0, BigDecimal.ZERO, Map.of(), List.of(product));
        Map<String, Map<LocalDate, Long>> actuals = sold == null ? Map.of() : Map.of("PNK", Map.of(FIRST, sold));
        return StockCategoryReport.calculate(new Category("S", 1, "Trimmers", 0), source, today, MARCH, last,
                sold == null ? null : FIRST, actuals, Map.of("PNK", forecasts), Map.of("PNK", receipts))
                .products().getFirst().months();
    }
}
