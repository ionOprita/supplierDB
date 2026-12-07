package ro.sellfluence.db;

import ch.claudio.db.DB;
import com.fasterxml.jackson.annotation.JsonProperty;
import ro.sellfluence.db.StockCategoryReport.Category;
import ro.sellfluence.db.StockCategoryReport.Observation;
import ro.sellfluence.db.StockCategoryReport.Report;
import ro.sellfluence.db.StockCategoryReport.Source;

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
import java.util.Map;

public final class StockCategoryTable {
    private static final ZoneId REPORT_ZONE = ZoneId.of("Europe/Bucharest");
    private final DB db;
    public StockCategoryTable(DB db) { this.db = db; }

    public static final class NotFound extends RuntimeException {}
    public static final class Conflict extends RuntimeException {}

    public record Measurement(String pnk, String month, Long revision,
                              @JsonProperty(required = true) Long observedSales,
                              @JsonProperty(required = true) Long observedClosingStock) {}

    public List<Category> list() throws SQLException { return db.readTX(StockCategoryTable::list); }
    public Report report(String group, int id, String from, String to) throws SQLException {
        return db.readTX(c -> report(c, group, id, from, to, LocalDate.now(REPORT_ZONE)));
    }
    public long measure(String group, int id, Measurement body, String actor) throws SQLException {
        try {
            return db.writeTX(c -> measure(c, group, id, body, actor, LocalDate.now(REPORT_ZONE)));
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

    private record Loaded(Category header, Source source) {}

    private static Category header(ResultSet r) throws SQLException {
        return new Category(r.getString("vendor_group"), r.getInt("sheet_id"), r.getString("title"), r.getInt("position"));
    }

    private static Loaded load(Connection c, String group, int id) throws SQLException {
        try (var s = c.prepareStatement("""
                SELECT vendor_group, sheet_id, title, position, source::text FROM stock_category
                WHERE vendor_group = ? AND sheet_id = ?
                """)) {
            s.setString(1, group);
            s.setInt(2, id);
            try (var r = s.executeQuery()) {
                if (!r.next()) throw new NotFound();
                return new Loaded(header(r), StockCategoryReport.parseSource(r.getString("source")));
            }
        }
    }

    static Report report(Connection c, String group, int id, String fromText, String toText, LocalDate today)
            throws SQLException {
        var loaded = load(c, group, id);
        var source = loaded.source();
        var first = StockCategoryReport.month(source.firstMonth());
        var last = StockCategoryReport.month(source.lastMonth());
        var current = YearMonth.from(today);
        var anchor = limit(current, first, last);
        var from = fromText == null ? limit(anchor.minusMonths(1), first, last) : StockCategoryReport.month(fromText);
        var defaultEnd = (fromText == null ? anchor : from).plusMonths(2);
        var to = toText == null ? limit(defaultEnd, first, last) : StockCategoryReport.month(toText);
        if (from.isBefore(first) || to.isAfter(last) || to.isBefore(from))
            throw new IllegalArgumentException("Intervalul ales trebuie să se afle între " + first + " și " + last + ".");

        var pnks = source.products().stream().map(StockCategoryReport.SourceProduct::pnk)
                .filter(p -> p != null && !p.isBlank()).distinct().toList();
        var coverage = StockCategorySales.firstOrderDate(c, group);
        var salesEnd = to.isBefore(current) ? to : current;
        Map<String, Map<LocalDate, Long>> actuals = coverage == null || salesEnd.isBefore(first) ? Map.of() :
                StockCategorySales.monthly(c, group, pnks, first.atDay(1), salesEnd.atDay(1));
        var observations = new HashMap<String, Map<YearMonth, Observation>>();
        try (var s = c.prepareStatement("""
                SELECT pnk, month, observed_sales, observed_closing_stock, revision, observed_by, observed_at,
                       sales_measured_on, db_sales_at_measurement
                FROM stock_category_observation WHERE vendor_group = ? AND sheet_id = ? AND month <= ?
                """)) {
            s.setString(1, group);
            s.setInt(2, id);
            s.setObject(3, to.atDay(1));
            try (var r = s.executeQuery()) {
                while (r.next()) {
                    var measurement = new Observation(r.getObject(3, Long.class), r.getObject(4, Long.class),
                            r.getLong(5), r.getString(6), r.getTimestamp(7).toInstant().toString(),
                            r.getObject(8, LocalDate.class), r.getObject(9, Long.class));
                    observations.computeIfAbsent(r.getString(1), _ -> new HashMap<>())
                            .put(YearMonth.from(r.getObject(2, LocalDate.class)), measurement);
                }
            }
        }
        return StockCategoryReport.calculate(loaded.header(), source, today, from, to, coverage, actuals, observations);
    }

    private static YearMonth limit(YearMonth value, YearMonth first, YearMonth last) {
        if (value.isBefore(first)) return first;
        return value.isAfter(last) ? last : value;
    }

    static long measure(Connection c, String group, int id, Measurement input, String actor, LocalDate today)
            throws SQLException {
        if (input == null || actor == null || actor.isBlank() || input.pnk() == null || input.pnk().isBlank()
                || input.revision() == null || input.revision() < 0)
            throw new IllegalArgumentException("Lipsesc produsul, revizia sau angajatul.");
        var m = StockCategoryReport.month(input.month());
        var loaded = load(c, group, id);
        if (loaded.source().products().stream().noneMatch(p -> input.pnk().equals(p.pnk()))) throw new NotFound();
        if (m.isBefore(StockCategoryReport.month(loaded.source().firstMonth()))
                || m.isAfter(StockCategoryReport.month(loaded.source().lastMonth())) || m.isAfter(YearMonth.from(today)))
            throw new IllegalArgumentException("Alege o lună din categorie care a început deja.");
        if (input.observedClosingStock() != null && today.isBefore(m.atEndOfMonth()))
            throw new IllegalArgumentException("Stocul măsurat la sfârșit de lună poate fi introdus începând cu ultima zi a lunii.");
        if ((input.observedSales() != null && input.observedSales() < 0)
                || (input.observedClosingStock() != null && input.observedClosingStock() < 0))
            throw new IllegalArgumentException("Valorile măsurate trebuie să fie numere întregi pozitive sau zero.");
        LocalDate measuredOn = null;
        Long baseline = null;
        if (input.observedSales() != null) {
            if (m.equals(YearMonth.from(today))) {
                measuredOn = today;
                baseline = StockCategorySales.monthly(c, group, List.of(input.pnk()), m.atDay(1), m.atDay(1))
                        .getOrDefault(input.pnk(), Map.of()).getOrDefault(m.atDay(1), 0L);
            } else {
                measuredOn = m.atEndOfMonth();
            }
        }
        // Retain a revision even on a clear. An older editor must not overwrite a later save-and-clear.
        boolean isNew = input.revision() == 0;
        String sql = isNew ? """
                INSERT INTO stock_category_observation
                    (sales_measured_on, db_sales_at_measurement, observed_sales, observed_closing_stock,
                     observed_by, vendor_group, sheet_id, pnk, month, revision)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 1) ON CONFLICT DO NOTHING RETURNING revision
                """ : """
                UPDATE stock_category_observation
                SET sales_measured_on = CASE WHEN observed_sales IS DISTINCT FROM ?::bigint
                                             THEN ?::date ELSE sales_measured_on END,
                    db_sales_at_measurement = CASE WHEN observed_sales IS DISTINCT FROM ?::bigint
                                                   THEN ?::bigint ELSE db_sales_at_measurement END,
                    observed_sales = ?, observed_closing_stock = ?, observed_by = ?,
                    observed_at = CURRENT_TIMESTAMP, revision = revision + 1
                WHERE vendor_group = ? AND sheet_id = ? AND pnk = ? AND month = ? AND revision = ?
                RETURNING revision
                """;
        try (PreparedStatement s = c.prepareStatement(sql)) {
            int i = 1;
            if (!isNew) s.setObject(i++, input.observedSales(), java.sql.Types.BIGINT);
            s.setObject(i++, measuredOn, java.sql.Types.DATE);
            if (!isNew) s.setObject(i++, input.observedSales(), java.sql.Types.BIGINT);
            s.setObject(i++, baseline, java.sql.Types.BIGINT);
            s.setObject(i++, input.observedSales(), java.sql.Types.BIGINT);
            s.setObject(i++, input.observedClosingStock(), java.sql.Types.BIGINT);
            s.setString(i++, actor);
            s.setString(i++, group);
            s.setInt(i++, id);
            s.setString(i++, input.pnk());
            s.setObject(i++, m.atDay(1));
            if (!isNew) s.setLong(i, input.revision());
            try (var r = s.executeQuery()) {
                if (!r.next()) throw new Conflict();
                return r.getLong(1);
            }
        }
    }
}
