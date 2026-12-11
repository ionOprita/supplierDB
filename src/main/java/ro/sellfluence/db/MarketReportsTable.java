package ro.sellfluence.db;

import org.jspecify.annotations.Nullable;
import org.postgresql.PGConnection;
import org.postgresql.copy.PGCopyOutputStream;
import ro.sellfluence.apphelper.MarketStatisticsParser;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Array;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

public final class MarketReportsTable {
    private MarketReportsTable() {}

    public record Sheet(int sheetId, String title, MarketStatisticsParser.Tab data) {}
    public record Workbook(String fileId, String version, String fileName, String folderPath, String category,
                           boolean update, Instant modifiedAt, List<Sheet> sheets) {}
    public record Counts(long workbooks, long months, long productMonths, long warnings, long overlaps) {}
    public record Issue(String message, String fileId, int sheetId, String fileName, String cell,
                        String otherFileId, Integer otherSheetId, String otherFileName, String otherCell) {}
    public record Diagnostics(Counts counts, List<Issue> issues, boolean more) {}
    public record LostMonth(String country, LocalDate month, boolean categoryTotal, boolean productData) {}
    public record SupersededReport(String fileId, String fileName, String folderPath,
                                   String replacementFileId, String replacementFileName, String replacementFolderPath,
                                   List<LostMonth> lostMonths) {}

    private record SourceRevision(long id, String fileId, String fileName, String folderPath,
                                  boolean update, boolean valid, @Nullable MarketReportFamily family) {}
    private record Replacement(SourceRevision legacy, List<SourceRevision> updates) {}
    private record CountryMonth(String country, LocalDate month) {}
    private record Coverage(boolean categoryTotal, boolean productData) {
        private static final Coverage NONE = new Coverage(false, false);

        Coverage union(Coverage other) {
            return new Coverage(categoryTotal || other.categoryTotal, productData || other.productData);
        }
    }

    private static final Pattern WARNING_CELL = Pattern.compile("(?:^|\\bat )([A-Z]{1,3}[1-9][0-9]*)\\b");
    private static final String HAS_SUPPORTED_DATA = """
            EXISTS (SELECT 1 FROM market_report_sheet s JOIN market_report_month m ON m.sheet_id=s.id
                    WHERE s.revision_id=r.id AND s.country IN ('RO','HU','BG')
                      AND (m.units IS NOT NULL OR EXISTS (SELECT 1 FROM market_report_product_month p
                           WHERE (p.sheet_id,p.month)=(m.sheet_id,m.month))))
            """;

    /** A recorded revision is visible only after all of its sheets were saved. */
    public static boolean isCurrent(Connection db, String fileId, String version) throws SQLException {
        try (var s = db.prepareStatement("SELECT 1 FROM market_report_revision WHERE file_id=? AND version=?")) {
            s.setString(1, fileId);
            s.setString(2, version);
            try (var r = s.executeQuery()) { return r.next(); }
        }
    }

    public static boolean store(Connection db, Workbook book) throws SQLException {
        lockWriters(db);
        if (isSuperseded(db, book.fileId(), book.fileName(), book.category(), book.update())) return false;
        long revision;
        try (var s = db.prepareStatement("""
                INSERT INTO market_report_revision(file_id,version,file_name,folder_path,category,is_update,modified_at)
                VALUES (?,?,?,?,?,?,?) ON CONFLICT (file_id,version) DO NOTHING RETURNING id
                """)) {
            s.setString(1, book.fileId());
            s.setString(2, book.version());
            s.setString(3, book.fileName());
            s.setString(4, book.folderPath());
            s.setString(5, book.category());
            s.setBoolean(6, book.update());
            s.setTimestamp(7, Timestamp.from(book.modifiedAt()));
            try (var r = s.executeQuery()) {
                if (!r.next()) return false;
                revision = r.getLong(1);
            }
        }
        for (var sheet : book.sheets()) storeSheet(db, revision, sheet);
        var family = MarketReportFamily.of(book.fileName(), book.category());
        if (book.update() && family != null) {
            var sources = currentSources(db).stream().filter(source -> family.equals(source.family())).toList();
            if (sources.stream().anyMatch(source -> source.id() == revision && source.valid())) {
                deleteSources(db, replacements(sources).stream().map(match -> match.legacy().fileId()).toList());
            }
        }
        return true;
    }

    public static boolean isSuperseded(Connection db, String fileId, String fileName, String category, boolean update)
            throws SQLException {
        if (update) return false;
        var family = MarketReportFamily.of(fileName, category);
        if (family == null) return false;
        try (var s = db.prepareStatement("""
                SELECT r.file_name,r.category FROM market_report_current_revision r
                WHERE r.is_update AND r.file_id<>? AND ltrim(r.category, '0')=ltrim(?, '0')
                AND
                """ + HAS_SUPPORTED_DATA)) {
            s.setString(1, fileId);
            s.setString(2, family.code());
            try (var r = s.executeQuery()) {
                while (r.next()) {
                    if (family.equals(MarketReportFamily.of(r.getString(1), r.getString(2)))) return true;
                }
            }
        }
        return false;
    }

    public static List<SupersededReport> previewSuperseded(Connection db) throws SQLException {
        var matches = replacements(currentSources(db));
        if (matches.isEmpty()) return List.of();
        var coverage = sourceCoverage(db, matches);
        return matches.stream().map(match -> describeReplacement(match, coverage)).toList();
    }

    public static List<SupersededReport> pruneSuperseded(Connection db) throws SQLException {
        lockWriters(db);
        var reports = previewSuperseded(db);
        deleteSources(db, reports.stream().map(SupersededReport::fileId).toList());
        return reports;
    }

    // Take the lock before the first read in a write transaction so concurrent imports and cleanup agree.
    private static void lockWriters(Connection db) throws SQLException {
        requireTransaction(db);
        try (var s = db.createStatement()) {
            s.execute("LOCK TABLE market_report_revision IN SHARE ROW EXCLUSIVE MODE");
        }
    }

    private static List<SourceRevision> currentSources(Connection db) throws SQLException {
        try (var s = db.createStatement(); var r = s.executeQuery("""
                SELECT r.id,r.file_id,r.file_name,r.folder_path,r.is_update,r.category,
                """ + HAS_SUPPORTED_DATA + """
                FROM market_report_current_revision r ORDER BY r.modified_at DESC,r.file_id
                """)) {
            var sources = new ArrayList<SourceRevision>();
            while (r.next()) {
                String name = r.getString(3);
                var family = MarketReportFamily.of(name, r.getString(6));
                sources.add(new SourceRevision(r.getLong(1), r.getString(2), name, r.getString(4),
                        r.getBoolean(5), r.getBoolean(7), family));
            }
            return sources;
        }
    }

    private static List<Replacement> replacements(List<SourceRevision> sources) {
        var updates = new HashMap<MarketReportFamily, List<SourceRevision>>();
        for (var source : sources) {
            if (source.update() && source.valid() && source.family() != null) {
                updates.computeIfAbsent(source.family(), family -> new ArrayList<>()).add(source);
            }
        }
        return sources.stream().filter(source -> !source.update() && updates.containsKey(source.family()))
                .sorted(Comparator.comparing(SourceRevision::fileName).thenComparing(SourceRevision::folderPath)
                        .thenComparing(SourceRevision::fileId))
                .map(source -> new Replacement(source, updates.get(source.family()))).toList();
    }

    private static Map<Long, Map<CountryMonth, Coverage>> sourceCoverage(Connection db, List<Replacement> matches)
            throws SQLException {
        var revisions = new LinkedHashSet<Long>();
        for (var match : matches) {
            revisions.add(match.legacy().id());
            match.updates().forEach(update -> revisions.add(update.id()));
        }
        var ids = db.createArrayOf("int8", revisions.toArray(Long[]::new));
        try (var s = db.prepareStatement("""
                SELECT s.revision_id,s.country,m.month,m.units IS NOT NULL,
                    EXISTS (SELECT 1 FROM market_report_product_month p WHERE (p.sheet_id,p.month)=(m.sheet_id,m.month))
                FROM market_report_sheet s JOIN market_report_month m ON m.sheet_id=s.id
                WHERE s.revision_id=ANY(?)
                """)) {
            s.setArray(1, ids);
            try (var r = s.executeQuery()) {
                var coverage = new HashMap<Long, Map<CountryMonth, Coverage>>();
                while (r.next()) {
                    var month = new CountryMonth(r.getString(2), r.getObject(3, LocalDate.class));
                    var present = new Coverage(r.getBoolean(4), r.getBoolean(5));
                    coverage.computeIfAbsent(r.getLong(1), revision -> new HashMap<>()).merge(month, present, Coverage::union);
                }
                return coverage;
            }
        } finally {
            ids.free();
        }
    }

    private static SupersededReport describeReplacement(Replacement match, Map<Long, Map<CountryMonth, Coverage>> all) {
        var replacementCoverage = new HashMap<CountryMonth, Coverage>();
        for (var update : match.updates()) {
            all.getOrDefault(update.id(), Map.of())
                    .forEach((month, present) -> replacementCoverage.merge(month, present, Coverage::union));
        }
        var legacy = match.legacy();
        var lostMonths = all.getOrDefault(legacy.id(), Map.of()).entrySet().stream()
                .sorted(Map.Entry.comparingByKey(Comparator.comparing(CountryMonth::country).thenComparing(CountryMonth::month)))
                .map(entry -> {
                    var month = entry.getKey();
                    var present = entry.getValue();
                    var retained = replacementCoverage.getOrDefault(month, Coverage.NONE);
                    return new LostMonth(month.country(), month.month(), present.categoryTotal() && !retained.categoryTotal(),
                            present.productData() && !retained.productData());
                })
                .filter(month -> month.categoryTotal() || month.productData()).toList();
        var update = match.updates().getFirst();
        return new SupersededReport(legacy.fileId(), legacy.fileName(), legacy.folderPath(),
                update.fileId(), update.fileName(), update.folderPath(), lostMonths);
    }

    private static void deleteSources(Connection db, List<String> fileIds) throws SQLException {
        if (fileIds.isEmpty()) return;
        var ids = db.createArrayOf("text", fileIds.toArray(String[]::new));
        try {
            for (var table : List.of("market_report_product_month", "market_report_product", "market_report_month")) {
                delete(db, """
                        DELETE FROM %s item USING market_report_sheet s, market_report_revision r
                        WHERE item.sheet_id=s.id AND s.revision_id=r.id AND r.file_id=ANY(?)
                        """.formatted(table), ids);
            }
            delete(db, """
                    DELETE FROM market_report_sheet s USING market_report_revision r
                    WHERE s.revision_id=r.id AND r.file_id=ANY(?)
                    """, ids);
            delete(db, "DELETE FROM market_report_revision WHERE file_id=ANY(?)", ids);
        } finally {
            ids.free();
        }
    }

    private static void delete(Connection db, String sql, Array ids) throws SQLException {
        try (var s = db.prepareStatement(sql)) {
            s.setArray(1, ids);
            s.executeUpdate();
        }
    }

    private static void storeSheet(Connection db, long revision, Sheet sheet) throws SQLException {
        var data = sheet.data();
        long sheetId;
        try (var s = db.prepareStatement("""
                INSERT INTO market_report_sheet(revision_id,source_sheet_id,title,country,warnings)
                VALUES (?,?,?,?,?) RETURNING id
                """)) {
            s.setLong(1, revision);
            s.setInt(2, sheet.sheetId());
            s.setString(3, sheet.title());
            s.setString(4, data.country());
            var warnings = db.createArrayOf("text", data.warnings().toArray(String[]::new));
            try {
                s.setArray(5, warnings);
                try (var r = s.executeQuery()) { r.next(); sheetId = r.getLong(1); }
            } finally { warnings.free(); }
        }
        // A PNK can be reported even if the category's published total is missing.
        var months = new LinkedHashMap<LocalDate, MarketStatisticsParser.Period>();
        for (var point : data.periods()) {
            if (!"MONTH".equals(point.grain()))
                throw new IllegalArgumentException("Expected a monthly report value at " + point.sourceCell());
            months.putIfAbsent(point.start(), null);
            if (point.pnk() == null && months.put(point.start(), point) != null)
                throw new IllegalArgumentException("Duplicate category month at " + point.sourceCell());
        }
        copy(db, "market_report_month(sheet_id,month,units,source_cell)", out -> {
            for (var month : months.entrySet()) {
                var total = month.getValue();
                row(out, sheetId, month.getKey(), total == null ? null : total.units(), total == null ? null : total.sourceCell());
            }
        });
        copy(db, "market_report_product(sheet_id,pnk,name,link,source_row,average_price,units_per_order,monthly_gmv)", out -> {
            for (var product : data.products())
                row(out, sheetId, product.pnk(), product.name(), product.link(), product.row(),
                        product.averagePrice(), product.unitsPerOrder(), product.monthlyGmv());
        });
        copy(db, "market_report_product_month(sheet_id,month,pnk,units,source_cell)", out -> {
            for (var point : data.periods()) {
                if (point.pnk() != null) row(out, sheetId, point.start(), point.pnk(), point.units(), point.sourceCell());
            }
        });
    }

    @FunctionalInterface
    private interface Rows { void write(BufferedWriter writer) throws IOException; }

    /** PostgreSQL COPY text format, streamed in bounded buffers even for large workbooks. */
    private static void copy(Connection db, String tableAndColumns, Rows rows) throws SQLException {
        try (var stream = new PGCopyOutputStream(db.unwrap(PGConnection.class), "COPY " + tableAndColumns + " FROM STDIN");
             var out = new BufferedWriter(new OutputStreamWriter(stream, StandardCharsets.UTF_8))) {
            rows.write(out);
        } catch (IOException e) {
            throw new SQLException("Could not import " + tableAndColumns, e);
        }
    }

    private static void row(BufferedWriter out, Object... fields) throws IOException {
        for (int i = 0; i < fields.length; i++) {
            if (i != 0) out.write('\t');
            String value = Objects.toString(fields[i], null);
            if (value == null) out.write("\\N");
            else out.write(value.replace("\\", "\\\\").replace("\t", "\\t").replace("\r", "\\r").replace("\n", "\\n"));
        }
        out.write('\n');
    }

    private static void requireTransaction(Connection db) throws SQLException {
        if (db.getAutoCommit()) throw new SQLException("Market report imports require an explicit transaction");
    }

    public static Counts counts(Connection db) throws SQLException {
        try (var s = db.createStatement(); var r = s.executeQuery("""
                WITH selected AS (SELECT * FROM market_report_selected_month)
                SELECT (SELECT count(*) FROM market_report_current_revision),
                       (SELECT count(*) FROM selected),
                       (SELECT count(*) FROM selected s JOIN market_report_product_month q
                            ON (q.sheet_id,q.month)=(s.sheet_id,s.month)),
                       (SELECT coalesce(sum(cardinality(s.warnings)),0) FROM market_report_sheet s
                            JOIN market_report_current_revision r ON r.id=s.revision_id),
                       (SELECT count(*) FROM market_report_overlap)
                """)) {
            r.next();
            return new Counts(r.getLong(1), r.getLong(2), r.getLong(3), r.getLong(4), r.getLong(5));
        }
    }

    public static Diagnostics diagnostics(Connection db, int offset, int limit) throws SQLException {
        if (offset < 0 || limit < 1 || limit > 100)
            throw new IllegalArgumentException("Expected a nonnegative offset and a page size from 1 to 100");
        var issues = new ArrayList<Issue>();
        try (var s = db.prepareStatement("""
                WITH current_files AS (SELECT * FROM market_report_current_revision), issues AS (
                    SELECT warning.message,r.file_id,s.source_sheet_id,r.file_name,NULL::text AS cell,
                           NULL::text AS other_file,NULL::int AS other_tab,NULL::text AS other_name,NULL::text AS other_cell,
                           1 AS priority,warning.n,s.country
                    FROM current_files r JOIN market_report_sheet s ON s.revision_id=r.id
                    CROSS JOIN LATERAL unnest(s.warnings) WITH ORDINALITY AS warning(message,n)
                    UNION ALL
                    SELECT concat(o.country,' · ',to_char(o.month,'YYYY-MM'),' · ',o.selected_units,
                                  ' buc. în sursa aleasă, ',o.other_units,' buc. în cealaltă sursă.'),
                           o.selected_file,o.selected_tab,r.file_name,o.selected_cell,
                           o.other_file,o.other_tab,alt.file_name,o.other_cell,0,0,o.country
                    FROM market_report_overlap o JOIN current_files r ON r.file_id=o.selected_file
                    JOIN current_files alt ON alt.file_id=o.other_file
                )
                SELECT * FROM issues ORDER BY priority,file_name,country,file_id,source_sheet_id,n,cell,other_file,other_tab,other_cell
                LIMIT ? OFFSET ?
                """)) {
            s.setInt(1, limit + 1);
            s.setInt(2, offset);
            try (var r = s.executeQuery()) {
                while (r.next()) {
                    String message = r.getString("message");
                    String cell = r.getString("cell");
                    if (cell == null) {
                        var matcher = WARNING_CELL.matcher(message);
                        if (matcher.find()) cell = matcher.group(1);
                    }
                    issues.add(new Issue(message, r.getString("file_id"), r.getInt("source_sheet_id"),
                            r.getString("file_name"), cell, r.getString("other_file"), r.getObject("other_tab", Integer.class),
                            r.getString("other_name"), r.getString("other_cell")));
                }
            }
        }
        boolean more = issues.size() > limit;
        if (more) issues.removeLast();
        return new Diagnostics(counts(db), List.copyOf(issues), more);
    }
}
