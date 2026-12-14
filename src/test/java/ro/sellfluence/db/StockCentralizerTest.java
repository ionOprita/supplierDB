package ro.sellfluence.db;

import org.junit.jupiter.api.Test;
import ro.sellfluence.db.StockCategoryReport.TransportSettings;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class StockCentralizerTest {
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 8);
    private static final TransportSettings SETTINGS = new TransportSettings(3, 6, 12, 42, 90);

    @Test
    void showsTheRemainderOfTheYearContainingTheEighthFutureMonth() {
        var overview = StockCentralizer.summarize(TODAY, List.of(), Map.of(), Map.of(), SETTINGS);
        assertEquals(13, overview.months().size());
        assertEquals("2026-12", overview.months().getFirst());
        assertEquals("2027-12", overview.months().getLast());
        assertEquals(Map.of("2026-12", List.of("Azi"), "2027-03", List.of("AIR"), "2027-04", List.of("RAIL"),
                "2027-06", List.of("SEA"), "2027-11", List.of("BF")), overview.markers());
        assertEquals(LocalDate.of(2027, 4, 12), StockCentralizer.railArrival(TODAY.plusMonths(3), TODAY.plusMonths(6), SETTINGS));
        var january = StockCentralizer.summarize(LocalDate.of(2027, 1, 31), List.of(), Map.of(), Map.of(), SETTINGS);
        assertEquals(12, january.months().size());
        assertEquals("2027-12", january.months().getLast());
    }

    @Test
    void keepsOverlappingMarkersAndOmitsOnlyThoseMissingTheirInputs() {
        var november = LocalDate.of(2026, 11, 4);
        var together = StockCentralizer.summarize(november, List.of(), Map.of(), Map.of(),
                new TransportSettings(0, 0, 12, 42, 90));
        assertEquals(List.of("Azi", "AIR", "RAIL", "SEA", "BF"), together.markers().get("2026-11"));
        var partial = StockCentralizer.summarize(november, List.of(), Map.of(), Map.of(),
                new TransportSettings(0, null, null, 42, 90));
        assertEquals(Map.of("2026-11", List.of("Azi", "AIR", "BF"), "2027-11", List.of("BF")), partial.markers());
        assertNull(StockCentralizer.railArrival(TODAY, TODAY.plusMonths(2), new TransportSettings(0, 2, 20, 10, 30)));
        assertNull(StockCentralizer.railArrival(TODAY, TODAY.plusMonths(2), new TransportSettings(0, 2, 20, 20, 20)));
    }

    @Test
    void firstNegativeMonthAndAttentionUseDifferentHorizonsAndRawSignedBalances() {
        var first = YearMonth.from(TODAY);
        var sea = first.plusMonths(6);
        var last = first.plusMonths(10);
        var closings = new HashMap<String, BigDecimal>();
        var quantities = List.of(625, 572, 510, 406, 319, 244, 62, 348, 236, 10, -89);
        for (int i = 0; i < quantities.size(); i++)
            closings.put(first.plusMonths(i).toString(), BigDecimal.valueOf(quantities.get(i)));
        closings.put(first.minusMonths(1).toString(), BigDecimal.TEN.negate());
        assertEquals(new StockCentralizer.MonthlyRisk("2027-10", true, false),
                StockCentralizer.monthlyRisk(closings, first, last, sea, true));
        closings.put(sea.toString(), BigDecimal.ZERO);
        assertEquals(new StockCentralizer.MonthlyRisk("2027-10", true, false),
                StockCentralizer.monthlyRisk(closings, first, last, sea, true));
        closings.put(sea.toString(), new BigDecimal("-0.01"));
        assertEquals(new StockCentralizer.MonthlyRisk("2027-06", true, true),
                StockCentralizer.monthlyRisk(closings, first, last, sea, true));
        assertEquals(false, StockCentralizer.monthlyRisk(closings, first, last, sea, false).attention());
        assertNull(StockCentralizer.monthlyRisk(closings, first, last, sea, null).attention());
        assertNull(StockCentralizer.monthlyRisk(closings, first, last, null, true).attention());
        closings.remove(first.toString());
        assertEquals(new StockCentralizer.MonthlyRisk(null, false, true),
                StockCentralizer.monthlyRisk(closings, first, last, sea, true));
    }

    @Test
    void missingProjectionBeforeSeaKeepsAttentionUnknown() {
        var first = YearMonth.from(TODAY);
        var last = first.plusMonths(1);
        var closings = Map.of(first.toString(), BigDecimal.ZERO, last.toString(), BigDecimal.TEN);
        assertEquals(new StockCentralizer.MonthlyRisk(null, true, false),
                StockCentralizer.monthlyRisk(closings, first, last, last, true));
        assertEquals(new StockCentralizer.MonthlyRisk(null, true, null),
                StockCentralizer.monthlyRisk(closings, first, last, last.plusMonths(1), true));
        assertEquals(new StockCentralizer.MonthlyRisk(null, false, null),
                StockCentralizer.monthlyRisk(Map.of(last.toString(), BigDecimal.ONE), first, last, last, true));
    }

    @Test
    void showsTheCategoryForecastAndItsHighDemandWarningIndependentlyOfBaseStock() {
        var current = YearMonth.from(TODAY);
        var prior = current.minusYears(1);
        var move = new StockCategoryReport.Movement(new BigDecimal("20"), new BigDecimal("-5"), null,
                new BigDecimal("100"), null);
        var product = new StockCategoryReport.SourceProduct("Model", "S", "PNK", false,
                Map.of(current.toString(), move));
        var source = new StockCategoryReport.Source(null, prior.toString(), current.toString(), 20, BigDecimal.ZERO,
                Map.of(), List.of(product));
        var category = new StockCategoryReport.Category("S", 1, "Category", 1);
        var report = StockCategoryReport.calculate(category, source, TODAY, current, current, prior.atDay(1),
                Map.of("PNK", Map.of(prior.atDay(1), 100L)), Map.of(), Map.of(), StockCategoryReport.ForecastMarket.EMPTY);
        var row = StockCentralizer.summarize(TODAY, List.of(report), Map.of(), Map.of("PNK", true),
                new TransportSettings(0, 0, 12, 42, 90)).products().getFirst();
        var point = report.products().getFirst().months().getFirst();
        var scenario = row.scenarios().getFirst();

        assertEquals(0, new BigDecimal("15").compareTo(row.balances().getFirst()));
        assertEquals(0, new BigDecimal("-15").compareTo(scenario.prudent()));
        assertEquals(0, new BigDecimal("45").compareTo(scenario.optimistic()));
        assertEquals(point.forecast(), scenario.forecast());
        assertEquals(point.usedMonthlySales(), scenario.demand());
        assertEquals(new BigDecimal("20"), scenario.imports());
        assertEquals(new BigDecimal("-5"), scenario.withdrawals());
        assertEquals(false, row.attention());
        assertNull(row.depletionMonth());
        assertEquals(true, row.highDemandAttention());
        assertEquals(current.toString(), row.highDemandDepletionMonth());
        assertNull(row.scenarios().get(1));
    }

    @Test
    void onlyWarehouseReceiptOrSingleStageFinalDeliveryDatesScheduleStock() {
        var first = TODAY.plusDays(2);
        var last = TODAY.plusDays(5);
        var courier = tracking("17TRACK", first, last, null);
        var recipient = new StockDepletionForecast.DeliveryWindow(first, last);
        assertEquals(recipient, StockCentralizer.deliveryWindow(TODAY, null, null, false, false, courier));
        assertEquals(new StockDepletionForecast.DeliveryWindow(first, null),
                StockCentralizer.deliveryWindow(TODAY, null, null, false, false, tracking("17TRACK", first, null, null)));
        assertEquals(new StockDepletionForecast.DeliveryWindow(null, last),
                StockCentralizer.deliveryWindow(TODAY, null, null, false, false, tracking("17TRACK", null, last, null)));
        assertNull(StockCentralizer.deliveryWindow(TODAY, null, last, true, false, courier));
        var port = tracking("SHIPSGO", first, last, null);
        assertNull(StockCentralizer.deliveryWindow(TODAY, null, null, false, false, port));
        var transit = last.plusDays(4);
        assertEquals(new StockDepletionForecast.DeliveryWindow(transit, transit),
                StockCentralizer.deliveryWindow(TODAY, null, transit, false, false, port));
        var arrived = TODAY.minusDays(1);
        assertEquals(new StockDepletionForecast.DeliveryWindow(arrived, arrived),
                StockCentralizer.deliveryWindow(TODAY, arrived, null, true, false, courier));
    }

    @Test
    void pastEstimatesDoNotTurnIntoReceiptsAndClearingADateIsRespected() {
        var past = TODAY.minusDays(2);
        var late = tracking("17TRACK", past, past, null);
        assertNull(StockCentralizer.deliveryWindow(TODAY, null, past, false, false, late));
        var range = tracking("17TRACK", past, TODAY.plusDays(1), null);
        assertEquals(new StockDepletionForecast.DeliveryWindow(TODAY, TODAY.plusDays(1)),
                StockCentralizer.deliveryWindow(TODAY, null, null, false, false, range));
        var delivered = tracking("17TRACK", null, null, past);
        assertEquals(new StockDepletionForecast.DeliveryWindow(past, past),
                StockCentralizer.deliveryWindow(TODAY, null, null, false, false, delivered));
        assertNull(StockCentralizer.deliveryWindow(TODAY, null, null, false, true, delivered));
    }

    private static ImportTrackingTable.View tracking(String provider, LocalDate from, LocalDate to, LocalDate delivered) {
        return new ImportTrackingTable.View(provider, null, null, null, null, from == null ? null : from.toString(),
                to == null ? null : to.toString(), null, delivered == null ? null : delivered.toString(), null, null, null);
    }
}
