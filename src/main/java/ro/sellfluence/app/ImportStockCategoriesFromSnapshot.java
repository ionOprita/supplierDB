package ro.sellfluence.app;

import ch.claudio.db.DBPass;
import ro.sellfluence.db.StockCategoryReport;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;

import static ro.sellfluence.apphelper.Defaults.defaultDatabase;

/** Reconciles the category tabs from one saved stock workbook in one transaction. */
public final class ImportStockCategoriesFromSnapshot {
    private ImportStockCategoriesFromSnapshot() {}

    static final String USAGE = """
            ImportStockCategoriesFromSnapshot --snapshot=FILE [--db=emagLocal] [--dry-run | --apply]
            Reads one vendor group's saved category workbook. The default is a read-only preview.
            --apply commits the validated categories in one transaction and preserves employee observations.
            """;
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                    DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .build();

    record Options(String db, Path snapshot, boolean apply) {}
    private record Envelope(String group, String spreadsheetId, List<Tab> categories) {}
    private record Tab(Integer sheetId, String title, Integer position, ObjectNode source) {}
    record Category(int sheetId, String title, int position, String sourceJson, int productCount) {}
    record Snapshot(String group, String spreadsheetId, List<Category> categories) {}
    record Result(long inserted, long updated, long unchanged, long retained) {}

    static Options options(String... args) {
        String database = null;
        Path snapshot = null;
        Boolean apply = null;
        for (String arg : args) {
            if (arg.startsWith("--db=") && database == null && !arg.substring(5).isBlank()) {
                database = arg.substring(5).strip();
            } else if (arg.startsWith("--snapshot=") && snapshot == null && !arg.substring(11).isBlank()) {
                snapshot = Path.of(arg.substring(11));
            } else if (apply == null && ("--dry-run".equals(arg) || "--apply".equals(arg))) {
                apply = "--apply".equals(arg);
            } else {
                throw new IllegalArgumentException("Invalid or repeated option: " + arg + "\n" + USAGE);
            }
        }
        if (snapshot == null) throw new IllegalArgumentException("--snapshot=FILE is required.\n" + USAGE);
        return new Options(Objects.requireNonNullElse(database, defaultDatabase), snapshot, Boolean.TRUE.equals(apply));
    }

    static Snapshot readSnapshot(Path path) throws java.io.IOException {
        Envelope book;
        try (var input = Files.newInputStream(path)) {
            book = JSON.readValue(input, Envelope.class);
        }
        if (book == null || book.group() == null || book.group().isBlank() || !book.group().equals(book.group().strip())
                || book.spreadsheetId() == null || !book.spreadsheetId().matches("[A-Za-z0-9_-]+")
                || book.categories() == null)
            throw new IllegalArgumentException("Expected a group, a Google spreadsheet ID and an array of categories.");
        var ids = new HashSet<Integer>();
        var categories = new ArrayList<Category>();
        for (var tab : book.categories()) {
            if (tab == null || tab.sheetId() == null || tab.sheetId() < 0 || !ids.add(tab.sheetId()))
                throw new IllegalArgumentException("Missing, negative or duplicate sheet ID in group " + book.group());
            try {
                if (tab.title() == null || tab.title().isBlank() || tab.position() == null || tab.position() < 0
                        || tab.source() == null)
                    throw new IllegalArgumentException("Expected a title, a nonnegative position and a source object.");
                var source = tab.source();
                if (source.has("spreadsheetId") && !book.spreadsheetId().equals(source.get("spreadsheetId").asString("")))
                    throw new IllegalArgumentException("The tab references a different source workbook.");
                source.put("spreadsheetId", book.spreadsheetId());
                if (!source.hasNonNull("startAfterDays") || !source.hasNonNull("delayDays"))
                    throw new IllegalArgumentException("Expected both startAfterDays and delayDays for the estimate.");
                String json = JSON.writeValueAsString(source);
                var parsed = StockCategoryReport.parseSource(json);
                categories.add(new Category(tab.sheetId(), tab.title(), tab.position(), json, parsed.products().size()));
            } catch (RuntimeException e) {
                throw new IllegalArgumentException("Invalid group " + book.group() + ", tab " + tab.sheetId()
                        + " (" + tab.title() + "): " + e.getMessage(), e);
            }
        }
        return new Snapshot(book.group(), book.spreadsheetId(), List.copyOf(categories));
    }

    // The caller commits or rolls back the complete workbook, including failures late in the file.
    static Result reconcile(Connection db, Snapshot book, boolean apply) throws SQLException {
        if (db.getAutoCommit()) throw new IllegalStateException("A workbook import requires a transaction.");
        if (apply) {
            try (var lock = db.createStatement()) {
                lock.execute("LOCK TABLE stock_category IN SHARE ROW EXCLUSIVE MODE");
            }
        }
        long existing;
        try (var count = db.prepareStatement("SELECT count(*) FROM stock_category WHERE vendor_group=?")) {
            count.setString(1, book.group());
            try (var rows = count.executeQuery()) {
                rows.next();
                existing = rows.getLong(1);
            }
        }

        long inserts = 0, updates = 0, unchanged = 0;
        try (var compare = db.prepareStatement("""
                     SELECT source->>'spreadsheetId', (title=? AND position=? AND source=?::jsonb) AS unchanged
                     FROM stock_category WHERE vendor_group=? AND sheet_id=?
                     """);
             var save = db.prepareStatement("""
                     INSERT INTO stock_category(vendor_group,sheet_id,title,position,source) VALUES (?,?,?,?,?::jsonb)
                     ON CONFLICT (vendor_group,sheet_id) DO UPDATE SET
                         title=EXCLUDED.title, position=EXCLUDED.position, source=EXCLUDED.source
                     """)) {
            for (var tab : book.categories()) {
                compare.setString(1, tab.title());
                compare.setInt(2, tab.position());
                compare.setString(3, tab.sourceJson());
                compare.setString(4, book.group());
                compare.setInt(5, tab.sheetId());
                try (var row = compare.executeQuery()) {
                    if (!row.next()) {
                        inserts++;
                    } else {
                        String previousBook = row.getString(1);
                        if (previousBook != null && !previousBook.equals(book.spreadsheetId()))
                            throw new IllegalStateException("Group " + book.group() + ", tab " + tab.sheetId()
                                    + " already belongs to workbook " + previousBook);
                        if (row.getBoolean("unchanged")) {
                            unchanged++;
                            continue;
                        }
                        updates++;
                    }
                }
                if (apply) {
                    save.setString(1, book.group());
                    save.setInt(2, tab.sheetId());
                    save.setString(3, tab.title());
                    save.setInt(4, tab.position());
                    save.setString(5, tab.sourceJson());
                    save.executeUpdate();
                }
            }
        }
        return new Result(inserts, updates, unchanged, existing - updates - unchanged);
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 1 && "--help".equals(args[0])) {
            System.out.print(USAGE);
            return;
        }
        var opts = options(args);
        var snapshot = readSnapshot(opts.snapshot());
        long products = snapshot.categories().stream().mapToLong(Category::productCount).sum();
        System.out.printf("%s on %s for group %s, workbook %s. Read %d categories and %d products.%n",
                opts.apply() ? "Apply" : "Dry run", opts.db(), snapshot.group(), snapshot.spreadsheetId(),
                snapshot.categories().size(), products);

        var target = DBPass.findDB(opts.db());
        try (var db = DriverManager.getConnection(target.connect(), target.user(), target.pw())) {
            db.setReadOnly(!opts.apply());
            if (!opts.apply()) db.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            db.setAutoCommit(false);
            try {
                var totals = reconcile(db, snapshot, opts.apply());
                if (opts.apply()) db.commit();
                else db.rollback();
                System.out.printf("%s. Insert: %d. Update: %d. Unchanged: %d. Absent and retained: %d.%n",
                        opts.apply() ? "Committed" : "Preview", totals.inserted(), totals.updated(), totals.unchanged(),
                        totals.retained());
            } catch (Exception e) {
                try { db.rollback(); } catch (SQLException failure) { e.addSuppressed(failure); }
                throw e;
            }
        }
    }
}
