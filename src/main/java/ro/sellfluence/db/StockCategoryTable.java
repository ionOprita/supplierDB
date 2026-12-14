package ro.sellfluence.db;

import ch.claudio.db.DB;
import com.fasterxml.jackson.annotation.JsonProperty;
import ro.sellfluence.db.StockCategoryReport.Category;
import ro.sellfluence.db.StockCategoryReport.ClosingAdjustment;
import ro.sellfluence.db.StockCategoryReport.ForecastMarket;
import ro.sellfluence.db.StockCategoryReport.MarketLink;
import ro.sellfluence.db.StockCategoryReport.Observation;
import ro.sellfluence.db.StockCategoryReport.QuantityOverride;
import ro.sellfluence.db.StockCategoryReport.Report;
import ro.sellfluence.db.StockCategoryReport.Shipment;
import ro.sellfluence.db.StockCategoryReport.Source;
import ro.sellfluence.db.StockCategoryReport.SourceProduct;
import ro.sellfluence.db.StockCategoryReport.TransportSettings;
import ro.sellfluence.googleapi.StockCategoryMarketShares;
import ro.sellfluence.googleapi.StockTransportSettings;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public final class StockCategoryTable {
    private static final ZoneId REPORT_ZONE = ZoneId.of("Europe/Bucharest");
    private final DB db;
    public StockCategoryTable(DB db) { this.db = db; }

    public static final class NotFound extends RuntimeException {}
    public static final class Conflict extends RuntimeException {}

    public record SalesCorrection(String pnk, String month, Long revision, String operation, Long quantity) {}
    public record SalesForecast(String pnk, String month, Long revision, @JsonProperty(required = true) Long quantity) {}
    public record ClosingStockEdit(String pnk, String month, Long revision,
                                   @JsonProperty(required = true) String expectedStock,
                                   @JsonProperty(required = true) Long quantity) {}
    public record ImportPlan(String pnk, String month, Long revision,
                             @JsonProperty(required = true) Long plannedImports) {}
    public record ShipmentRequest(String pnk, String month, Long quantity, UUID requestId, String reference,
                                  UUID importId, Long revision) {
        public ShipmentRequest(String pnk, String month, Long quantity, UUID requestId, String reference) {
            this(pnk, month, quantity, requestId, reference, null, null);
        }
        public ShipmentRequest { reference = reference == null || reference.isBlank() ? null : reference.strip(); }
    }
    public record ShipmentResult(UUID id, String reference) {}

    public List<Category> list() throws SQLException { return db.readTX(StockCategoryTable::list); }

    private record CentralizerInputs(List<Report> reports, Map<UUID, StockDepletionForecast.DeliveryWindow> deliveries,
                                     Map<String, Boolean> selling, String workbook, TransportSettings settings) {}

    public StockCentralizer.Overview centralizer(String group) throws SQLException {
        var today = LocalDate.now(REPORT_ZONE);
        var data = db.readTX(c -> {
            var categories = loadCategories(c, group, null);
            if (categories.isEmpty()) return new CentralizerInputs(List.of(), Map.of(), Map.of(), null, TransportSettings.EMPTY);
            var last = categories.stream().map(cat -> StockCategoryReport.month(cat.source().lastMonth()))
                    .max(YearMonth::compareTo).orElseThrow();
            var inputs = readInputs(c, group, categories, today, last);
            var reports = new ArrayList<Report>();
            String workbook = null;
            TransportSettings settings = null;
            for (var category : categories) {
                var source = category.source();
                if (workbook == null || workbook.isBlank()) workbook = source.spreadsheetId();
                if (settings == null) settings = source.transportSettings();
                reports.add(inputs.calculate(category, today, StockCategoryReport.month(source.firstMonth()),
                        StockCategoryReport.month(source.lastMonth())));
            }
            return new CentralizerInputs(reports, StockCentralizer.deliveryWindows(c, group, today),
                    StockCentralizer.continuingProducts(c, group), workbook, settings);
        });
        var settings = data.settings() == null ? StockTransportSettings.get(data.workbook()) : data.settings();
        return StockCentralizer.summarize(today, data.reports(), data.deliveries(), data.selling(), settings);
    }

    public Report report(String group, int id, String from, String to) throws SQLException {
        var result = db.readTX(c -> readReport(c, group, id, from, to, LocalDate.now(REPORT_ZONE)));
        if (result.legacyWorkbook() == null || result.legacyWorkbook().isBlank()) return result.report();
        return result.report().withSheetMarketShares(StockCategoryMarketShares.get(result.legacyWorkbook(), id));
    }

    record ProfitStockReports(List<Report> reports, Set<String> unknownCurrentSales) {}

    static ProfitStockReports readProfitStockReports(Connection c, String group, Set<String> pnks, LocalDate today)
            throws SQLException {
        var current = YearMonth.from(today);
        var categories = new ArrayList<Loaded>();
        for (var loaded : loadCategories(c, group, null)) {
            var source = loaded.source();
            if (current.isBefore(StockCategoryReport.month(source.firstMonth()))
                    || current.isAfter(StockCategoryReport.month(source.lastMonth()))) continue;
            var selected = source.products().stream()
                    .filter(product -> !product.withdrawn() && product.pnk() != null && pnks.contains(product.pnk())).toList();
            if (selected.isEmpty()) continue;
            var subset = new Source(source.spreadsheetId(), source.firstMonth(), source.lastMonth(),
                    source.startAfterDays(), source.delayDays(), source.marketUnits(), selected, source.sheetMarketShare(),
                    source.transportSettings());
            categories.add(new Loaded(loaded.header(), subset, loaded.missingShareField()));
        }
        if (categories.isEmpty()) return new ProfitStockReports(List.of(), Set.of());
        var last = categories.stream().map(cat -> StockCategoryReport.month(cat.source().lastMonth()))
                .max(YearMonth::compareTo).orElseThrow();
        var inputs = readInputs(c, group, categories, today, last, true);
        var reports = categories.stream().map(category -> inputs.calculate(category, today,
                StockCategoryReport.month(category.source().firstMonth()),
                StockCategoryReport.month(category.source().lastMonth()))).toList();
        return new ProfitStockReports(reports, inputs.unknownCurrentSales());
    }

    public long correctSales(String group, int id, SalesCorrection body, String actor) throws SQLException {
        return write(c -> correctSales(c, group, id, body, actor, LocalDate.now(REPORT_ZONE)));
    }

    public long setSalesForecast(String group, int id, SalesForecast body, String actor) throws SQLException {
        if (body == null || (body.quantity() != null && body.quantity() < 0))
            throw new IllegalArgumentException("Estimarea trebuie să fie un număr întreg pozitiv sau zero.");
        return write(c -> {
            var month = editableMonth(c, group, id, body.month(), body.pnk(), body.revision(), actor).month();
            if (month.isBefore(YearMonth.now(REPORT_ZONE)))
                throw new IllegalArgumentException("Poți modifica estimarea pentru luna curentă și lunile viitoare.");
            return saveMonthlyPlan(c, group, id, body.pnk(), month, body.revision(), body.quantity(), actor,
                    "forecast_override", "forecast");
        });
    }

    public long editClosingStock(String group, int id, ClosingStockEdit body, String actor) throws SQLException {
        return write(c -> editClosingStock(c, group, id, body, actor, LocalDate.now(REPORT_ZONE)));
    }

    public long planImports(String group, int id, ImportPlan body, String actor) throws SQLException {
        return write(c -> {
            c.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            StockImportReferences.lock(c, group);
            return planImports(c, group, id, body, actor, LocalDate.now(REPORT_ZONE));
        });
    }

    public StockCategoryShipments shipments() { return new StockCategoryShipments(db); }

    public ShipmentResult createShipment(String group, int id, ShipmentRequest input, String actor) throws SQLException {
        return shipments().create(group, id, input, actor);
    }

    private long write(DB.TxFunction<Long> action) throws SQLException {
        try {
            return db.writeTX(action);
        } catch (SQLException ex) {
            if ("40001".equals(ex.getSQLState()) || "23505".equals(ex.getSQLState())) throw new Conflict();
            throw ex;
        }
    }

    static List<Category> list(Connection c) throws SQLException {
        var result = new ArrayList<Category>();
        try (var s = c.prepareStatement("""
                SELECT vendor_group, sheet_id, title, position
                FROM stock_category ORDER BY vendor_group, position, sheet_id
                """); var r = s.executeQuery()) {
            while (r.next()) result.add(header(r));
        }
        return result;
    }

    private record Loaded(Category header, Source source, boolean missingShareField) {}
    private record LoadedReport(Report report, String legacyWorkbook) {}

    private static Category header(ResultSet r) throws SQLException {
        return new Category(r.getString("vendor_group"), r.getInt("sheet_id"), r.getString("title"), r.getInt("position"));
    }

    private static Loaded load(Connection c, String group, int id) throws SQLException {
        var result = loadCategories(c, group, id);
        if (result.isEmpty()) throw new NotFound();
        return result.getFirst();
    }

    private static List<Loaded> loadCategories(Connection c, String group, Integer id) throws SQLException {
        var result = new ArrayList<Loaded>();
        try (var s = c.prepareStatement("""
                SELECT vendor_group, sheet_id, title, position, source::text,
                       (source->>'sheetMarketShare') IS NULL AS missing_share_field
                FROM stock_category WHERE vendor_group = ?
                """ + (id == null ? " ORDER BY position, sheet_id" : " AND sheet_id = ?"))) {
            s.setString(1, group);
            if (id != null) s.setInt(2, id);
            try (var r = s.executeQuery()) {
                while (r.next()) result.add(new Loaded(header(r), StockCategoryReport.parseSource(r.getString("source")),
                        r.getBoolean("missing_share_field")));
            }
        }
        return result;
    }

    private static LoadedReport readReport(Connection c, String group, int id, String fromText, String toText, LocalDate today)
            throws SQLException {
        var loaded = load(c, group, id);
        var source = loaded.source();
        var first = StockCategoryReport.month(source.firstMonth());
        var last = StockCategoryReport.month(source.lastMonth());
        var current = YearMonth.from(today);
        var from = fromText == null ? limit(current.minusMonths(3), first, last) : StockCategoryReport.month(fromText);
        var to = toText == null ? limit((fromText == null ? current : from).plusMonths(6), first, last)
                : StockCategoryReport.month(toText);
        if (from.isBefore(first) || to.isAfter(last) || to.isBefore(from))
            throw new IllegalArgumentException("Intervalul ales trebuie să se afle între " + first + " și " + last + ".");

        var report = readInputs(c, group, List.of(loaded), today, to).calculate(loaded, today, from, to);
        return new LoadedReport(report, loaded.missingShareField() && to.isAfter(current) ? source.spreadsheetId() : null);
    }

    private static final class CategoryInputs {
        final Map<String, Map<YearMonth, Observation>> observations = new HashMap<>();
        final Map<String, Map<YearMonth, List<Shipment>>> shipments = new HashMap<>();
        ForecastMarket market = ForecastMarket.EMPTY;
    }

    private record ReportInputs(LocalDate coverage, StockCategorySales.MonthlySales sales,
                                Map<Integer, CategoryInputs> categories, boolean forProfitStock) {
        Set<String> unknownCurrentSales() { return sales.unknownCurrentQuantities(); }

        Report calculate(Loaded category, LocalDate today, YearMonth from, YearMonth to) {
            var data = categories.get(category.header().id());
            if (forProfitStock) {
                return StockCategoryReport.calculate(category.header(), category.source(), today, from, to, coverage,
                        sales.units(), data.observations, data.shipments);
            }
            return StockCategoryReport.calculate(category.header(), category.source(), today, from, to, coverage,
                    sales.units(), data.observations, data.shipments, data.market, sales.incompleteMonths());
        }
    }

    private static ReportInputs readInputs(Connection c, String group, List<Loaded> categories, LocalDate today,
                                           YearMonth to) throws SQLException {
        return readInputs(c, group, categories, today, to, false);
    }

    private static ReportInputs readInputs(Connection c, String group, List<Loaded> categories, LocalDate today,
                                           YearMonth to, boolean forProfitStock) throws SQLException {
        var first = categories.stream().map(cat -> StockCategoryReport.month(cat.source().firstMonth()))
                .min(YearMonth::compareTo).orElseThrow();
        var pnks = categories.stream().flatMap(cat -> cat.source().products().stream()).map(SourceProduct::pnk)
                .filter(p -> p != null && !p.isBlank()).distinct().toList();
        var coverage = StockCategorySales.firstOrderDate(c, group);
        var current = YearMonth.from(today);
        var salesEnd = to.isBefore(current) ? to : current;
        // The forecast tests its seasonal baseline over twelve closed months and needs their prior-year counterparts.
        var lookback = current.minusMonths(24);
        var salesStart = !forProfitStock && lookback.isBefore(first) ? lookback : first;
        var sales = coverage == null || salesEnd.isBefore(salesStart) ? new StockCategorySales.MonthlySales(Map.of(), Set.of())
                : StockCategorySales.monthly(c, group, pnks, salesStart.atDay(1), salesEnd.atDay(1), forProfitStock ? today : null);
        var inputs = new HashMap<Integer, CategoryInputs>();
        categories.forEach(cat -> inputs.put(cat.header().id(), new CategoryInputs()));
        var ids = c.createArrayOf("integer", inputs.keySet().toArray(Integer[]::new));
        try {
            loadObservations(c, group, ids, to, inputs, forProfitStock ? today : null);
            loadShipments(c, group, ids, first, to, inputs);
        } finally {
            ids.free();
        }
        if (!forProfitStock) loadMarketSignals(c, categories, pnks, current, inputs);
        return new ReportInputs(coverage, sales, inputs, forProfitStock);
    }

    private static void loadMarketSignals(Connection c, List<Loaded> categories, List<String> pnks, YearMonth current,
                                          Map<Integer, CategoryInputs> inputs) throws SQLException {
        var links = new HashMap<Integer, MarketLink>();
        for (var category : categories) {
            var source = category.source();
            var header = category.header();
            var link = source.marketLink() == null
                    ? StockCategoryMarketLinks.verified(source.spreadsheetId(), header.id(), header.title()) : source.marketLink();
            if (link != null) links.put(header.id(), link);
        }
        var market = StockCategoryMarket.load(c, links.values(),
                pnks.stream().map(pnk -> pnk.toUpperCase(Locale.ROOT)).distinct().toList(), current);
        links.forEach((id, link) -> inputs.get(id).market = market.getOrDefault(link, ForecastMarket.EMPTY));
    }

    private static void loadObservations(Connection c, String group, java.sql.Array ids, YearMonth to,
                                         Map<Integer, CategoryInputs> inputs, LocalDate salesThrough) throws SQLException {
        try (var s = c.prepareStatement("""
                SELECT pnk, month, observed_sales, observed_closing_stock, revision, observed_by, observed_at,
                       sales_measured_on, db_sales_at_measurement, planned_imports, planned_by, planned_at,
                       offset_override, offset_by, offset_at, fixed_monthly_sales, sales_adjustment,
                       closing_target, closing_base_opening, closing_base_movements, closing_base_demand, forecast_override, sheet_id
                FROM stock_category_observation WHERE vendor_group = ? AND sheet_id = ANY(?) AND month <= ?
                """)) {
            s.setString(1, group);
            s.setArray(2, ids);
            s.setObject(3, to.atDay(1));
            try (var r = s.executeQuery()) {
                while (r.next()) {
                    var observer = r.getString("observed_by");
                    var observedAt = observer == null ? null : r.getTimestamp("observed_at").toInstant().toString();
                    var measuredOn = r.getObject("sales_measured_on", LocalDate.class);
                    boolean futureMeasurement = salesThrough != null && measuredOn != null && measuredOn.isAfter(salesThrough);
                    var measurement = new Observation(futureMeasurement ? null : r.getObject("observed_sales", Long.class),
                            r.getObject("observed_closing_stock", Long.class), r.getLong("revision"), observer, observedAt,
                            futureMeasurement ? null : measuredOn,
                            futureMeasurement ? null : r.getObject("db_sales_at_measurement", Long.class),
                            readQuantity(r, "planned_imports", "planned_by", "planned_at"),
                            readQuantity(r, "offset_override", "offset_by", "offset_at"),
                            r.getObject("fixed_monthly_sales", Long.class), r.getLong("sales_adjustment"),
                            readClosingAdjustment(r), r.getObject("forecast_override", Long.class));
                    inputs.get(r.getInt("sheet_id")).observations.computeIfAbsent(r.getString("pnk"), _ -> new HashMap<>())
                            .put(YearMonth.from(r.getObject(2, LocalDate.class)), measurement);
                }
            }
        }
    }

    private static void loadShipments(Connection c, String group, java.sql.Array ids, YearMonth first, YearMonth last,
                                      Map<Integer, CategoryInputs> inputs) throws SQLException {
        try (var s = c.prepareStatement("""
                SELECT scope.sheet_id, scope.month, line.pnk, i.id, i.revision,
                       coalesce(nullif(btrim(i.fields->>'reference'),''), nullif(btrim(i.fields->>'title'),''), 'Import') AS title,
                       coalesce(sum(line.quantity), 0) AS quantity
                FROM stock_category_receipt_scope scope
                JOIN stock_import i ON i.id=scope.import_id AND i.vendor_group=scope.vendor_group
                JOIN stock_import_line line ON line.import_id=i.id AND line.pnk=scope.pnk
                WHERE scope.vendor_group=? AND scope.sheet_id=ANY(?) AND i.deleted_at IS NULL
                    AND scope.month BETWEEN ? AND ?
                GROUP BY scope.sheet_id,scope.month,line.pnk,i.id ORDER BY i.register_position,i.id
                """)) {
            s.setString(1, group);
            s.setArray(2, ids);
            s.setObject(3, first.atDay(1));
            s.setObject(4, last.atDay(1));
            try (var r = s.executeQuery()) {
                while (r.next()) {
                    var month = YearMonth.from(r.getObject("month", LocalDate.class));
                    inputs.get(r.getInt("sheet_id")).shipments.computeIfAbsent(r.getString("pnk"), _ -> new HashMap<>())
                            .computeIfAbsent(month, _ -> new ArrayList<>())
                            .add(new Shipment(r.getObject("id", UUID.class), r.getString("title"), r.getBigDecimal("quantity"), r.getLong("revision")));
                }
            }
        }
    }

    private static YearMonth limit(YearMonth value, YearMonth first, YearMonth last) {
        if (value.isBefore(first)) return first;
        return value.isAfter(last) ? last : value;
    }

    record EditableMonth(YearMonth month, SourceProduct product) {
        boolean hasSheetImportBase() {
            var movement = product.months().get(month.toString());
            return movement != null && movement.imports() != null && movement.imports().signum() != 0;
        }
    }

    private static EditableMonth editableMonth(Connection c, String group, int id, String month, String pnk,
                                              Long revision, String actor) throws SQLException {
        requireEditIdentity(pnk, revision, actor);
        return productMonth(c, group, id, month, pnk);
    }

    static EditableMonth productMonth(Connection c, String group, int id, String month, String pnk) throws SQLException {
        if (pnk == null || pnk.isBlank()) throw new IllegalArgumentException("Lipsește produsul.");
        var m = StockCategoryReport.month(month);
        var loaded = load(c, group, id);
        var product = loaded.source().products().stream().filter(p -> pnk.equals(p.pnk())).findFirst()
                .orElseThrow(NotFound::new);
        if (m.isBefore(StockCategoryReport.month(loaded.source().firstMonth()))
                || m.isAfter(StockCategoryReport.month(loaded.source().lastMonth())))
            throw new IllegalArgumentException("Luna este în afara intervalului de categorie.");
        return new EditableMonth(m, product);
    }

    private static void requireEditIdentity(String pnk, Long revision, String actor) {
        if (actor == null || actor.isBlank() || pnk == null || pnk.isBlank() || revision == null || revision < 0)
            throw new IllegalArgumentException("Lipsesc produsul, revizia sau angajatul.");
    }

    private static long editClosingStock(Connection c, String group, int id, ClosingStockEdit input, String actor,
                                         LocalDate today) throws SQLException {
        if (input == null) throw new IllegalArgumentException("Lipsește ajustarea stocului final.");
        requireEditIdentity(input.pnk(), input.revision(), actor);
        var m = StockCategoryReport.month(input.month());
        var expected = parseExpectedStock(input.expectedStock());
        if (input.quantity() != null && expected == null)
            throw new IllegalArgumentException("Poți modifica doar un stoc final cunoscut.");

        var report = readReport(c, group, id, input.month(), input.month(), today).report();
        var point = report.products().stream().filter(p -> input.pnk().equals(p.pnk()))
                .findFirst().orElseThrow(NotFound::new).months().getFirst();
        // New shipments, sales and preceding months can change this balance without changing its row revision.
        BigDecimal current = point.stockEom();
        boolean sameStock = current == null ? expected == null : expected != null && current.compareTo(expected) == 0;
        if (point.observationRevision() != input.revision() || !sameStock) throw new Conflict();
        if (input.quantity() == null && point.closingAdjustment() == null)
            throw new IllegalArgumentException("Acest stoc final nu are o ajustare de anulat.");
        var saved = input.quantity() == null ? null : point.closingAdjustmentFor(input.quantity());
        try (var s = c.prepareStatement("""
                INSERT INTO stock_category_observation
                    (vendor_group, sheet_id, pnk, month, closing_target, closing_base_opening, closing_base_movements,
                     closing_base_demand, closing_adjusted_by, closing_adjusted_at, revision)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, CURRENT_TIMESTAMP, 1)
                ON CONFLICT (vendor_group, sheet_id, pnk, month) DO UPDATE SET
                    closing_target = EXCLUDED.closing_target, closing_base_opening = EXCLUDED.closing_base_opening,
                    closing_base_movements = EXCLUDED.closing_base_movements, closing_base_demand = EXCLUDED.closing_base_demand,
                    closing_adjusted_by = EXCLUDED.closing_adjusted_by, closing_adjusted_at = EXCLUDED.closing_adjusted_at,
                    revision = stock_category_observation.revision + 1
                WHERE stock_category_observation.revision = ?
                RETURNING revision
                """)) {
            s.setString(1, group);
            s.setInt(2, id);
            s.setString(3, input.pnk());
            s.setObject(4, m.atDay(1));
            s.setObject(5, input.quantity(), java.sql.Types.BIGINT);
            s.setBigDecimal(6, saved == null ? null : saved.opening());
            s.setBigDecimal(7, saved == null ? null : saved.movements());
            s.setBigDecimal(8, saved == null ? null : saved.demand());
            s.setString(9, actor);
            s.setLong(10, input.revision());
            return updatedRevision(s);
        }
    }

    private static BigDecimal parseExpectedStock(String expected) {
        if (expected == null) return null;
        try {
            return new BigDecimal(expected);
        } catch (NumberFormatException invalid) {
            throw new IllegalArgumentException("Stocul afișat nu are un format numeric valid.", invalid);
        }
    }

    private static ClosingAdjustment readClosingAdjustment(ResultSet row) throws SQLException {
        var target = row.getObject("closing_target", Long.class);
        return target == null ? null : new ClosingAdjustment(target, row.getBigDecimal("closing_base_opening"),
                row.getBigDecimal("closing_base_movements"), row.getBigDecimal("closing_base_demand"));
    }

    private static long planImports(Connection c, String group, int id, ImportPlan input, String actor,
                                    LocalDate today) throws SQLException {
        if (input == null) throw new IllegalArgumentException("Lipsește planul de import.");
        var selected = editableMonth(c, group, id, input.month(), input.pnk(), input.revision(), actor);
        var m = selected.month();
        if (m.isBefore(YearMonth.from(today)) && !selected.hasSheetImportBase()
                && !hasSavedImportBase(c, group, id, m, input))
            throw new IllegalArgumentException("Într-o lună încheiată poți modifica doar o bază de import existentă.");
        if (input.plannedImports() != null && input.plannedImports() < 0)
            throw new IllegalArgumentException("Cantitatea planificată trebuie să fie un număr întreg pozitiv sau zero.");
        var movement = selected.product().months().get(m.toString());
        BigDecimal effective = input.plannedImports() == null
                ? (movement == null ? null : movement.imports()) : BigDecimal.valueOf(input.plannedImports());
        if (effective != null && effective.signum() > 0
                && StockCategoryShipments.sheetQuantity(c, group, id, m, input.pnk()).signum() <= 0)
            StockCategoryShipments.requireFreeSlot(c, group, id, m, input.pnk());
        return saveMonthlyPlan(c, group, id, input.pnk(), m, input.revision(), input.plannedImports(), actor,
                "planned_imports", "planned");
    }

    private static boolean hasSavedImportBase(Connection c, String group, int id, YearMonth month, ImportPlan input)
            throws SQLException {
        try (var s = c.prepareStatement("""
                SELECT revision, planned_imports IS NOT NULL FROM stock_category_observation
                WHERE vendor_group = ? AND sheet_id = ? AND pnk = ? AND month = ?
                """)) {
            s.setString(1, group);
            s.setInt(2, id);
            s.setString(3, input.pnk());
            s.setObject(4, month.atDay(1));
            try (var r = s.executeQuery()) {
                boolean found = r.next();
                long revision = found ? r.getLong(1) : 0L;
                if (revision != input.revision()) throw new Conflict();
                return found && r.getBoolean(2);
            }
        }
    }

    private static long saveMonthlyPlan(Connection c, String group, int id, String pnk, YearMonth month, long revision,
                                        Long quantity, String actor, String column, String auditPrefix) throws SQLException {
        boolean isNew = revision == 0;
        String sql = (isNew ? """
                INSERT INTO stock_category_observation
                    (%1$s, %2$s_by, %2$s_at, vendor_group, sheet_id, pnk, month, revision)
                VALUES (?, ?, CURRENT_TIMESTAMP, ?, ?, ?, ?, 1)
                ON CONFLICT DO NOTHING RETURNING revision
                """ : """
                UPDATE stock_category_observation
                SET %1$s = ?, %2$s_by = ?, %2$s_at = CURRENT_TIMESTAMP, revision = revision + 1
                WHERE vendor_group = ? AND sheet_id = ? AND pnk = ? AND month = ? AND revision = ?
                RETURNING revision
                """).formatted(column, auditPrefix);
        try (var s = c.prepareStatement(sql)) {
            s.setObject(1, quantity, java.sql.Types.BIGINT);
            s.setString(2, actor);
            s.setString(3, group);
            s.setInt(4, id);
            s.setString(5, pnk);
            s.setObject(6, month.atDay(1));
            if (!isNew) s.setLong(7, revision);
            return updatedRevision(s);
        }
    }

    private static long correctSales(Connection c, String group, int id, SalesCorrection input, String actor,
                                     LocalDate today) throws SQLException {
        if (input == null || input.operation() == null)
            throw new IllegalArgumentException("Alege o operație pentru corectarea vânzărilor.");
        var m = editableMonth(c, group, id, input.month(), input.pnk(), input.revision(), actor).month();
        if (m.isAfter(YearMonth.from(today)))
            throw new IllegalArgumentException("Poți corecta vânzările pentru luna curentă și lunile încheiate.");

        Long quantity = input.quantity();
        String change = switch (input.operation()) {
            case "set" -> {
                if (quantity == null || quantity < 0)
                    throw new IllegalArgumentException("Totalul vândut trebuie să fie un număr întreg pozitiv sau zero.");
                yield "fixed_monthly_sales = ?, sales_adjustment = 0";
            }
            case "adjust" -> {
                if (quantity == null || quantity == 0)
                    throw new IllegalArgumentException("Introdu un număr întreg diferit de zero pentru ajustare.");
                yield "sales_adjustment = sales_adjustment + ?";
            }
            case "clear" -> {
                if (quantity != null)
                    throw new IllegalArgumentException("Ștergerea corectărilor se trimite fără cantitate.");
                yield """
                        fixed_monthly_sales = NULL, sales_adjustment = 0, observed_sales = NULL,
                        sales_measured_on = NULL, db_sales_at_measurement = NULL
                        """;
            }
            default -> throw new IllegalArgumentException("Operație necunoscută pentru corectarea vânzărilor.");
        };
        boolean isNew = input.revision() == 0;
        String sql = isNew ? """
                INSERT INTO stock_category_observation (fixed_monthly_sales, sales_adjustment, sales_corrected_by,
                        sales_corrected_at, vendor_group, sheet_id, pnk, month, revision)
                VALUES (?, ?, ?, CURRENT_TIMESTAMP, ?, ?, ?, ?, 1)
                ON CONFLICT DO NOTHING RETURNING revision
                """ : """
                UPDATE stock_category_observation
                SET %s, sales_corrected_by = ?, sales_corrected_at = CURRENT_TIMESTAMP, revision = revision + 1
                WHERE vendor_group = ? AND sheet_id = ? AND pnk = ? AND month = ? AND revision = ?
                RETURNING revision
                """.formatted(change);
        try (var s = c.prepareStatement(sql)) {
            int i = 1;
            if (isNew) {
                s.setObject(i++, "set".equals(input.operation()) ? quantity : null, java.sql.Types.BIGINT);
                s.setLong(i++, "adjust".equals(input.operation()) ? quantity : 0L);
            } else if (quantity != null) {
                s.setLong(i++, quantity);
            }
            s.setString(i++, actor);
            s.setString(i++, group);
            s.setInt(i++, id);
            s.setString(i++, input.pnk());
            s.setObject(i++, m.atDay(1));
            if (!isNew) s.setLong(i, input.revision());
            return updatedRevision(s);
        } catch (SQLException e) {
            if ("22003".equals(e.getSQLState()))
                throw new IllegalArgumentException("Ajustarea depășește intervalul numeric acceptat.", e);
            if ("23514".equals(e.getSQLState()))
                throw new IllegalArgumentException("Ajustarea ar face totalul vândut negativ.", e);
            throw e;
        }
    }

    private static QuantityOverride readQuantity(ResultSet row, String units, String author, String timestamp) throws SQLException {
        var time = row.getTimestamp(timestamp);
        return new QuantityOverride(row.getObject(units, Long.class), row.getString(author),
                time == null ? null : time.toInstant().toString());
    }

    private static long updatedRevision(PreparedStatement s) throws SQLException {
        try (var r = s.executeQuery()) {
            if (!r.next()) throw new Conflict();
            return r.getLong(1);
        }
    }
}
