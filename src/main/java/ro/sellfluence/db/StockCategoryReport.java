package ro.sellfluence.db;

import com.fasterxml.jackson.annotation.JsonProperty;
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
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
                         Map<String, BigDecimal> marketUnits, List<SourceProduct> products, Map<String, BigDecimal> sheetMarketShare,
                         TransportSettings transportSettings, MarketLink marketLink) {
        public Source {
            if (sheetMarketShare == null) sheetMarketShare = Map.of();
        }

        public Source(String spreadsheetId, String firstMonth, String lastMonth, int startAfterDays, BigDecimal delayDays,
                      Map<String, BigDecimal> marketUnits, List<SourceProduct> products, Map<String, BigDecimal> sheetMarketShare,
                      TransportSettings transportSettings) {
            this(spreadsheetId, firstMonth, lastMonth, startAfterDays, delayDays, marketUnits, products,
                    sheetMarketShare, transportSettings, null);
        }

        public Source(String spreadsheetId, String firstMonth, String lastMonth, int startAfterDays, BigDecimal delayDays,
                      Map<String, BigDecimal> marketUnits, List<SourceProduct> products, Map<String, BigDecimal> sheetMarketShare) {
            this(spreadsheetId, firstMonth, lastMonth, startAfterDays, delayDays, marketUnits, products, sheetMarketShare, null);
        }

        public Source(String spreadsheetId, String firstMonth, String lastMonth, int startAfterDays, BigDecimal delayDays,
                      Map<String, BigDecimal> marketUnits, List<SourceProduct> products) {
            this(spreadsheetId, firstMonth, lastMonth, startAfterDays, delayDays, marketUnits, products, Map.of());
        }
    }
    public record MarketLink(String fileId, String country) {}
    public record MarketProduct(Integer rank, BigDecimal share, BigDecimal shareFactor) {}
    public record ForecastMarket(BigDecimal recentMarketUnits, BigDecimal priorMarketUnits,
                                 Map<String, MarketProduct> products, YearMonth marketAsOf) {
        public static final ForecastMarket EMPTY = new ForecastMarket(null, null, Map.of(), null);
    }
    public record TransportSettings(Integer airMonths, Integer seaMonths, Integer airDays, Integer railDays, Integer seaDays) {
        public static final TransportSettings EMPTY = new TransportSettings(null, null, null, null, null);
    }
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

    public record ClosingAdjustment(long target, BigDecimal opening, BigDecimal movements, BigDecimal demand) {
        BigDecimal apply(BigDecimal currentOpening, BigDecimal currentMovements, BigDecimal currentDemand) {
            return BigDecimal.valueOf(target).add(currentMovements.subtract(movements))
                    .add(change(currentOpening, opening)).subtract(change(currentDemand, demand));
        }

        private static BigDecimal change(BigDecimal current, BigDecimal atEdit) {
            // A physical closing count can be known even when its opening or monthly demand is missing.
            return current == null || atEdit == null ? ZERO : current.subtract(atEdit);
        }
    }

    public record Observation(Long observedSales, Long observedClosingStock, long revision, String observedBy,
                              String observedAt, LocalDate salesMeasuredOn, Long dbSalesAtMeasurement,
                              QuantityOverride importPlan, QuantityOverride stockOffset,
                              Long fixedMonthlySales, long salesAdjustment, ClosingAdjustment closingAdjustment,
                              Long forecastOverride) {
        public Observation(Long observedSales, Long observedClosingStock, long revision, String observedBy,
                           String observedAt, LocalDate salesMeasuredOn, Long dbSalesAtMeasurement,
                           QuantityOverride importPlan, QuantityOverride stockOffset,
                           Long fixedMonthlySales, long salesAdjustment) {
            this(observedSales, observedClosingStock, revision, observedBy, observedAt, salesMeasuredOn,
                    dbSalesAtMeasurement, importPlan, stockOffset, fixedMonthlySales, salesAdjustment, null, null);
        }

        public Observation(Long observedSales, Long observedClosingStock, long revision, String observedBy,
                           String observedAt, LocalDate salesMeasuredOn, Long dbSalesAtMeasurement,
                           QuantityOverride importPlan, QuantityOverride stockOffset) {
            this(observedSales, observedClosingStock, revision, observedBy, observedAt, salesMeasuredOn,
                    dbSalesAtMeasurement, importPlan, stockOffset, null, 0);
        }
    }
    private static final Observation NO_OBSERVATION = new Observation(null, null, 0, null, null, null, null,
            QuantityOverride.NONE, QuantityOverride.NONE);
    public record Month(String month, BigDecimal marketUnits, String stockTotalExact, BigDecimal sheetMarketShare) {}
    public record Shipment(UUID id, String title, BigDecimal quantity, long revision) {
        public Shipment(UUID id, String title, BigDecimal quantity) { this(id, title, quantity, 0); }
    }
    public record ForecastFormula(BigDecimal sales, BigDecimal multiplier, BigDecimal divisor, BigDecimal minimum) {
        private Demand demand(String basis, MathContext precision) {
            var estimate = sales.multiply(multiplier, precision).divide(divisor, 6, RoundingMode.HALF_UP);
            return new Demand(minimum == null ? estimate : estimate.max(minimum), basis, this);
        }
    }
    public record ForecastEstimate(BigDecimal lower, BigDecimal upper, BigDecimal highDemand, String confidence,
                                   String basis, BigDecimal lastYearSales, BigDecimal recentMarketUnits,
                                   BigDecimal priorMarketUnits, Integer rank, BigDecimal productShare,
                                   String marketAsOf) {}
    public record Point(String month, Long actualSales, BigDecimal projectedSales, BigDecimal manualSales,
                        String salesBasis, BigDecimal imports, BigDecimal withdrawals, BigDecimal offset,
                        BigDecimal openingStock, BigDecimal calculatedClosingStock, BigDecimal stockEom, String stockBasis,
                        Long observedSales, Long observedClosingStock, long observationRevision, String observedBy,
                        String observedAt, String observationSalesDate, BigDecimal effectiveSales,
                        BigDecimal sheetImports, Long plannedImports, String plannedBy, String plannedAt,
                        BigDecimal baseImports, List<Shipment> shipments,
                        BigDecimal sheetOffset, Long offsetOverride, String offsetBy, String offsetAt,
                        Long fixedMonthlySales, long salesAdjustment, BigDecimal usedMonthlySales, BigDecimal baseMonthlySales,
                        ClosingAdjustment closingAdjustment, BigDecimal openingForCalculation, ForecastFormula forecastFormula,
                        Long forecastOverride, ForecastEstimate forecast, BigDecimal prudentStockEom,
                        BigDecimal optimisticStockEom) {
        @JsonProperty("stockEomExact")
        public String stockEomExact() {
            return stockEom == null ? null : stockEom.stripTrailingZeros().toPlainString();
        }

        public ClosingAdjustment closingAdjustmentFor(long target) {
            return new ClosingAdjustment(target, openingForCalculation, imports.add(withdrawals).add(offset),
                    stockDemand(usedMonthlySales, effectiveSales));
        }
    }
    public record Product(String name, String company, String pnk, boolean withdrawn, List<Point> months) {}
    public record Report(String group, int id, String title, String firstMonth, String lastMonth, String from,
                         String to, String asOf, String coverageStart, List<Month> months, List<Product> products) {
        Report withSheetMarketShares(Map<String, BigDecimal> shares) {
            if (shares.isEmpty()) return this;
            var updated = months.stream().map(m -> new Month(m.month(), m.marketUnits(), m.stockTotalExact(),
                    shares.get(m.month()))).toList();
            return new Report(group, id, title, firstMonth, lastMonth, from, to, asOf, coverageStart, updated, products);
        }
    }

    public static Source parseSource(String json) {
        Source src = JSON.readValue(json, Source.class);
        if (src == null || src.marketUnits() == null || src.products() == null || src.delayDays() == null
                || src.delayDays().signum() < 0 || src.startAfterDays() < 0)
            throw new IllegalArgumentException("Datele de categorie sau setările de estimare sunt incomplete.");
        var first = month(src.firstMonth());
        var last = month(src.lastMonth());
        if (first.isAfter(last)) throw new IllegalArgumentException("Intervalul de luni al categoriei este invalid.");
        var link = src.marketLink();
        if (link != null && (link.fileId() == null || !link.fileId().matches("[A-Za-z0-9_-]+")
                || link.country() == null || !Set.of("RO", "HU", "BG").contains(link.country())))
            throw new IllegalArgumentException("Legătura către raportul Miki este invalidă.");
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
        for (var e : src.sheetMarketShare().entrySet()) {
            var m = month(e.getKey());
            if (m.isBefore(first) || m.isAfter(last) || e.getValue() == null)
                throw new IllegalArgumentException("Cotă de piață invalidă pentru " + e.getKey());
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
        return calculate(category, source, today, from, to, coverageStart, actuals, observations, shipments, null, Map.of());
    }

    static Report calculate(Category category, Source source, LocalDate today, YearMonth from, YearMonth to,
                            LocalDate coverageStart, Map<String, Map<LocalDate, Long>> actuals,
                            Map<String, Map<YearMonth, Observation>> observations,
                            Map<String, Map<YearMonth, List<Shipment>>> shipments, ForecastMarket market) {
        return calculate(category, source, today, from, to, coverageStart, actuals, observations, shipments, market, Map.of());
    }

    static Report calculate(Category category, Source source, LocalDate today, YearMonth from, YearMonth to,
                            LocalDate coverageStart, Map<String, Map<LocalDate, Long>> actuals,
                            Map<String, Map<YearMonth, Observation>> observations,
                            Map<String, Map<YearMonth, List<Shipment>>> shipments, ForecastMarket market,
                            Map<String, Set<YearMonth>> incompleteOwnMonths) {
        var products = new ArrayList<Product>();
        for (var p : source.products()) {
            String key = p.pnk() == null ? "" : p.pnk();
            products.add(product(source, p, today, from, to, coverageStart,
                    actuals.getOrDefault(key, Map.of()), observations.getOrDefault(key, Map.of()),
                    shipments.getOrDefault(key, Map.of()), market, incompleteOwnMonths.getOrDefault(key, Set.of())));
        }
        var months = new ArrayList<Month>();
        for (var m = from; !m.isAfter(to); m = m.plusMonths(1)) {
            String key = m.toString();
            months.add(new Month(key, source.marketUnits().get(key), stockTotalExact(products, months.size()),
                    source.sheetMarketShare().get(key)));
        }
        return new Report(category.group(), category.id(), category.title(), source.firstMonth(), source.lastMonth(),
                from.toString(), to.toString(), today.toString(), coverageStart == null ? null : coverageStart.toString(),
                months, products);
    }

    private static String stockTotalExact(List<Product> products, int monthIndex) {
        if (products.isEmpty()) return null;
        var total = ZERO;
        for (var product : products) {
            var balance = product.months().get(monthIndex).stockEom();
            if (balance == null) return null;
            total = total.add(balance);
        }
        return total.stripTrailingZeros().toPlainString();
    }

    private record Demand(BigDecimal units, String basis, ForecastFormula formula) {
        BigDecimal withSalesAdjustment(long adjustment) {
            return adjustSales(units, adjustment);
        }
    }
    private static final Demand UNKNOWN = new Demand(null, "unavailable", null);

    private static Product product(Source source, SourceProduct product, LocalDate today, YearMonth from, YearMonth to,
                                   LocalDate coverageStart, Map<LocalDate, Long> actuals,
                                   Map<YearMonth, Observation> observations, Map<YearMonth, List<Shipment>> shipments,
                                   ForecastMarket market, Set<YearMonth> incompleteOwnMonths) {
        var points = new ArrayList<Point>();
        var current = YearMonth.from(today);
        boolean hasPnk = product.pnk() != null && !product.pnk().isBlank();
        var estimator = market == null ? null : new StockSalesForecast(current, product.pnk(), market,
                historicalOwnSales(current, coverageStart, hasPnk, actuals, observations, incompleteOwnMonths));
        BigDecimal previousDemand = null;
        BigDecimal closing = null;
        BigDecimal prudentClosing = null;
        BigDecimal optimisticClosing = null;
        var previous = NO_OBSERVATION;
        for (var m = month(source.firstMonth()); !m.isAfter(to); m = m.plusMonths(1)) {
            String key = m.toString();
            var movement = product.months().getOrDefault(key, EMPTY);
            var obs = observations.getOrDefault(m, NO_OBSERVATION);
            boolean withinCoverage = coverageStart != null && !m.isAfter(current) && !m.atEndOfMonth().isBefore(coverageStart)
                    && hasPnk;
            Long actual = withinCoverage ? actuals.getOrDefault(m.atDay(1), 0L) : null;
            boolean fullHistory = withinCoverage && !coverageStart.isAfter(m.atDay(1));
            var effective = effectiveSales(actual, obs);
            boolean forecastMonth = estimator != null && !m.isBefore(current);
            boolean useRecentSales = obs.observedSales() != null || fullHistory && !incompleteOwnMonths.contains(m);
            var elapsed = useRecentSales ? elapsedSalesDays(source, m, today) : null;
            var own = forecastMonth ? estimator.project(m, effective, elapsed) : null;
            Demand baseDemand;
            if (obs.fixedMonthlySales() != null) {
                baseDemand = new Demand(BigDecimal.valueOf(obs.fixedMonthlySales()), "fixed", null);
            } else if (own != null) {
                baseDemand = new Demand(own.units(), own.basis(), null);
            } else {
                baseDemand = demand(source, m, today, effective,
                        fullHistory && (!forecastMonth || !incompleteOwnMonths.contains(m)),
                        obs.observedSales() != null, previousDemand);
            }
            // A completed month uses its finalized or corrected sales.
            Long forecastOverride = m.isBefore(current) ? null : obs.forecastOverride();
            var usedMonthlySales = forecastOverride == null ? baseDemand.withSalesAdjustment(obs.salesAdjustment())
                    : BigDecimal.valueOf(forecastOverride);
            var salesBasis = forecastOverride == null ? baseDemand.basis() : "manual_forecast";
            var forecast = forecastMonth ? estimator.range(m, usedMonthlySales,
                    m.equals(current) ? adjustSales(effective, obs.salesAdjustment()) : null,
                    salesBasis, forecastOverride != null || obs.fixedMonthlySales() != null) : null;
            previousDemand = usedMonthlySales;

            // A physical stock observation for the first of a month is also the preceding month's closing balance.
            var physicalOpening = m.isAfter(current) ? null : movement.openingStock();
            if (previous.closingAdjustment() != null) physicalOpening = null; // Carry the edited closing across this boundary.
            else if (previous.observedClosingStock() != null) physicalOpening = BigDecimal.valueOf(previous.observedClosingStock());
            BigDecimal opening = physicalOpening != null ? physicalOpening : closing;
            BigDecimal sheetImports = zero(movement.imports());
            var plan = obs.importPlan();
            var adjustment = obs.stockOffset();
            BigDecimal baseImports = plan.effective(sheetImports);
            var monthlyShipments = shipments.getOrDefault(m, List.of());
            BigDecimal imports = monthlyShipments.stream().map(Shipment::quantity).reduce(baseImports, BigDecimal::add);
            BigDecimal sheetOffset = zero(movement.offset());
            BigDecimal offset = adjustment.effective(sheetOffset);
            BigDecimal withdrawals = zero(movement.withdrawals());
            BigDecimal movements = imports.add(withdrawals).add(offset);
            BigDecimal calculated = calculateClosing(opening, movements, usedMonthlySales);
            var next = m.plusMonths(1);
            var nextOpening = next.isAfter(current) ? null : product.months().getOrDefault(next.toString(), EMPTY).openingStock();
            closing = calculated;
            String basis = calculated == null ? "unavailable" : "estimated";
            if (nextOpening != null) {
                closing = nextOpening;
                basis = "sheet";
            }
            if (obs.observedClosingStock() != null) {
                closing = BigDecimal.valueOf(obs.observedClosingStock());
                basis = "employee";
            }
            if (obs.closingAdjustment() != null) {
                closing = obs.closingAdjustment().apply(opening, movements, stockDemand(usedMonthlySales, effective));
                basis = "adjusted";
            }
            if (!forecastMonth || nextOpening != null || obs.observedClosingStock() != null && obs.closingAdjustment() == null) {
                prudentClosing = closing;
                optimisticClosing = closing;
            } else {
                var prudentOpening = physicalOpening != null ? physicalOpening : prudentClosing;
                var optimisticOpening = physicalOpening != null ? physicalOpening : optimisticClosing;
                prudentClosing = scenarioClosing(obs, prudentOpening, movements, forecast.highDemand(), effective);
                optimisticClosing = scenarioClosing(obs, optimisticOpening, movements, forecast.lower(), effective);
            }
            previous = obs;
            if (!m.isBefore(from)) {
                points.add(new Point(key, actual, m.isBefore(current) ? null : usedMonthlySales, movement.manualSales(),
                        salesBasis, imports, withdrawals, offset,
                        physicalOpening, calculated, closing, basis, obs.observedSales(), obs.observedClosingStock(),
                        obs.revision(), obs.observedBy(), obs.observedAt(),
                        obs.salesMeasuredOn() == null ? null : obs.salesMeasuredOn().toString(), effective,
                        sheetImports, plan.units(), plan.author(), plan.timestamp(), baseImports, monthlyShipments,
                        sheetOffset, adjustment.units(), adjustment.author(), adjustment.timestamp(),
                        obs.fixedMonthlySales(), obs.salesAdjustment(), usedMonthlySales, baseDemand.units(),
                        obs.closingAdjustment(), opening, baseDemand.formula(), forecastOverride, forecast,
                        forecastMonth ? prudentClosing : null, forecastMonth ? optimisticClosing : null));
            }
        }
        return new Product(product.name(), product.company(), product.pnk(), product.withdrawn(), points);
    }

    private static BigDecimal scenarioClosing(Observation obs, BigDecimal opening, BigDecimal movements,
                                              BigDecimal demand, BigDecimal effective) {
        return obs.closingAdjustment() == null ? calculateClosing(opening, movements, demand)
                : obs.closingAdjustment().apply(opening, movements, stockDemand(demand, effective));
    }

    private static BigDecimal calculateClosing(BigDecimal opening, BigDecimal movements, BigDecimal demand) {
        return opening == null || demand == null ? null : opening.add(movements).subtract(demand);
    }

    private static Map<YearMonth, BigDecimal> historicalOwnSales(YearMonth current, LocalDate coverageStart,
                                                                boolean hasPnk, Map<LocalDate, Long> actuals,
                                                                Map<YearMonth, Observation> observations,
                                                                Set<YearMonth> incompleteOwnMonths) {
        var sales = new HashMap<YearMonth, BigDecimal>();
        // A counterpart from the preceding year is needed even for the oldest calibration month.
        var first = current.minusMonths(24);
        boolean hasHistory = actuals.keySet().stream().anyMatch(date -> date.isBefore(first.atDay(1)))
                || observations.entrySet().stream().anyMatch(e -> e.getKey().isBefore(first)
                && hasVerifiedSales(e.getValue()));
        for (var m = first; m.isBefore(current); m = m.plusMonths(1)) {
            var obs = observations.getOrDefault(m, NO_OBSERVATION);
            hasHistory |= actuals.containsKey(m.atDay(1)) || hasVerifiedSales(obs);
            boolean covered = hasPnk && coverageStart != null && !m.atEndOfMonth().isBefore(coverageStart);
            boolean complete = covered && !incompleteOwnMonths.contains(m);
            Long actual = complete ? actuals.getOrDefault(m.atDay(1), 0L) : null;
            BigDecimal known = null;
            if (obs.fixedMonthlySales() != null) known = BigDecimal.valueOf(obs.fixedMonthlySales());
            else if (obs.observedSales() != null) {
                known = complete ? effectiveSales(actual, obs) : BigDecimal.valueOf(obs.observedSales());
            } else if (hasHistory && complete && !coverageStart.isAfter(m.atDay(1))) {
                known = BigDecimal.valueOf(actual);
            }
            if (known != null) sales.put(m, adjustSales(known, obs.salesAdjustment()).max(ZERO));
        }
        return sales;
    }

    private static boolean hasVerifiedSales(Observation obs) {
        return obs.observedSales() != null || obs.fixedMonthlySales() != null;
    }

    private static BigDecimal adjustSales(BigDecimal units, long adjustment) {
        return units == null || adjustment == 0 ? units : units.add(BigDecimal.valueOf(adjustment)).max(ZERO);
    }

    // A verified closing can exist before a full-month estimate is available. Track known sales in the meantime.
    private static BigDecimal stockDemand(BigDecimal usedMonthlySales, BigDecimal effectiveSales) {
        return usedMonthlySales != null ? usedMonthlySales : effectiveSales;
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
            return new Demand(effective, hasObservation ? "observed" : "finalized", null);
        }
        var elapsed = elapsedSalesDays(src, period, today);
        if (elapsed != null && (hasObservation || fullHistory) && effective != null) {
            return new ForecastFormula(effective, BigDecimal.valueOf(period.lengthOfMonth()), elapsed, null)
                    .demand("prorated", MathContext.UNLIMITED);
        }
        var priorMarket = src.marketUnits().get(period.minusMonths(1).toString());
        var market = src.marketUnits().get(period.toString());
        if (previous == null || priorMarket == null || priorMarket.signum() == 0 || market == null) return UNKNOWN;
        var minimum = period.equals(current) ? effective : null;
        return new ForecastFormula(previous, market, priorMarket, minimum).demand("market_trend", MathContext.DECIMAL128);
    }

    private static BigDecimal elapsedSalesDays(Source source, YearMonth period, LocalDate today) {
        if (!period.equals(YearMonth.from(today)) || today.isBefore(period.atDay(1).plusDays(source.startAfterDays()))) return null;
        var elapsed = BigDecimal.valueOf(today.getDayOfMonth() - 1L).subtract(source.delayDays()).setScale(0, RoundingMode.FLOOR);
        return elapsed.signum() > 0 ? elapsed : null;
    }

    private static BigDecimal zero(BigDecimal value) { return value == null ? ZERO : value; }
}
