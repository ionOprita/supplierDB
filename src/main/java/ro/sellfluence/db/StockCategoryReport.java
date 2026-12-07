package ro.sellfluence.db;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static java.math.BigDecimal.ZERO;

/** Category inputs come from the workbook. The demand series is rebuilt from finalized order quantities. */
public final class StockCategoryReport {
    private StockCategoryReport() {}

    private static final JsonMapper JSON = JsonMapper.builder()
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    public record Category(String group, int id, String title, int position) {}
    public record Source(String spreadsheetId, String firstMonth, String lastMonth, int startAfterDays, BigDecimal delayDays,
                         Map<String, BigDecimal> marketUnits, List<SourceProduct> products) {}
    public record SourceProduct(String name, String company, String pnk, boolean withdrawn, Map<String, Movement> months) {}
    public record Movement(BigDecimal imports, BigDecimal withdrawals, BigDecimal offset, BigDecimal openingStock,
                           BigDecimal manualSales) {}
    private static final Movement EMPTY = new Movement(null, null, null, null, null);

    public record QuantityOverride(Long units, String author, String timestamp) {
        static final QuantityOverride NONE = new QuantityOverride(null, null, null);

        BigDecimal effective(BigDecimal fromSheet) {
            return units == null ? fromSheet : BigDecimal.valueOf(units);
        }
    }

    public record Observation(Long observedSales, Long observedClosingStock, long revision, String observedBy,
                              String observedAt, LocalDate salesMeasuredOn, Long dbSalesAtMeasurement,
                              QuantityOverride importPlan, QuantityOverride stockOffset) {}
    private static final Observation NO_OBSERVATION = new Observation(null, null, 0, null, null, null, null,
            QuantityOverride.NONE, QuantityOverride.NONE);
    public record Month(String month, BigDecimal marketUnits) {}
    public record Shipment(UUID id, String title, BigDecimal quantity) {}
    public record Point(String month, Long actualSales, BigDecimal projectedSales, BigDecimal manualSales,
                        String salesBasis, BigDecimal imports, BigDecimal withdrawals, BigDecimal offset,
                        BigDecimal openingStock, BigDecimal calculatedClosingStock, BigDecimal stockEom, String stockBasis,
                        Long observedSales, Long observedClosingStock, long observationRevision, String observedBy,
                        String observedAt, String observationSalesDate, BigDecimal effectiveSales,
                        BigDecimal sheetImports, Long plannedImports, String plannedBy, String plannedAt,
                        BigDecimal baseImports, List<Shipment> shipments,
                        BigDecimal sheetOffset, Long offsetOverride, String offsetBy, String offsetAt) {}
    public record Product(String name, String company, String pnk, boolean withdrawn, List<Point> months) {}
    public record Report(String group, int id, String title, String firstMonth, String lastMonth, String from,
                         String to, String asOf, String coverageStart, List<Month> months, List<Product> products) {}

    public static Source parseSource(String json) {
        Source src = JSON.readValue(json, Source.class);
        if (src == null || src.marketUnits() == null || src.products() == null || src.delayDays() == null
                || src.delayDays().signum() < 0 || src.startAfterDays() < 0)
            throw new IllegalArgumentException("Datele de categorie sau setările de estimare sunt incomplete.");
        var first = month(src.firstMonth());
        var last = month(src.lastMonth());
        if (first.isAfter(last)) throw new IllegalArgumentException("Intervalul de luni al categoriei este invalid.");
        var keys = new HashSet<String>();
        for (var product : src.products()) {
            if (product == null || product.name() == null || product.name().isBlank() || product.months() == null)
                throw new IllegalArgumentException("Poziție de produs incompletă în categoria sursă.");
            if (product.pnk() != null && !product.pnk().isBlank() && !keys.add(product.pnk()))
                throw new IllegalArgumentException("PNK repetat în aceeași categorie: " + product.pnk());
            for (var key : product.months().keySet()) {
                var m = month(key);
                if (m.isBefore(first) || m.isAfter(last) || product.months().get(key) == null)
                    throw new IllegalArgumentException("Lună de produs în afara intervalului de categorie: " + key);
            }
        }
        for (var e : src.marketUnits().entrySet()) {
            month(e.getKey());
            if (e.getValue() == null || e.getValue().signum() < 0)
                throw new IllegalArgumentException("Volum de piață invalid pentru " + e.getKey());
        }
        return src;
    }

    static YearMonth month(String value) {
        if (value == null || !value.matches("[0-9]{4}-(0[1-9]|1[0-2])"))
            throw new IllegalArgumentException("Luna trebuie să aibă formatul AAAA-LL.");
        try { return YearMonth.parse(value); }
        catch (DateTimeParseException e) { throw new IllegalArgumentException("Lună invalidă.", e); }
    }

    static Report calculate(Category category, Source source, LocalDate today, YearMonth from, YearMonth to,
                            LocalDate coverageStart, Map<String, Map<LocalDate, Long>> actuals,
                            Map<String, Map<YearMonth, Observation>> observations,
                            Map<String, Map<YearMonth, List<Shipment>>> shipments) {
        var months = new ArrayList<Month>();
        for (var m = from; !m.isAfter(to); m = m.plusMonths(1)) {
            months.add(new Month(m.toString(), source.marketUnits().get(m.toString())));
        }
        var products = new ArrayList<Product>();
        for (var p : source.products()) {
            String key = p.pnk() == null ? "" : p.pnk();
            products.add(product(source, p, today, from, to, coverageStart,
                    actuals.getOrDefault(key, Map.of()), observations.getOrDefault(key, Map.of()),
                    shipments.getOrDefault(key, Map.of())));
        }
        return new Report(category.group(), category.id(), category.title(), source.firstMonth(), source.lastMonth(),
                from.toString(), to.toString(), today.toString(), coverageStart == null ? null : coverageStart.toString(),
                months, products);
    }

    private record Demand(BigDecimal units, String basis) {}
    private static final Demand UNKNOWN = new Demand(null, "unavailable");

    private static Product product(Source source, SourceProduct product, LocalDate today, YearMonth from, YearMonth to,
                                   LocalDate coverageStart, Map<LocalDate, Long> actuals,
                                   Map<YearMonth, Observation> observations, Map<YearMonth, List<Shipment>> shipments) {
        var points = new ArrayList<Point>();
        var current = YearMonth.from(today);
        BigDecimal previousDemand = null;
        BigDecimal closing = null;
        Long priorObservedStock = null;
        for (var m = month(source.firstMonth()); !m.isAfter(to); m = m.plusMonths(1)) {
            String key = m.toString();
            var movement = product.months().getOrDefault(key, EMPTY);
            var obs = observations.getOrDefault(m, NO_OBSERVATION);
            boolean withinCoverage = coverageStart != null && !m.isAfter(current) && !m.atEndOfMonth().isBefore(coverageStart)
                    && product.pnk() != null && !product.pnk().isBlank();
            Long actual = withinCoverage ? actuals.getOrDefault(m.atDay(1), 0L) : null;
            boolean fullHistory = withinCoverage && !coverageStart.isAfter(m.atDay(1));
            var effective = effectiveSales(actual, obs);
            var demand = demand(source, m, today, effective, fullHistory, obs.observedSales() != null, previousDemand);
            previousDemand = demand.units();

            // A physical stock observation for the first of a month is also the preceding month's closing balance.
            var physicalOpening = m.isAfter(current) ? null : movement.openingStock();
            if (priorObservedStock != null) physicalOpening = BigDecimal.valueOf(priorObservedStock);
            BigDecimal opening = physicalOpening != null ? physicalOpening : closing;
            BigDecimal sheetImports = zero(movement.imports());
            var plan = obs.importPlan();
            var adjustment = obs.stockOffset();
            BigDecimal baseImports = plan.effective(sheetImports);
            var monthlyShipments = shipments.getOrDefault(m, List.of());
            BigDecimal imports = monthlyShipments.stream().map(Shipment::quantity).reduce(baseImports, BigDecimal::add);
            BigDecimal sheetOffset = zero(movement.offset());
            BigDecimal offset = adjustment.effective(sheetOffset);
            BigDecimal calculated = null;
            if (opening != null && demand.units() != null) {
                calculated = opening.add(imports).add(zero(movement.withdrawals()))
                        .add(offset).subtract(demand.units());
            }
            var next = m.plusMonths(1);
            var nextOpening = next.isAfter(current) ? null : product.months().getOrDefault(next.toString(), EMPTY).openingStock();
            closing = calculated;
            String basis = calculated == null ? "unavailable" : "estimated";
            if (nextOpening != null) {
                closing = nextOpening;
                basis = "sheet";
            }
            priorObservedStock = obs.observedClosingStock();
            if (priorObservedStock != null) {
                closing = BigDecimal.valueOf(priorObservedStock);
                basis = "employee";
            }
            if (!m.isBefore(from)) {
                points.add(new Point(key, actual, m.isBefore(current) ? null : demand.units(), movement.manualSales(),
                        demand.basis(), imports, zero(movement.withdrawals()), offset,
                        physicalOpening, calculated, closing, basis, obs.observedSales(), obs.observedClosingStock(),
                        obs.revision(), obs.observedBy(), obs.observedAt(),
                        obs.salesMeasuredOn() == null ? null : obs.salesMeasuredOn().toString(), effective,
                        sheetImports, plan.units(), plan.author(), plan.timestamp(), baseImports, monthlyShipments,
                        sheetOffset, adjustment.units(), adjustment.author(), adjustment.timestamp()));
            }
        }
        return new Product(product.name(), product.company(), product.pnk(), product.withdrawn(), points);
    }

    private static BigDecimal effectiveSales(Long actual, Observation obs) {
        if (obs.observedSales() == null) return actual == null ? null : BigDecimal.valueOf(actual);
        var measured = BigDecimal.valueOf(obs.observedSales());
        if (obs.dbSalesAtMeasurement() == null) return measured;
        // An observation captured mid-month replaces only what had accumulated at its recording.
        // Later finalized orders (and subsequent reversals) continue to move the total.
        return measured.add(BigDecimal.valueOf(actual == null ? 0 : actual))
                .subtract(BigDecimal.valueOf(obs.dbSalesAtMeasurement())).max(ZERO);
    }

    private static Demand demand(Source src, YearMonth period, LocalDate today, BigDecimal effective, boolean fullHistory,
                                 boolean hasObservation, BigDecimal previous) {
        var current = YearMonth.from(today);
        if (period.isBefore(current)) {
            if (effective == null || (!hasObservation && !fullHistory)) return UNKNOWN;
            return new Demand(effective, hasObservation ? "observed" : "finalized");
        }
        if (period.equals(current) && !today.isBefore(period.atDay(1).plusDays(src.startAfterDays()))) {
            var elapsed = BigDecimal.valueOf(today.getDayOfMonth() - 1L).subtract(src.delayDays()).setScale(0, RoundingMode.FLOOR);
            if ((hasObservation || fullHistory) && effective != null && elapsed.signum() > 0) {
                var estimate = effective.multiply(BigDecimal.valueOf(period.lengthOfMonth()))
                        .divide(elapsed, 6, RoundingMode.HALF_UP);
                return new Demand(estimate, "prorated");
            }
        }
        var priorMarket = src.marketUnits().get(period.minusMonths(1).toString());
        var market = src.marketUnits().get(period.toString());
        if (previous == null || priorMarket == null || priorMarket.signum() == 0 || market == null) return UNKNOWN;
        var estimate = previous.multiply(market, MathContext.DECIMAL128).divide(priorMarket, 6, RoundingMode.HALF_UP);
        if (period.equals(current) && effective != null) estimate = estimate.max(effective);
        return new Demand(estimate, "market_trend");
    }

    private static BigDecimal zero(BigDecimal value) { return value == null ? ZERO : value; }
}
