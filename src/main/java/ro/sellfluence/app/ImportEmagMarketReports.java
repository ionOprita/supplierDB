package ro.sellfluence.app;

import ch.claudio.db.DB;
import org.jspecify.annotations.Nullable;
import ro.sellfluence.apphelper.MarketStatisticsParser;
import ro.sellfluence.db.EmagMirrorDB;
import ro.sellfluence.db.MarketReportsTable;
import ro.sellfluence.googleapi.DriveAPI;
import ro.sellfluence.googleapi.DriveAPI.FolderSpreadsheet;
import ro.sellfluence.googleapi.SheetsAPI;
import ro.sellfluence.support.Logs;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Instant;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.zip.GZIPInputStream;

import static java.util.logging.Level.INFO;
import static ro.sellfluence.apphelper.Defaults.defaultDatabase;
import static ro.sellfluence.apphelper.Defaults.defaultGoogleApp;

/** Imports only the visible statistics grids, committing each validated workbook as a unit. */
public final class ImportEmagMarketReports {
    public static final String TASK_NAME = "Importă rapoartele de piață eMAG";
    private static final String REPORT_FOLDER = "1Ft6ubWZcx50yP_fGoTqhA7H4sJG3nsPM";
    private static final String FORMAT_VERSION = "2";
    private static final String USAGE = """
            ImportEmagMarketReports [--snapshot=FILE_OR_DIRECTORY] [--db=emagLocal] [--dry-run | --apply]
            ImportEmagMarketReports --prune-superseded [--db=emagLocal] [--dry-run | --apply]
            """;
    private static final Logger log = Logs.getConsoleAndFileLogger("ImportEmagMarketReports", INFO, 3, 1_000_000);
    private static final Pattern CATEGORY = Pattern.compile("^\\s*([0-9]+)\\s*[.]\\s*\\S");
    private static final Pattern TEMPLATE = Pattern.compile("(?iu)\\b(?:XXX|Modell?)\\b");
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();

    private final @Nullable EmagMirrorDB db;
    private final Runnable checkpoint;
    private int validated, saved, unchanged, skipped;
    private final List<String> failures = new ArrayList<>();

    private ImportEmagMarketReports(@Nullable EmagMirrorDB db, Runnable checkpoint) {
        this.db = db;
        this.checkpoint = checkpoint;
    }

    public static void refresh(EmagMirrorDB db, Runnable checkpoint) throws Exception {
        var run = new ImportEmagMarketReports(db, checkpoint);
        run.live();
        run.finish();
    }

    private void live() throws IOException {
        var drive = DriveAPI.getDriveAPI(defaultGoogleApp);
        var files = drive.listSpreadsheets(REPORT_FOLDER, name -> !isModelFolder(name));
        if (files.isEmpty()) throw new IOException("Niciun registru Google Sheets vizibil în dosarul de rapoarte.");
        for (var file : files) {
            attempt(file.folderPath() + "/" + file.name(), () -> process(file, () -> {
                var book = SheetsAPI.getSpreadSheetById(defaultGoogleApp, file.fileId());
                var sheets = new ArrayList<MarketReportsTable.Sheet>();
                for (var tab : book.getSheetGrids()) {
                    if (tab.hidden() || MarketStatisticsParser.country(tab.title()).isEmpty()) continue;
                    checkpoint.run();
                    var rows = book.getBoundedValues(tab.title(), 1, tab.rows(), 1, tab.columns(), false);
                    sheets.add(parseSheet(tab.sheetId(), tab.title(), rows));
                }
                checkpoint.run();
                if (!drive.getModifiedTime(file.fileId()).equals(file.modifiedTime())) {
                    throw new IOException("Fișierul a fost modificat în timpul citirii. Repornește importul.");
                }
                return sheets;
            }));
        }
    }

    record Snapshot(String spreadsheetId, String name, String folderPath, String modifiedTime, List<Tab> sheets) {}
    record Tab(Integer sheetId, String title, boolean hidden, List<List<Object>> rows) {}

    private void snapshots(Path path) throws IOException {
        List<Path> files;
        if (Files.isDirectory(path)) {
            try (var entries = Files.walk(path)) {
                files = entries.filter(Files::isRegularFile).filter(ImportEmagMarketReports::isSnapshot).sorted().toList();
            }
        } else files = List.of(path);
        if (files.isEmpty()) throw new IOException("Niciun snapshot .json sau .json.gz în " + path);
        for (var file : files) {
            attempt(file.toString(), () -> {
                try (var stream = Files.newInputStream(file);
                     var input = file.toString().endsWith(".gz") ? new GZIPInputStream(stream) : stream) {
                    var book = JSON.readValue(input, Snapshot.class);
                    if (book == null || book.spreadsheetId() == null || !book.spreadsheetId().matches("[A-Za-z0-9_-]+")
                            || book.name() == null || book.name().isBlank() || book.folderPath() == null || book.folderPath().isBlank()
                            || book.modifiedTime() == null || book.sheets() == null) {
                        throw new IllegalArgumentException("Metadate de registru incomplete.");
                    }
                    process(new FolderSpreadsheet(book.spreadsheetId(), book.name(), book.folderPath(), Instant.parse(book.modifiedTime())), () -> {
                        var ids = new HashSet<Integer>();
                        var sheets = new ArrayList<MarketReportsTable.Sheet>();
                        for (var tab : book.sheets()) {
                            if (tab == null || tab.sheetId() == null || tab.sheetId() < 0 || !ids.add(tab.sheetId()) || tab.title() == null) {
                                throw new IllegalArgumentException("Foaie fără identificare unică.");
                            }
                            if (!tab.hidden() && MarketStatisticsParser.country(tab.title()).isPresent()) {
                                sheets.add(parseSheet(tab.sheetId(), tab.title(), tab.rows()));
                            }
                        }
                        return sheets;
                    });
                }
            });
        }
    }

    private static boolean isSnapshot(Path file) {
        var name = file.getFileName().toString();
        return name.endsWith(".json") || name.endsWith(".json.gz");
    }

    private static MarketReportsTable.Sheet parseSheet(int sheetId, String title, List<List<Object>> rows) {
        if (rows == null) throw new IllegalArgumentException("Lipsesc datele din " + title);
        try {
            return new MarketReportsTable.Sheet(sheetId, title, MarketStatisticsParser.parse(title, rows));
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException(title + ": " + ex.getMessage(), ex);
        }
    }

    private interface SheetReader { List<MarketReportsTable.Sheet> read() throws IOException; }
    private interface Action { void run() throws IOException, SQLException; }

    private static boolean isModelFolder(String name) {
        return name.strip().equalsIgnoreCase("Model");
    }

    private void process(FolderSpreadsheet file, SheetReader reader) throws IOException, SQLException {
        var categoryPrefix = CATEGORY.matcher(file.name());
        var folders = Arrays.asList(file.folderPath().split("/"));
        if (!categoryPrefix.find() || TEMPLATE.matcher(file.name()).find() || folders.stream().anyMatch(ImportEmagMarketReports::isModelFolder)) {
            skipped++;
            return;
        }
        String category = categoryPrefix.group(1);
        boolean update = folders.stream().anyMatch(part -> part.strip().equalsIgnoreCase("Update"));
        if (db != null && !update && db.marketReportSuperseded(file.fileId(), file.name(), category)) {
            skipped++;
            return;
        }
        // Metadata participates in the revision because moving a workbook into Update changes its priority.
        String version = FORMAT_VERSION + "/" + file.modifiedTime() + "/" + UUID.nameUUIDFromBytes(
                (file.folderPath() + "\n" + file.name()).getBytes(StandardCharsets.UTF_8));
        if (db != null && db.marketReportCurrent(file.fileId(), version)) {
            unchanged++;
            return;
        }
        var sheets = reader.read();
        if (sheets.isEmpty()) {
            skipped++;
            log.info(() -> "Fără foi de statistici vizibile: " + file.name());
            return;
        }
        var book = new MarketReportsTable.Workbook(file.fileId(), version, file.name(), file.folderPath(), category,
                update, file.modifiedTime(), sheets);
        validated++;
        checkpoint.run();
        if (db != null) {
            if (db.storeMarketReport(book)) saved++;
            else if (!update && db.marketReportSuperseded(file.fileId(), file.name(), category)) skipped++;
            else unchanged++;
        }
    }

    private void attempt(String source, Action action) {
        checkpoint.run();
        try {
            action.run();
        } catch (CancellationException ex) {
            throw ex;
        } catch (Exception ex) {
            String failure = source + " — " + ex.getMessage();
            failures.add(failure);
            log.warning(failure);
        }
    }

    private void finish() throws IOException, SQLException {
        String summary = "Registre validate: %d. Salvate: %d. Neschimbate: %d. Omise: %d. Erori: %d."
                .formatted(validated, saved, unchanged, skipped, failures.size());
        if (db != null) {
            var totals = db.marketReportCounts();
            summary += " În baza de date: %d registre, %d luni de piață, %d luni de produs, %d avertismente și %d totaluri suprapuse diferite."
                    .formatted(totals.workbooks(), totals.months(), totals.productMonths(), totals.warnings(), totals.overlaps());
        }
        log.info(summary);
        if (!failures.isEmpty()) throw new IOException(summary + "\n" + String.join("\n", failures));
    }

    private static void pruneSuperseded(String alias, boolean apply) throws IOException, SQLException {
        // The maintenance command targets the existing schema, including in preview mode.
        var database = new DB(alias);
        var reports = apply ? database.writeTX(MarketReportsTable::pruneSuperseded)
                : database.readTX(MarketReportsTable::previewSuperseded);
        long reportsWithLostMonths = reports.stream().filter(report -> !report.lostMonths().isEmpty()).count();
        long reportsWithLostTotals = reports.stream()
                .filter(report -> report.lostMonths().stream().anyMatch(MarketReportsTable.LostMonth::categoryTotal)).count();
        IO.println("%s în %s. %d rapoarte. %d au luni fără date echivalente în Update, dintre care %d au totaluri de categorie fără echivalent."
                .formatted(apply ? "Ștergere finalizată" : "Previzualizare", alias, reports.size(),
                        reportsWithLostMonths, reportsWithLostTotals));
        for (var report : reports) {
            IO.println("%s [%s] (%s) → %s [%s] (%s)".formatted(report.fileName(), report.fileId(), report.folderPath(),
                    report.replacementFileName(), report.replacementFileId(), report.replacementFolderPath()));
            if (!report.lostMonths().isEmpty()) {
                var months = report.lostMonths().stream().map(month -> month.country() + " " + YearMonth.from(month.month())
                        + (month.categoryTotal() && month.productData() ? " (total și produse)"
                           : month.categoryTotal() ? " (total)" : " (produse)")).collect(Collectors.joining(", "));
                IO.println("  Luni eliminate fără echivalent în Update · " + months);
            }
        }
    }

    public static void main(String[] args) throws Exception {
        Path snapshot = null;
        String alias = null;
        Boolean apply = null;
        boolean prune = false;
        for (String arg : args) {
            if (args.length == 1 && arg.equals("--help")) { IO.print(USAGE); return; }
            if (arg.startsWith("--snapshot=") && snapshot == null && !arg.substring(11).isBlank()) snapshot = Path.of(arg.substring(11));
            else if (arg.startsWith("--db=") && alias == null && !arg.substring(5).isBlank()) alias = arg.substring(5);
            else if (arg.equals("--prune-superseded") && !prune) prune = true;
            else if (apply == null && (arg.equals("--apply") || arg.equals("--dry-run"))) apply = arg.equals("--apply");
            else throw new IllegalArgumentException(USAGE);
        }
        String databaseAlias = alias == null ? defaultDatabase : alias;
        boolean applyChanges = Boolean.TRUE.equals(apply);
        if (prune) {
            if (snapshot != null) throw new IllegalArgumentException(USAGE);
            pruneSuperseded(databaseAlias, applyChanges);
            return;
        }
        var db = applyChanges ? EmagMirrorDB.getEmagMirrorDB(databaseAlias) : null;
        var run = new ImportEmagMarketReports(db, () -> {});
        if (snapshot == null) run.live();
        else run.snapshots(snapshot);
        run.finish();
    }
}
