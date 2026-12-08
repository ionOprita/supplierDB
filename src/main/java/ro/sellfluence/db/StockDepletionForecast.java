package ro.sellfluence.db;

import ro.sellfluence.db.StockCategoryReport.Point;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.TreeMap;
import java.util.UUID;

import static java.math.BigDecimal.ZERO;

/** Earliest and latest first day without stock, using the category forecast's unrounded quantities. */
public final class StockDepletionForecast {
    private StockDepletionForecast() {}

    public record DeliveryWindow(LocalDate from, LocalDate to) {}
    public record Estimate(String status, LocalDate earliest, LocalDate latest) {}

    public static Estimate estimate(LocalDate asOf, List<Point> points, Map<UUID, DeliveryWindow> deliveries,
                                    boolean fullSalesHistory) {
        var current = YearMonth.from(asOf);
        int first = 0;
        LocalDate anchor = null;
        while (first < points.size() && YearMonth.parse(points.get(first).month()).isBefore(current)) {
            var point = points.get(first++);
            if (point.openingStock() != null) anchor = YearMonth.parse(point.month()).atDay(1);
        }
        if (first == points.size() || !points.get(first).month().equals(current.toString())) {
            return new Estimate("unknown", null, null);
        }
        if (points.get(first).openingStock() != null) anchor = current.atDay(1);
        var remaining = points.subList(first, points.size());
        var low = new Schedule(false, anchor, current.atDay(1));
        var high = new Schedule(true, anchor, current.atDay(1));
        for (var point : points) {
            var month = YearMonth.parse(point.month());
            low.addMonth(month, point, deliveries);
            high.addMonth(month, point, deliveries);
        }
        var earliest = low.firstDepletion(asOf, remaining, fullSalesHistory);
        if (earliest.day == null) return new Estimate(earliest.complete ? "covered" : "unknown", null, null);
        var latest = high.firstDepletion(asOf, remaining, fullSalesHistory);
        if (latest.day == null) return new Estimate("possible", earliest.day, null);
        return new Estimate(earliest.day.equals(latest.day) ? "date" : "range", earliest.day, latest.day);
    }

    private record Outcome(LocalDate day, boolean complete) {}

    private static final class Schedule {
        final boolean highStock;
        final LocalDate lastCount;
        final LocalDate monthStart;
        final NavigableMap<LocalDate, BigDecimal> movements = new TreeMap<>();
        BigDecimal openingDifference = ZERO;

        Schedule(boolean highStock, LocalDate lastCount, LocalDate monthStart) {
            this.highStock = highStock;
            this.lastCount = lastCount;
            this.monthStart = monthStart;
        }

        void addMonth(YearMonth month, Point point, Map<UUID, DeliveryWindow> deliveries) {
            LocalDate start = month.atDay(1);
            LocalDate end = month.atEndOfMonth();
            for (var shipment : point.shipments()) {
                var window = deliveries.get(shipment.id());
                var from = window == null || window.from() == null ? start : window.from();
                var to = window == null || window.to() == null ? end : window.to();
                if (to.isBefore(from)) {
                    if (window.from() == null) from = to;
                    else if (window.to() == null) to = from;
                    else { from = start; to = end; }
                }
                var quantity = shipment.quantity();
                boolean early = (quantity.signum() > 0) == highStock;
                var receipt = early ? from : to;
                if (lastCount != null && from.isBefore(lastCount) && !to.isBefore(lastCount)) {
                    // A count already includes any earlier arrival. The two remaining possibilities
                    // are an arrival covered by the count, or a new receipt just after the count.
                    receipt = early ? lastCount : from;
                }
                if (includedInOpening(start)) openingDifference = openingDifference.subtract(quantity);
                if (includedInOpening(receipt)) openingDifference = openingDifference.add(quantity);
                move(receipt, quantity);
            }
            if (end.isBefore(monthStart)) return;
            undated(start, end, point.baseImports());
            undated(start, end, point.withdrawals());
            undated(start, end, point.offset());
            if (point.stockEom() != null && point.calculatedClosingStock() != null) {
                // The month-end adjustment has a known effect, but no known day of movement.
                undated(start, end, point.stockEom().subtract(point.calculatedClosingStock()));
            }
        }

        private boolean includedInOpening(LocalDate date) {
            return date.isBefore(monthStart) && (lastCount == null || !date.isBefore(lastCount));
        }

        private void undated(LocalDate start, LocalDate end, BigDecimal quantity) {
            if (quantity != null) move((quantity.signum() > 0) == highStock ? start : end, quantity);
        }

        private void move(LocalDate date, BigDecimal quantity) {
            if (!date.isBefore(monthStart) && quantity.signum() != 0) movements.merge(date, quantity, BigDecimal::add);
        }

        Outcome firstDepletion(LocalDate asOf, List<Point> points, boolean fullSalesHistory) {
            var balance = points.getFirst().openingForCalculation();
            if (balance == null) return new Outcome(null, false);
            balance = balance.add(openingDifference);
            for (var movement : movements.headMap(asOf, false).values()) balance = balance.add(movement);
            LocalDate start = asOf;
            for (var point : points) {
                var month = YearMonth.from(start);
                if (!point.month().equals(month.toString())) return new Outcome(null, false);
                var demand = point.usedMonthlySales();
                if (start.equals(asOf)) {
                    var sold = point.effectiveSales();
                    if (sold != null) {
                        balance = balance.subtract(sold);
                        if (demand != null) demand = demand.subtract(sold).max(ZERO);
                    }
                    if (asOf.getDayOfMonth() > 1 && (sold == null || (!fullSalesHistory && point.observedSales() == null))) {
                        // Partial order history gives a lower bound on units sold, even when it reports zero.
                        demand = null;
                    }
                }
                if (demand == null) {
                    if (balance.add(movements.getOrDefault(start, ZERO)).signum() <= 0) return new Outcome(start, true);
                    return new Outcome(null, false);
                }
                int days = month.lengthOfMonth() - start.getDayOfMonth() + 1;
                var divisor = BigDecimal.valueOf(days);
                // Compare exact numerators so a repeating daily rate reaches zero on its actual day.
                var stock = balance.multiply(divisor);
                for (int day = 0; day < days; day++) {
                    var date = start.plusDays(day);
                    var movement = movements.get(date);
                    if (movement != null) stock = stock.add(movement.multiply(divisor));
                    stock = stock.subtract(demand);
                    if (stock.signum() <= 0) return new Outcome(date, true);
                }
                balance = stock.divide(divisor);
                start = month.plusMonths(1).atDay(1);
            }
            return new Outcome(null, true);
        }
    }
}
