package ro.sellfluence.app;

import ch.claudio.db.DBPass;
import com.google.api.client.googleapis.json.GoogleJsonResponseException;
import ro.sellfluence.apphelper.StockImportSheetParser;
import ro.sellfluence.db.StockImportTable;
import ro.sellfluence.googleapi.StockImportSheetReader;

import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.HashMap;
import java.util.Locale;
import java.util.Set;

import static ro.sellfluence.apphelper.Defaults.defaultDatabase;
import static ro.sellfluence.googleapi.StockImportSheetReader.columnName;

/** Manual cutover tool. Run against a database with the Stocuri migration already installed. */
public final class ImportStocuriFromSheets {
    private static final String DEFAULT_SPREADSHEET_NAME = "S. Stocuri";
    public static final String USAGE = """
            ImportStocuriFromSheets [--db=emagLocal] [--group=S] [--spreadsheet-name="S. Stocuri"] [--snapshot=FILE] [--missing-only] [--dry-run | --apply]
            Defaults to the Importuri tab in "S. Stocuri". For another register, supply its group and exact workbook name.
            --snapshot reads a saved copy of the workbook ranges with their original spreadsheet and tab IDs.
            --missing-only adds new imports and keeps existing imports as they are.
            --apply commits the validated register in one transaction. The default reconciliation mode can replace edits on previously copied imports.
            """;
    private ImportStocuriFromSheets() {}

    record Options(String database, String group, String spreadsheetName, Path snapshot, boolean missingOnly, boolean apply) {}

    static Options options(String[] args) {
        var values = new HashMap<String,String>();
        boolean apply=false, dryRun=false, missingOnly=false;
        for (String arg : args) {
            if ("--apply".equals(arg)) { apply=true; continue; }
            if ("--dry-run".equals(arg)) { dryRun=true; continue; }
            if ("--missing-only".equals(arg)) { missingOnly=true; continue; }
            String[] parts = arg.split("=",2);
            if (parts.length != 2 || !Set.of("--db", "--group", "--spreadsheet-name", "--snapshot").contains(parts[0])
                    || parts[1].isBlank() || values.put(parts[0], parts[1]) != null)
                throw new IllegalArgumentException("Invalid or duplicate option: " + arg + "\n" + USAGE);
        }
        if (apply && dryRun) throw new IllegalArgumentException("Choose either --dry-run or --apply.");
        String group = values.getOrDefault("--group", "S").strip().toUpperCase(Locale.ROOT);
        String name = values.getOrDefault("--spreadsheet-name", DEFAULT_SPREADSHEET_NAME);
        if (DEFAULT_SPREADSHEET_NAME.equals(name)) {
            if (!"S".equals(group))
                throw new IllegalArgumentException("Supply --spreadsheet-name for group " + group
                        + ". The default workbook belongs to group S.");
        } else if (!values.containsKey("--group")) {
            throw new IllegalArgumentException("Supply --group with an alternate --spreadsheet-name.");
        }
        if (Set.of("K. Stocuri", "Z. Stocuri").contains(name) && !name.startsWith(group + "."))
            throw new IllegalArgumentException("Workbook " + name + " does not belong to group " + group);
        var snapshot = values.containsKey("--snapshot") ? Path.of(values.get("--snapshot")) : null;
        return new Options(values.getOrDefault("--db", defaultDatabase).strip(), group, name, snapshot, missingOnly, apply);
    }

    public static void main(String[] args) throws Exception {
        if (args.length==1 && "--help".equals(args[0])) { System.out.print(USAGE); return; }
        var options=options(args);
        StockImportSheetReader.ResolvedSnapshot source;
        try {
            source = options.snapshot() == null ? new StockImportSheetReader().read(options.spreadsheetName())
                    : StockImportSheetReader.readSnapshot(options.snapshot(), options.spreadsheetName());
        } catch (GoogleJsonResponseException e) {
            if (e.getStatusCode()==403)
                throw new IllegalStateException("Google denied read access to \"" + options.spreadsheetName()
                        + "\". Verify that the workbook grants at least Viewer access to the client_email in "
                        + "~/Secrets/googleServiceAccount.json and that the Drive and Sheets APIs are enabled.", e);
            throw e;
        }
        System.out.printf("Workbook: %s / Importuri — https://docs.google.com/spreadsheets/d/%s/edit#gid=%d%n",
                options.spreadsheetName(), source.spreadsheetId(), source.tabId());
        StockImportSheetParser.Parsed parsed;
        try {
            parsed = StockImportSheetParser.parse(source.snapshot());
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("Group " + options.group() + " (" + options.spreadsheetName() + "): "
                    + invalid.getMessage(), invalid);
        }
        long lines=parsed.records().stream().mapToLong(s -> s.document().lines().size()).sum();
        System.out.printf("Source: %d imports, %d product lines, %d empty numbered templates. Target: %s / %s. Mode: %s%s.%n",
                parsed.records().size(), lines, parsed.emptyTemplates(), options.database(), options.group(),
                options.apply() ? "apply" : "dry-run", options.missingOnly() ? " (missing only)" : "");
        parsed.warnings().forEach(w -> System.out.println("Warning: " + w));
        var db=DBPass.findDB(options.database());
        try (var connection=DriverManager.getConnection(db.connect(),db.user(),db.pw())) {
            connection.setReadOnly(!options.apply());
            connection.setAutoCommit(false);
            try {
                var result = StockImportTable.reconcile(connection, options.group(), source.spreadsheetId(),
                        source.tabId(), parsed.records(), options.apply(), options.missingOnly());
                System.out.printf("Insert: %d. Update: %d. Unchanged: %d.%n",
                        result.inserted(),result.updated(),result.unchanged());
                for (var change : result.changes()) {
                    System.out.printf("%s import %s (Importuri!%s2)%s%n",
                            change.inserted() ? "Insert" : "Update", change.reference(), columnName(change.column()),
                            change.replacesLocalEdit() ? " — replaces changes made in the app" : "");
                }
                result.missing().forEach(key -> System.out.println("Retained in DB, absent from sheet: " + key));
                result.conflicts().forEach(message -> System.out.println("Conflict: " + message));
                if (!result.conflicts().isEmpty()) throw new IllegalStateException("Resolve reference conflicts before applying.");
                if (options.apply()) {
                    connection.commit();
                    System.out.println("Import committed.");
                } else {
                    connection.rollback();
                    System.out.println("Dry run complete.");
                }
            } catch (Exception e) {
                try { connection.rollback(); } catch (Exception failure) { e.addSuppressed(failure); }
                throw e;
            }
        }
    }
}
