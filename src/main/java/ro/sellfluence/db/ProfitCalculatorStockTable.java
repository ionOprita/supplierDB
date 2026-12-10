package ro.sellfluence.db;

import ro.sellfluence.db.ProfitCalculatorTable.CategoryProduct;
import ro.sellfluence.db.StockCategoryReport.Point;
import ro.sellfluence.db.StockImport.Calculation;
import ro.sellfluence.db.StockImportTable.LotDossier;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static java.math.BigDecimal.ZERO;

/** Estimates the lot currently being sold using the observed stock balance and FIFO. */
public final class ProfitCalculatorStockTable {
    private ProfitCalculatorStockTable() {}

    public record Lot(UUID id, String reference, String method, LocalDate arrivalDate, BigDecimal transitDays,
                      BigDecimal units, BigDecimal purchaseUnitRon, BigDecimal freightUnitRon,
                      BigDecimal importVatUnitRon, BigDecimal customsDutyUnitRon) {}

    public record ProductStock(Lot previous, Lot current, Lot next, BigDecimal daysSinceCurrentDelivery,
                               BigDecimal estimatedDaysUntilCurrentDepletion, BigDecimal averageCurrentDaysInStock,
                               BigDecimal currentUnitsRemaining, BigDecimal daysSinceNextDelivery) {}

    private record Forecast(List<Point> months, boolean salesCovered) {}

    private record Candidate(LotDossier dossier, List<Integer> positions, BigDecimal units, LocalDate arrival,
                             LocalDate eta, LocalDate plannedMonth, LocalDate ordered, String status) {
        UUID id() { return dossier.document().id(); }

        boolean received(LocalDate today) { return arrival != null && !arrival.isAfter(today); }

        boolean deliveredWithoutDate() { return arrival == null && "livrat".equals(status); }

        boolean hasPositiveOrUnknownUnits() { return units == null || units.signum() > 0; }

        boolean incoming(LocalDate today) {
            return !received(today) && !deliveredWithoutDate() && hasPositiveOrUnknownUnits()
                    && (eta != null || plannedMonth != null || ordered != null);
        }

        LocalDate scheduledDate() {
            if (arrival != null) return arrival;
            if (eta != null) return eta;
            return plannedMonth;
        }
    }

    private static final Comparator<Candidate> RECEIPT_ORDER = Comparator.comparing(Candidate::arrival)
            .thenComparing(Candidate::ordered, Comparator.nullsLast(Comparator.naturalOrder()))
            .thenComparingLong(candidate -> candidate.dossier().registerPosition());

    private static final Comparator<LocalDate> KNOWN_DATE_FIRST = Comparator.nullsLast(Comparator.naturalOrder());
    private static final Comparator<Candidate> INCOMING_ORDER = Comparator.comparing(Candidate::eta, KNOWN_DATE_FIRST)
            .thenComparing(Candidate::plannedMonth, KNOWN_DATE_FIRST).thenComparing(Candidate::ordered, KNOWN_DATE_FIRST)
            .thenComparingLong(candidate -> candidate.dossier().registerPosition());

    static Map<String, ProductStock> read(Connection db, String group, List<CategoryProduct> products, LocalDate today)
            throws SQLException {
        var active = products.stream().filter(product -> !product.retracted() && blankToNull(product.pnk()) != null)
                .collect(Collectors.toMap(CategoryProduct::productCode, product -> product));
        if (active.isEmpty()) return Map.of();
        var uniqueCodes = uniqueCodesByPnk(db, group);
        var candidates = candidates(db, group, active, uniqueCodes, today);
        if (candidates.isEmpty()) return Map.of();
        var pnks = candidates.keySet().stream().map(active::get).map(CategoryProduct::pnk)
                .filter(uniqueCodes::containsKey).collect(Collectors.toSet());
        var forecasts = pnks.isEmpty() ? Map.<String, List<Forecast>>of() : forecasts(db, group, pnks, today);
        var costByDossier = new HashMap<UUID, Calculation>();
        var result = new HashMap<String, ProductStock>();
        candidates.forEach((code, lots) -> {
            var matchingForecasts = forecasts.getOrDefault(active.get(code).pnk(), List.of());
            var forecast = matchingForecasts.size() == 1 ? matchingForecasts.getFirst() : null;
            result.put(code, select(lots, forecast, today, costByDossier));
        });
        return Map.copyOf(result);
    }

    private static Map<String, String> uniqueCodesByPnk(Connection db, String group) throws SQLException {
        var result = new HashMap<String, String>();
        try (var statement = db.prepareStatement("""
                SELECT p.emag_pnk, min(p.product_code)
                FROM product p JOIN vendor v ON v.id = p.vendor
                WHERE btrim(v.vendor_group) = ? AND NULLIF(btrim(p.emag_pnk), '') IS NOT NULL
                GROUP BY p.emag_pnk HAVING COUNT(*) = 1
                """)) {
            statement.setString(1, group);
            try (var rows = statement.executeQuery()) {
                while (rows.next()) result.put(rows.getString(1), rows.getString(2));
            }
        }
        return result;
    }

    private static Map<String, List<Forecast>> forecasts(Connection db, String group, Set<String> pnks,
                                                         LocalDate today) throws SQLException {
        var reports = StockCategoryTable.readProfitStockReports(db, group, pnks, today);
        var forecasts = new HashMap<String, List<Forecast>>();
        for (var report : reports.reports()) {
            boolean complete = report.coverageStart() != null
                    && !LocalDate.parse(report.coverageStart()).isAfter(today.withDayOfMonth(1));
            for (var product : report.products()) {
                boolean salesCovered = !reports.unknownCurrentSales().contains(product.pnk());
                if (!complete) {
                    salesCovered &= product.months().stream().anyMatch(point ->
                            point.month().equals(YearMonth.from(today).toString()) && point.observedSales() != null);
                }
                forecasts.computeIfAbsent(product.pnk(), _ -> new ArrayList<>())
                        .add(new Forecast(product.months(), salesCovered));
            }
        }
        return forecasts;
    }

    private static Map<String, List<Candidate>> candidates(Connection db, String group, Map<String, CategoryProduct> active,
                                                          Map<String, String> uniqueCodes, LocalDate today) throws SQLException {
        var candidates = new HashMap<String, List<Candidate>>();
        var tracking = ImportTrackingTable.views(db, group);
        for (var dossier : StockImportTable.readLotDossiers(db, group)) {
            var document = dossier.document();
            var fields = document.fields();
            var status = fields.getOrDefault("status", "").strip().toLowerCase(Locale.ROOT);
            if (status.startsWith("anulat") || status.equals("cancelled") || status.equals("canceled")) continue;
            var matching = new HashMap<String, List<Integer>>();
            for (int index = 0; index < document.lines().size(); index++) {
                var line = document.lines().get(index);
                var linePnk = blankToNull(line.pnk());
                var code = blankToNull(line.productCode());
                if (code == null && linePnk != null) code = uniqueCodes.get(linePnk);
                var product = code == null ? null : active.get(code);
                if (product != null && (linePnk == null || linePnk.equals(product.pnk()))) {
                    matching.computeIfAbsent(code, _ -> new ArrayList<>()).add(index);
                }
            }
            if (matching.isEmpty()) continue;

            var arrival = StockImportCosts.date(fields.get("arrivalDate"));
            var ordered = StockImportCosts.date(fields.get("orderDate"));
            var window = StockCentralizer.deliveryWindow(today, arrival, dossier.transitEta(),
                    "da".equalsIgnoreCase(fields.getOrDefault("twoStop", "").strip()), dossier.arrivalLocked(),
                    tracking.get(document.id()));
            var eta = window == null ? null : window.from() != null ? window.from() : window.to();
            matching.forEach((code, positions) -> {
                var planned = dossier.assignedPnks().contains(active.get(code).pnk()) ? dossier.plannedMonth() : null;
                var units = ZERO;
                for (int position : positions) {
                    var quantity = document.lines().get(position).quantity();
                    if (quantity == null) {
                        units = null;
                        break;
                    }
                    units = units.add(quantity);
                }
                candidates.computeIfAbsent(code, _ -> new ArrayList<>())
                        .add(new Candidate(dossier, positions, units, arrival, eta, planned, ordered, status));
            });
        }
        return candidates;
    }

    private static ProductStock select(List<Candidate> lots, Forecast forecast, LocalDate today,
                                       Map<UUID, Calculation> costByDossier) {
        var incoming = lots.stream().filter(lot -> lot.incoming(today)).min(INCOMING_ORDER).orElse(null);
        var balance = balance(lots, forecast, today);
        if (balance != null && balance.signum() > 0) {
            var received = lots.stream().filter(lot -> lot.received(today) && lot.hasPositiveOrUnknownUnits())
                    .sorted(RECEIPT_ORDER).toList();
            for (int index = received.size() - 1; index >= 0; index--) {
                var current = received.get(index);
                if (current.units() == null) break;
                if (balance.compareTo(current.units()) <= 0) {
                    var previous = index > 0 ? received.get(index - 1) : null;
                    var next = index + 1 < received.size() ? received.get(index + 1) : incoming;
                    var elapsed = daysBetween(current.arrival(), today);
                    var remainingDays = daysToDepletion(today, forecast.months(), balance);
                    var average = remainingDays == null ? null : elapsed.add(remainingDays).divide(BigDecimal.TWO);
                    var cost = costByDossier.computeIfAbsent(current.id(),
                            _ -> StockImportCosts.calculateForProfit(current.dossier().document()));
                    return new ProductStock(lot(previous, today, null), lot(current, today, cost), lot(next, today, null),
                            elapsed, remainingDays, average, balance,
                            next == null || !next.received(today) ? null : daysBetween(next.arrival(), today));
                }
                balance = balance.subtract(current.units());
            }
        }
        return new ProductStock(null, null, lot(incoming, today, null), null, null, null, null, null);
    }

    private static BigDecimal balance(List<Candidate> lots, Forecast forecast, LocalDate today) {
        if (forecast == null || !forecast.salesCovered()) return null;
        var monthStart = today.withDayOfMonth(1);
        var current = YearMonth.from(today).toString();
        var point = forecast.months().stream().filter(month -> month.month().equals(current)).findFirst().orElse(null);
        if (point == null || point.openingForCalculation() == null || point.effectiveSales() == null) return null;

        var standalone = ZERO;
        var receipts = ZERO;
        for (var candidate : lots) {
            var scheduled = candidate.scheduledDate();
            if (candidate.deliveredWithoutDate()
                    && ((scheduled != null && YearMonth.from(scheduled).equals(YearMonth.from(today)))
                        || (candidate.ordered() != null && !candidate.ordered().isBefore(monthStart)))) return null;
            if (candidate.plannedMonth() == null && scheduled != null
                    && YearMonth.from(scheduled).equals(YearMonth.from(today))) {
                if (candidate.units() == null && point.baseImports().signum() != 0) return null;
                if (candidate.units() != null) standalone = standalone.add(candidate.units());
            }
            if (candidate.received(today) && !candidate.arrival().isBefore(monthStart)) {
                if (candidate.units() == null) return null;
                receipts = receipts.add(candidate.units());
            }
        }
        if (point.baseImports().signum() != 0 && standalone.compareTo(point.baseImports()) != 0) return null;

        var openingDelta = openingDelta(lots, forecast.months(), monthStart, today);
        if (openingDelta == null) return null;
        return point.openingForCalculation().add(openingDelta).add(receipts).add(point.withdrawals()).add(point.offset())
                .subtract(point.effectiveSales());
    }

    /** A carried opening places linked receipts in their planned month. Move them to their actual receipt period. */
    private static BigDecimal openingDelta(List<Candidate> lots, List<Point> months, LocalDate monthStart, LocalDate today) {
        LocalDate anchor = null;
        for (var point : months) {
            var start = YearMonth.parse(point.month()).atDay(1);
            if (start.isAfter(monthStart)) break;
            if (point.openingStock() != null) anchor = start;
            if (point.closingAdjustment() != null && start.isBefore(monthStart)) anchor = start.plusMonths(1);
        }
        var booked = new HashMap<UUID, BigDecimal>();
        for (var point : months) {
            if (inOpening(YearMonth.parse(point.month()).atDay(1), anchor, monthStart)) {
                for (var shipment : point.shipments()) booked.merge(shipment.id(), shipment.quantity(), BigDecimal::add);
            }
        }
        var delta = ZERO;
        for (var lot : lots) {
            if (lot.plannedMonth() == null) continue;
            var bookedUnits = booked.remove(lot.id());
            boolean receivedInOpening = lot.received(today) && inOpening(lot.arrival(), anchor, monthStart);
            if (bookedUnits != null) {
                if (lot.deliveredWithoutDate()) return null;
                delta = delta.subtract(bookedUnits);
            }
            if (receivedInOpening) {
                if (lot.units() == null) return null;
                delta = delta.add(lot.units());
            }
        }
        return booked.values().stream().anyMatch(units -> units.signum() != 0) ? null : delta;
    }

    private static boolean inOpening(LocalDate date, LocalDate anchor, LocalDate monthStart) {
        return date.isBefore(monthStart) && (anchor == null || !date.isBefore(anchor));
    }

    private static BigDecimal daysToDepletion(LocalDate today, List<Point> months, BigDecimal units) {
        var start = today.plusDays(1);
        for (var point : months) {
            var month = YearMonth.parse(point.month());
            if (month.isBefore(YearMonth.from(start))) continue;
            if (!month.equals(YearMonth.from(start))) return null;
            var demand = point.usedMonthlySales();
            if (demand == null) return null;
            if (month.equals(YearMonth.from(today))) {
                if (point.effectiveSales() == null) return null;
                demand = demand.subtract(point.effectiveSales()).max(ZERO);
            }
            int days = month.lengthOfMonth() - start.getDayOfMonth() + 1;
            if (demand.compareTo(units) >= 0) {
                var needed = units.multiply(BigDecimal.valueOf(days)).divide(demand, 0, RoundingMode.CEILING);
                return daysBetween(today, start.plusDays(needed.longValueExact() - 1));
            }
            units = units.subtract(demand);
            start = month.plusMonths(1).atDay(1);
        }
        return null;
    }

    private static Lot lot(Candidate candidate, LocalDate today, Calculation cost) {
        if (candidate == null) return null;
        var document = candidate.dossier().document();
        var fields = document.fields();
        var arrival = candidate.received(today) ? candidate.arrival() : null;
        var ship = StockImportCosts.date(fields.get("shipDate"));
        var transit = arrival == null || ship == null || ship.isAfter(arrival) ? null : daysBetween(ship, arrival);
        return new Lot(candidate.id(), blankToNull(fields.get("reference")), blankToNull(StockImportCosts.mode(fields.get("method"))),
                arrival, transit, candidate.units(), unitCost(candidate, cost, "purchaseUnitRon"),
                unitCost(candidate, cost, "freightUnitRon"), unitCost(candidate, cost, "vatUnitRon"),
                unitCost(candidate, cost, "dutyUnitRon"));
    }

    private static BigDecimal unitCost(Candidate candidate, Calculation cost, String key) {
        if (cost == null) return null;
        var amount = ZERO;
        for (int position : candidate.positions()) {
            var quantity = candidate.dossier().document().lines().get(position).quantity();
            if (quantity.signum() == 0) continue;
            var value = cost.lines().get(position).get(key);
            if (value == null) return null;
            amount = amount.add(quantity.multiply(value));
        }
        return amount.divide(candidate.units(), MathContext.DECIMAL128);
    }

    private static BigDecimal daysBetween(LocalDate start, LocalDate end) {
        return BigDecimal.valueOf(ChronoUnit.DAYS.between(start, end));
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }
}
