package ro.sellfluence.db;

import ro.sellfluence.db.StockCategoryReport.ForecastEstimate;
import ro.sellfluence.db.StockCategoryReport.TransportSettings;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Read-only projection of the monthly category reports and warehouse delivery estimates. */
public final class StockCentralizer {
    private StockCentralizer() {}

    public record Overview(String asOf, List<String> months, Map<String, List<String>> markers, List<Product> products) {}
    public record Scenario(BigDecimal prudent, BigDecimal optimistic, BigDecimal demand, ForecastEstimate forecast,
                           BigDecimal imports, BigDecimal withdrawals) {}
    public record Product(String name, String pnk, String category, List<BigDecimal> balances,
                          StockDepletionForecast.Estimate depletion, Boolean continueToSell, Boolean attention,
                          String depletionMonth, boolean monthlyCoverageComplete, List<Scenario> scenarios,
                          Boolean highDemandAttention, String highDemandDepletionMonth) {}

    static Overview summarize(LocalDate today, List<StockCategoryReport.Report> categories,
                              Map<UUID, StockDepletionForecast.DeliveryWindow> deliveries,
                              Map<String, Boolean> selling, TransportSettings settings) {
        var current = YearMonth.from(today);
        var end = current.plusMonths(8).withMonth(12);
        var air = arrival(today, settings.airMonths());
        var sea = arrival(today, settings.seaMonths());
        var seaMonth = sea == null ? null : YearMonth.from(sea);
        var rail = railArrival(air, sea, settings);
        var months = new ArrayList<String>();
        var markers = new HashMap<String, List<String>>();
        for (var month = current; !month.isAfter(end); month = month.plusMonths(1)) {
            months.add(month.toString());
            var labels = new ArrayList<String>();
            if (month.equals(current)) labels.add("Azi");
            if (air != null && month.equals(YearMonth.from(air))) labels.add("AIR");
            if (rail != null && month.equals(YearMonth.from(rail))) labels.add("RAIL");
            if (sea != null && month.equals(YearMonth.from(sea))) labels.add("SEA");
            if (month.getMonthValue() == 11) labels.add("BF");
            if (!labels.isEmpty()) markers.put(month.toString(), labels);
        }
        var rows = new ArrayList<Product>();
        for (var category : categories) {
            boolean fullSalesHistory = category.coverageStart() != null
                    && !LocalDate.parse(category.coverageStart()).isAfter(today.withDayOfMonth(1));
            var last = YearMonth.parse(category.lastMonth());
            for (var product : category.products()) {
                if (product.withdrawn()) continue;
                var closings = new HashMap<String, BigDecimal>();
                var prudentClosings = new HashMap<String, BigDecimal>();
                var scenarios = new HashMap<String, Scenario>();
                boolean hasHighDemand = false;
                for (var point : product.months()) {
                    closings.put(point.month(), point.stockEom());
                    if (YearMonth.parse(point.month()).isBefore(current)) continue;
                    var forecast = point.forecast();
                    prudentClosings.put(point.month(), point.prudentStockEom());
                    scenarios.put(point.month(), new Scenario(point.prudentStockEom(), point.optimisticStockEom(),
                            point.usedMonthlySales(), forecast, point.imports(), point.withdrawals()));
                    if (forecast != null && forecast.highDemand() != null && point.usedMonthlySales() != null
                            && forecast.highDemand().compareTo(point.usedMonthlySales()) > 0) {
                        hasHighDemand = true;
                    }
                }
                var continuing = product.pnk() == null ? null : selling.get(product.pnk());
                var risk = monthlyRisk(closings, current, last, seaMonth, continuing);
                var highDemandRisk = hasHighDemand ? monthlyRisk(prudentClosings, current, last, seaMonth, continuing) : null;
                rows.add(new Product(product.name(), product.pnk(), category.title(), months.stream().map(closings::get).toList(),
                        StockDepletionForecast.estimate(today, product.months(), deliveries, fullSalesHistory),
                        continuing, risk.attention(), risk.firstNegative(), risk.complete(),
                        months.stream().map(scenarios::get).toList(), highDemandRisk == null ? null : highDemandRisk.attention(),
                        highDemandRisk == null ? null : highDemandRisk.firstNegative()));
            }
        }
        return new Overview(today.toString(), months, markers, rows);
    }

    private static LocalDate arrival(LocalDate today, Integer months) {
        return months == null || months < 0 ? null : today.plusMonths(months);
    }

    static LocalDate railArrival(LocalDate air, LocalDate sea, TransportSettings settings) {
        var a = settings.airDays();
        var r = settings.railDays();
        var s = settings.seaDays();
        if (air == null || sea == null || sea.isBefore(air) || a == null || r == null || s == null
                || a < 0 || s <= a || r < a || r > s) return null;
        // Interpolate between order-to-stock dates using the relative transit durations.
        var days = BigDecimal.valueOf(ChronoUnit.DAYS.between(air, sea)).multiply(BigDecimal.valueOf(r - a))
                .divide(BigDecimal.valueOf(s - a), 0, RoundingMode.HALF_UP);
        return air.plusDays(days.longValueExact());
    }

    record MonthlyRisk(String firstNegative, boolean complete, Boolean attention) {}

    static MonthlyRisk monthlyRisk(Map<String, BigDecimal> closings, YearMonth current, YearMonth last,
                                   YearMonth sea, Boolean continuing) {
        YearMonth firstNegative = null;
        YearMonth firstUnknown = last.isBefore(current) ? current : null;
        for (var month = current; !month.isAfter(last); month = month.plusMonths(1)) {
            var stock = closings.get(month.toString());
            if (stock == null) {
                if (firstUnknown == null) firstUnknown = month;
            } else if (stock.signum() < 0) {
                firstNegative = month;
                break;
            }
        }
        Boolean attention = null;
        if (Boolean.FALSE.equals(continuing)) attention = false;
        else if (Boolean.TRUE.equals(continuing) && sea != null) {
            if (firstNegative != null && !firstNegative.isAfter(sea)) attention = true;
            else if (!last.isBefore(sea) && (firstUnknown == null || firstUnknown.isAfter(sea))) attention = false;
        }
        return new MonthlyRisk(firstUnknown == null && firstNegative != null ? firstNegative.toString() : null,
                firstUnknown == null, attention);
    }

    static Map<String, Boolean> continuingProducts(Connection c, String group) throws SQLException {
        var result = new HashMap<String, Boolean>();
        try (var s = c.prepareStatement("""
                SELECT p.emag_pnk, p.continue_to_sell FROM product p JOIN vendor v ON v.id=p.vendor
                WHERE btrim(v.vendor_group)=? AND p.emag_pnk IS NOT NULL AND p.emag_pnk<>''
                """)) {
            s.setString(1, group);
            try (var r = s.executeQuery()) {
                while (r.next()) result.put(r.getString(1), r.getObject(2, Boolean.class));
            }
        }
        return result;
    }

    static Map<UUID, StockDepletionForecast.DeliveryWindow> deliveryWindows(Connection c, String group, LocalDate today)
            throws SQLException {
        var tracking = ImportTrackingTable.views(c, group);
        var result = new HashMap<UUID, StockDepletionForecast.DeliveryWindow>();
        try (var s = c.prepareStatement("""
                SELECT i.id, i.fields->>'arrivalDate' AS arrival, i.eta,
                       lower(btrim(i.fields->>'twoStop'))='da' AS two_stop, i.tracking_arrival_locked
                FROM stock_import i JOIN stock_category_shipment link ON link.import_id=i.id
                WHERE i.vendor_group=? AND i.deleted_at IS NULL
                """)) {
            s.setString(1, group);
            try (var r = s.executeQuery()) {
                while (r.next()) {
                    var id = r.getObject("id", UUID.class);
                    var window = deliveryWindow(today, StockImportCosts.date(r.getString("arrival")),
                            r.getObject("eta", LocalDate.class), r.getBoolean("two_stop"),
                            r.getBoolean("tracking_arrival_locked"), tracking.get(id));
                    if (window != null) result.put(id, window);
                }
            }
        }
        return result;
    }

    static StockDepletionForecast.DeliveryWindow deliveryWindow(LocalDate today, LocalDate arrival, LocalDate transitEta,
                                                                 boolean twoStop, boolean arrivalLocked,
                                                                 ImportTrackingTable.View tracking) {
        if (arrival != null) return new StockDepletionForecast.DeliveryWindow(arrival, arrival);
        if (twoStop) return null;
        if (tracking != null && "17TRACK".equals(tracking.provider())) {
            var delivered = StockImportCosts.date(tracking.deliveredOn());
            if (delivered != null && !arrivalLocked) return new StockDepletionForecast.DeliveryWindow(delivered, delivered);
            var from = StockImportCosts.date(tracking.etaFrom());
            var to = StockImportCosts.date(tracking.etaTo());
            if (from != null && from.isBefore(today)) from = today;
            if ((from != null || to != null) && (to == null || !to.isBefore(today))
                    && (from == null || to == null || !to.isBefore(from)))
                return new StockDepletionForecast.DeliveryWindow(from, to);
        }
        if (transitEta != null && !transitEta.isBefore(today))
            return new StockDepletionForecast.DeliveryWindow(transitEta, transitEta);
        return null;
    }
}
