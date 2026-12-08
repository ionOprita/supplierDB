package ro.sellfluence.db;

import ch.claudio.db.DB;
import com.google.gson.Gson;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** A deleted import keeps its original data and reference until its three calendar months expire. */
public final class StockImportTrash {
    private final DB db;
    private static final Gson JSON = new Gson();
    private static final String ENTRY_COLUMNS = """
            id, revision, fields->>'reference' AS reference, fields->>'title' AS title, units,
            deleted_by, deleted_at, expires_at, finalized_at IS NOT NULL AS finalized
            """;

    public StockImportTrash(DB db) { this.db = db; }

    public record Entry(UUID id, long revision, String reference, String title, BigDecimal units,
                        String deletedBy, String deletedAt, String expiresAt, boolean finalized) {}
    public record RemovedProduct(UUID id, UUID importId, String pnk, String model, BigDecimal quantity,
                                 String reference, String month, String deletedAt, String expiresAt, String deletedBy) {}

    public List<RemovedProduct> products(String group) throws SQLException {
        return db.readTX(c -> {
            StockImportTable.requireGroup(c, group);
            var result = new ArrayList<RemovedProduct>();
            try (var s = c.prepareStatement("""
                    SELECT p.id, p.import_id, p.pnk, p.model, p.quantity, i.fields->>'reference',
                           to_char(p.month, 'YYYY-MM'), p.deleted_at, p.expires_at, p.deleted_by
                    FROM stock_category_removed_product p JOIN stock_import i ON i.id=p.import_id
                    WHERE p.vendor_group=? AND p.expires_at > statement_timestamp()
                    ORDER BY p.deleted_at DESC, p.id
                    """)) {
                s.setString(1, group);
                try (var r = s.executeQuery()) {
                    while (r.next()) result.add(new RemovedProduct(r.getObject(1, UUID.class), r.getObject(2, UUID.class),
                            r.getString(3), r.getString(4), r.getBigDecimal(5), r.getString(6), r.getString(7),
                            r.getTimestamp(8).toInstant().toString(), r.getTimestamp(9).toInstant().toString(), r.getString(10)));
                }
            }
            return result;
        });
    }

    public StockImport.Stored restoreProduct(String group, UUID historyId) throws SQLException {
        return db.writeTX(c -> {
            c.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            StockImportReferences.lock(c, group);
            try (var s = c.prepareStatement("""
                    SELECT p.import_id, p.sheet_id, p.month, p.pnk, p.lines, i.deleted_at
                    FROM stock_category_removed_product p JOIN stock_import i ON i.id=p.import_id
                    WHERE p.vendor_group=? AND p.id=? AND p.expires_at > statement_timestamp()
                    FOR UPDATE OF p, i
                    """)) {
                s.setString(1, group);
                s.setObject(2, historyId);
                try (var r = s.executeQuery()) {
                    if (!r.next()) throw new StockImportTable.NotFound();
                    if (r.getTimestamp("deleted_at") != null)
                        throw new StockImportTable.Conflict("Restabilește mai întâi dosarul din Importuri șterse.");
                    var importId = r.getObject("import_id", UUID.class);
                    var doc = StockImportTable.get(c, group, importId).document();
                    String pnk = r.getString("pnk");
                    if (doc.lines().stream().anyMatch(line -> pnk.equals(line.pnk())))
                        throw new StockImportTable.Conflict("Produsul există deja în importul " + doc.fields().get("reference") + ".");
                    int sheetId = r.getInt("sheet_id");
                    StockCategoryShipments.requireFreeSlot(c, group, sheetId, YearMonth.from(r.getDate("month").toLocalDate()), pnk);
                    StockCategoryShipments.assignProduct(c, group, sheetId, pnk, importId);
                    var lines = new ArrayList<>(doc.lines());
                    lines.addAll(List.of(JSON.fromJson(r.getString("lines"), StockImport.Line[].class)));
                    var restored = StockImportTable.save(c, group, doc.withLines(lines));
                    try (var clear = c.prepareStatement("DELETE FROM stock_category_removed_product WHERE id=?")) {
                        clear.setObject(1, historyId);
                        clear.executeUpdate();
                    }
                    return restored;
                }
            }
        });
    }

    public List<Entry> list(String group) throws SQLException {
        return db.readTX(c -> {
            StockImportTable.requireGroup(c, group);
            var result = new ArrayList<Entry>();
            try (var s = c.prepareStatement("SELECT " + ENTRY_COLUMNS + """
                    FROM stock_import WHERE vendor_group=? AND deleted_at IS NOT NULL AND expires_at > statement_timestamp()
                    ORDER BY deleted_at DESC, id
                    """)) {
                s.setString(1, group);
                try (var rows = s.executeQuery()) {
                    while (rows.next()) result.add(entry(rows));
                }
            }
            return List.copyOf(result);
        });
    }

    private static Entry entry(ResultSet r) throws SQLException {
        return new Entry(r.getObject("id", UUID.class), r.getLong("revision"), r.getString("reference"),
                r.getString("title"), r.getBigDecimal("units"), r.getString("deleted_by"),
                r.getTimestamp("deleted_at").toInstant().toString(), r.getTimestamp("expires_at").toInstant().toString(),
                r.getBoolean("finalized"));
    }

    public Entry delete(String group, UUID id, long revision, String employee) throws SQLException {
        return db.writeTX(c -> {
            c.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            StockImportReferences.lock(c, group);
            return delete(c, group, id, revision, employee);
        });
    }

    static Entry delete(Connection c, String group, UUID id, long revision, String employee) throws SQLException {
        if (employee == null || employee.isBlank()) throw new IllegalArgumentException("Lipsește utilizatorul.");
        try (var s = c.prepareStatement("""
                UPDATE stock_import SET deleted_by=?, deleted_at=statement_timestamp(),
                    expires_at=((statement_timestamp() AT TIME ZONE 'Europe/Bucharest') + interval '3 months')
                              AT TIME ZONE 'Europe/Bucharest', revision=revision+1
                WHERE vendor_group=? AND id=? AND revision=? AND deleted_at IS NULL
                RETURNING
                """ + ENTRY_COLUMNS)) {
            s.setString(1, employee);
            s.setString(2, group);
            s.setObject(3, id);
            s.setLong(4, revision);
            try (var rows = s.executeQuery()) {
                if (rows.next()) return entry(rows);
            }
        }
        throw transitionError(c, group, id);
    }

    public StockImport.Stored restore(String group, UUID id, long revision) throws SQLException {
        return db.writeTX(c -> {
            c.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            StockImportReferences.lock(c, group);
            StockCategoryShipments.assertRestorable(c, group, id);
            try (var s = c.prepareStatement("""
                    UPDATE stock_import SET deleted_by=NULL, deleted_at=NULL, expires_at=NULL, revision=revision+1
                    WHERE vendor_group=? AND id=? AND revision=? AND expires_at > statement_timestamp()
                    RETURNING tracking_reference_id
                    """)) {
                s.setString(1, group);
                s.setObject(2, id);
                s.setLong(3, revision);
                try (var rows = s.executeQuery()) {
                    if (!rows.next()) throw transitionError(c, group, id);
                    var tracking = rows.getObject("tracking_reference_id", UUID.class);
                    if (tracking != null) ImportTrackingTable.applyDelivery(c, tracking, id, false);
                }
            }
            return StockImportTable.get(c, group, id);
        });
    }

    private static RuntimeException transitionError(Connection c, String group, UUID id) throws SQLException {
        try (var s = c.prepareStatement("""
                SELECT 1 FROM stock_import WHERE vendor_group=? AND id=?
                    AND (expires_at IS NULL OR expires_at > statement_timestamp())
                """)) {
            s.setString(1, group);
            s.setObject(2, id);
            try (var rows = s.executeQuery()) {
                if (!rows.next()) return new StockImportTable.NotFound();
            }
        }
        return new StockImportTable.Conflict("Dosarul a fost modificat între timp. Reîncarcă registrul.");
    }

    static Set<String> purgedSources(Connection c, String group, String workbook, int tab) throws SQLException {
        var result = new HashSet<String>();
        try (var s = c.prepareStatement("""
                SELECT source_key FROM stock_import_deleted_source WHERE vendor_group=? AND source_book=? AND source_tab=?
                """)) {
            s.setString(1, group);
            s.setString(2, workbook);
            s.setInt(3, tab);
            try (var rows = s.executeQuery()) {
                while (rows.next()) result.add(rows.getString(1));
            }
        }
        return result;
    }

    public int purgeExpired() throws SQLException { return db.writeTX(StockImportTrash::purgeExpired); }

    static int purgeExpired(Connection c) throws SQLException {
        try (var s = c.prepareStatement("DELETE FROM stock_category_removed_product WHERE expires_at <= statement_timestamp()")) {
            s.executeUpdate();
        }
        // A replay of the worksheet or the original creation request must not recreate an expired dossier.
        var tracking = new HashSet<UUID>();
        int removed = 0;
        try (var s = c.prepareStatement("""
                WITH expired AS (
                    DELETE FROM stock_import WHERE deleted_at IS NOT NULL AND expires_at <= statement_timestamp()
                    RETURNING id, vendor_group, source_book, source_tab, source_key, create_request_id, tracking_reference_id
                ), remembered AS (
                    INSERT INTO stock_import_deleted_source(vendor_group, source_book, source_tab, source_key)
                    SELECT vendor_group, source_book, source_tab, source_key FROM expired WHERE source_book IS NOT NULL
                    ON CONFLICT DO NOTHING
                ), requests AS (
                    INSERT INTO stock_import_deleted_request(request_id)
                    SELECT create_request_id FROM expired WHERE create_request_id IS NOT NULL
                    UNION SELECT s.request_id FROM stock_category_shipment s JOIN expired e ON e.id=s.import_id
                    UNION SELECT s.request_id FROM stock_category_shipment_request s JOIN expired e ON e.id=s.import_id
                    ON CONFLICT DO NOTHING
                )
                SELECT tracking_reference_id FROM expired
                """); var rows = s.executeQuery()) {
            while (rows.next()) {
                removed++;
                var id = rows.getObject(1, UUID.class);
                if (id != null) tracking.add(id);
            }
        }
        if (!tracking.isEmpty()) {
            try (var s = c.prepareStatement("""
                    DELETE FROM stock_tracking_reference r WHERE id = ANY(?)
                    AND NOT EXISTS (SELECT 1 FROM stock_import i WHERE i.tracking_reference_id = r.id)
                    """)) {
                var ids = c.createArrayOf("uuid", tracking.toArray());
                try {
                    s.setArray(1, ids);
                    s.executeUpdate();
                } finally { ids.free(); }
            }
        }
        return removed;
    }
}
