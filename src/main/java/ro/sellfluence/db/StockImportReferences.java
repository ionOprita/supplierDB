package ro.sellfluence.db;

import ro.sellfluence.db.StockImport.Document;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.HashMap;

final class StockImportReferences {
    private StockImportReferences() {}

    // All writers selecting a reference (including a workbook cutover) hold the same group lock until commit.
    static void lock(Connection c, String group) throws SQLException {
        try (var s = c.prepareStatement("SELECT pg_advisory_xact_lock(6301,hashtext(?))")) {
            s.setString(1,group);
            s.execute();
        }
    }

    static String next(Connection c, String group) throws SQLException {
        try (var s = c.prepareStatement("SELECT stock_import_next_reference(?)")) {
            s.setString(1,group);
            try (var r = s.executeQuery()) {
                r.next();
                return r.getString(1);
            }
        }
    }

    static Document assign(Connection c, String group, Document document) throws SQLException {
        String input = document.fields().get("reference");
        String reference = input == null ? "" : input.strip();
        if (reference.isEmpty()) {
            if (document.id() != null) throw new IllegalArgumentException("Completați referința importului.");
            reference = next(c,group);
        }
        try (var s = c.prepareStatement("""
                SELECT 1 FROM stock_import WHERE vendor_group=? AND btrim(fields->>'reference')=?
                    AND id IS DISTINCT FROM ?
                """)) {
            s.setString(1,group);
            s.setString(2,reference);
            s.setObject(3,document.id(),java.sql.Types.OTHER);
            try (var r=s.executeQuery()) {
                if (r.next()) throw new StockImportTable.Conflict("Referința este deja folosită. Alegeți o altă referință.");
            }
        }
        if (reference.equals(input)) return document;
        var fields = new HashMap<>(document.fields());
        fields.put("reference",reference);
        return new Document(document.id(),document.revision(),fields,document.lines(),document.transfers(),
                document.taric(),document.invoices());
    }
}
