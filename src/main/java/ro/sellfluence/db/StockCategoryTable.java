package ro.sellfluence.db;

import ch.claudio.db.DB;
import com.fasterxml.jackson.annotation.JsonProperty;
import ro.sellfluence.db.StockCategoryReport.Category;
import ro.sellfluence.db.StockCategoryReport.Observation;
import ro.sellfluence.db.StockCategoryReport.QuantityOverride;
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
    public record ImportPlan(String pnk, String month, Long revision,
                             @JsonProperty(required = true) Long plannedImports) {}
    public record Offset(String pnk, String month, Long revision,
                         @JsonProperty(required = true) Long offsetOverride) {}

    public List<Category> list() throws SQLException { return db.readTX(StockCategoryTable::list); }
    public Report report(String group, int id, String from, String to) throws SQLException {
        return db.readTX(c -> report(c, group, id, from, to, LocalDate.now(REPORT_ZONE)));
    }
    public long measure(String group, int id, Measurement body, String actor) throws SQLException {
        return write(c -> measure(c, group, id, body, actor, LocalDate.now(REPORT_ZONE)));
    }

    public long planImports(String group, int id, ImportPlan body, String actor) throws SQLException {
        return write(c -> planImports(c, group, id, body, actor, LocalDate.now(REPORT_ZONE)));
    }

    public long adjustOffset(String group, int id, Offset body, String actor) throws SQLException {
        return write(c -> adjustOffset(c, group, id, body, actor, LocalDate.now(REPORT_ZONE)));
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
        var from = fromText == null ? anchor : StockCategoryReport.month(fromText);
        var to = toText == null ? limit(from.plusMonths(6), first, last) : StockCategoryReport.month(toText);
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
                       sales_measured_on, db_sales_at_measurement, planned_imports, planned_by, planned_at,
                       offset_override, offset_by, offset_at
                FROM stock_category_observation WHERE vendor_group = ? AND sheet_id = ? AND month <= ?
                """)) {
            s.setString(1, group);
            s.setInt(2, id);
            s.setObject(3, to.atDay(1));
            try (var r = s.executeQuery()) {
                while (r.next()) {
                    var observer = r.getString("observed_by");
                    var observedAt = observer == null ? null : r.getTimestamp("observed_at").toInstant().toString();
                    var measurement = new Observation(r.getObject("observed_sales", Long.class),
                            r.getObject("observed_closing_stock", Long.class), r.getLong("revision"), observer, observedAt,
                            r.getObject("sales_measured_on", LocalDate.class), r.getObject("db_sales_at_measurement", Long.class),
                            QuantityFields.IMPORTS.read(r), QuantityFields.OFFSET.read(r));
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

    private static YearMonth editableMonth(Connection c, String group, int id, String month, String pnk,
                                           Long revision, String actor) throws SQLException {
        if (actor == null || actor.isBlank() || pnk == null || pnk.isBlank() || revision == null || revision < 0)
            throw new IllegalArgumentException("Lipsesc produsul, revizia sau angajatul.");
        var m = StockCategoryReport.month(month);
        var loaded = load(c, group, id);
        if (loaded.source().products().stream().noneMatch(p -> pnk.equals(p.pnk()))) throw new NotFound();
        if (m.isBefore(StockCategoryReport.month(loaded.source().firstMonth()))
                || m.isAfter(StockCategoryReport.month(loaded.source().lastMonth())))
            throw new IllegalArgumentException("Luna este în afara intervalului de categorie.");
        return m;
    }

    private static long planImports(Connection c, String group, int id, ImportPlan input, String actor,
                                    LocalDate today) throws SQLException {
        if (input == null) throw new IllegalArgumentException("Lipsește planul de import.");
        var m = editableMonth(c, group, id, input.month(), input.pnk(), input.revision(), actor);
        if (m.isBefore(YearMonth.from(today)))
            throw new IllegalArgumentException("Poți modifica intrările planificate pentru luna curentă și lunile viitoare.");
        if (input.plannedImports() != null && input.plannedImports() < 0)
            throw new IllegalArgumentException("Cantitatea planificată trebuie să fie un număr întreg pozitiv sau zero.");
        return saveQuantity(c, QuantityFields.IMPORTS, input.plannedImports(), group, id, input.pnk(), m, input.revision(), actor);
    }

    private static long adjustOffset(Connection c, String group, int id, Offset input, String actor,
                                     LocalDate today) throws SQLException {
        if (input == null) throw new IllegalArgumentException("Lipsește corecția de stoc.");
        var m = editableMonth(c, group, id, input.month(), input.pnk(), input.revision(), actor);
        if (m.isAfter(YearMonth.from(today)))
            throw new IllegalArgumentException("Poți corecta stocul pentru luna curentă și lunile încheiate.");
        return saveQuantity(c, QuantityFields.OFFSET, input.offsetOverride(), group, id, input.pnk(), m, input.revision(), actor);
    }

    private enum QuantityFields {
        IMPORTS("planned_imports", "planned_by", "planned_at"), OFFSET("offset_override", "offset_by", "offset_at");
        final String units, author, timestamp;

        QuantityFields(String units, String author, String timestamp) {
            this.units = units;
            this.author = author;
            this.timestamp = timestamp;
        }

        QuantityOverride read(ResultSet row) throws SQLException {
            var time = row.getTimestamp(timestamp);
            return new QuantityOverride(row.getObject(units, Long.class), row.getString(author),
                    time == null ? null : time.toInstant().toString());
        }
    }

    private static long saveQuantity(Connection c, QuantityFields fields, Long quantity, String group, int id,
                                     String pnk, YearMonth month, long revision, String actor) throws SQLException {
        boolean isNew = revision == 0;
        String sql = isNew ? """
                INSERT INTO stock_category_observation
                    (%s, %s, %s, vendor_group, sheet_id, pnk, month, revision)
                VALUES (?, ?, CURRENT_TIMESTAMP, ?, ?, ?, ?, 1)
                ON CONFLICT DO NOTHING RETURNING revision
                """ : """
                UPDATE stock_category_observation
                SET %s = ?, %s = ?, %s = CURRENT_TIMESTAMP, revision = revision + 1
                WHERE vendor_group = ? AND sheet_id = ? AND pnk = ? AND month = ? AND revision = ?
                RETURNING revision
                """;
        try (var s = c.prepareStatement(sql.formatted(fields.units, fields.author, fields.timestamp))) {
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

    static long measure(Connection c, String group, int id, Measurement input, String actor, LocalDate today)
            throws SQLException {
        if (input == null) throw new IllegalArgumentException("Lipsesc valorile măsurate.");
        var m = editableMonth(c, group, id, input.month(), input.pnk(), input.revision(), actor);
        if (m.isAfter(YearMonth.from(today)))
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
            return updatedRevision(s);
        }
    }

    private static long updatedRevision(PreparedStatement s) throws SQLException {
        try (var r = s.executeQuery()) {
            if (!r.next()) throw new Conflict();
            return r.getLong(1);
        }
    }
}
