package ro.sellfluence.db;

import ch.claudio.db.DB;
import com.google.gson.Gson;
import ro.sellfluence.db.StockCategoryReport.SourceProduct;
import ro.sellfluence.db.StockCategoryTable.ShipmentRequest;
import ro.sellfluence.db.StockCategoryTable.ShipmentResult;
import ro.sellfluence.db.StockImport.Document;
import ro.sellfluence.db.StockImport.Line;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** Product assignments in the category grid, with one planning month per transport. */
public final class StockCategoryShipments {
    private static final Gson JSON = new Gson();
    private static final ZoneId ZONE = ZoneId.of("Europe/Bucharest");
    private final DB db;

    public StockCategoryShipments(DB db) { this.db = db; }

    public record Option(UUID id, String reference, String title, long revision, boolean createdToday,
                         BigDecimal existingQuantity) {}
    public record Removal(String pnk, String month, UUID importId, Long revision) {}

    public List<Option> options(String group, int id, String pnk, String month) throws SQLException {
        return db.readTX(c -> {
            var selected = StockCategoryTable.productMonth(c, group, id, month, pnk);
            requirePlanningMonth(selected.month());
            var result = new ArrayList<Option>();
            try (var s = c.prepareStatement("""
                    SELECT i.id,i.fields->>'reference',i.fields->>'title',i.revision,
                           (i.created_at AT TIME ZONE 'Europe/Bucharest')::date =
                               (statement_timestamp() AT TIME ZONE 'Europe/Bucharest')::date AS today,
                           (SELECT coalesce(sum(l.quantity),0) FROM stock_import_line l
                            WHERE l.import_id=i.id AND l.pnk=? HAVING count(*)>0) AS existing_quantity
                    FROM stock_import i LEFT JOIN stock_category_shipment link ON link.import_id=i.id
                    WHERE i.vendor_group=? AND i.deleted_at IS NULL AND i.finalized_at IS NULL
                        AND (link.month IS NULL OR link.month=?)
                    ORDER BY today DESC NULLS LAST,i.register_position DESC
                    """)) {
                s.setString(1, pnk);
                s.setString(2, group);
                s.setObject(3, selected.month().atDay(1));
                try (var r = s.executeQuery()) {
                    while (r.next()) result.add(new Option(r.getObject(1, UUID.class), r.getString(2), r.getString(3),
                            r.getLong(4), r.getBoolean(5), r.getBigDecimal(6)));
                }
            }
            return List.copyOf(result);
        });
    }

    private static void requirePlanningMonth(YearMonth month) {
        if (month.isBefore(YearMonth.now(ZONE)))
            throw new IllegalArgumentException("Alege luna curentă sau o lună viitoare din categorie.");
    }

    ShipmentResult create(String group, int id, ShipmentRequest input, String actor) throws SQLException {
        if (input == null || input.requestId() == null || actor == null || actor.isBlank()
                || input.pnk() == null || input.pnk().isBlank())
            throw new IllegalArgumentException("Lipsesc produsul, identificatorul cererii sau angajatul.");
        boolean attach = input.importId() != null;
        if (attach != (input.revision() != null) || (attach && (input.revision() < 1 || input.reference() != null)))
            throw new IllegalArgumentException("Alege un dosar și revizia sa pentru atașare.");
        if ((!attach && input.quantity() == null) || (input.quantity() != null && input.quantity() <= 0))
            throw new IllegalArgumentException("Cantitatea transportului trebuie să fie un număr întreg pozitiv.");
        var month = StockCategoryReport.month(input.month());
        return db.writeTX(c -> {
            c.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            StockImportReferences.lock(c, group);
            var prior = replay(c, group, id, month, input, actor);
            if (prior != null) return prior;
            StockImportTable.rejectPurgedRequest(c, input.requestId());
            var selected = StockCategoryTable.productMonth(c, group, id, input.month(), input.pnk());
            requirePlanningMonth(month);
            requireFreeSlot(c, group, id, month, input.pnk());
            var doc = attach ? attach(c, group, month, selected.product(), input)
                    : newDossier(c, group, selected.product(), input);
            recordRequest(c, group, id, month, input, actor, doc.id());
            assignProduct(c, group, id, input.pnk(), doc.id());
            return new ShipmentResult(doc.id(), doc.fields().get("reference"));
        });
    }

    private static Document newDossier(Connection c, String group, SourceProduct product, ShipmentRequest input)
            throws SQLException {
        var fields = new HashMap<String, String>();
        fields.put("title", product.name());
        if (input.reference() != null) fields.put("reference", input.reference());
        if ("S".equals(group)) fields.put("vatRate", "0.21");
        var companies = StockImportTable.requireGroup(c, group).companies();
        if (product.company() != null && companies.contains(product.company())) fields.put("sellingCompany", product.company());
        else if (companies.size() == 1) fields.put("sellingCompany", companies.getFirst());
        var doc = new Document(null, 0, fields, List.of(line(product, input.quantity())), List.of(), List.of(), List.of());
        return StockImportTable.save(c, group, doc).document();
    }

    private static Line line(SourceProduct product, long quantity) {
        return new Line(null, product.name(), product.pnk(), BigDecimal.valueOf(quantity), null, null, null, null, null);
    }

    private static Document attach(Connection c, String group, YearMonth month, SourceProduct product, ShipmentRequest input)
            throws SQLException {
        var stored = StockImportTable.get(c, group, input.importId());
        var doc = stored.document();
        if (doc.revision() != input.revision() || stored.calculation().workflow().finalizedAt() != null)
            throw new StockImportTable.Conflict("Dosarul a fost modificat sau finalizat. Reîncarcă lista de importuri.");
        if (stored.plannedMonth() != null && !month.toString().equals(stored.plannedMonth()))
            throw new StockImportTable.Conflict("Dosarul este planificat pentru luna " + stored.plannedMonth() + ".");
        boolean present = doc.lines().stream().anyMatch(l -> input.pnk().equals(l.pnk()));
        if (present != (input.quantity() == null))
            throw new IllegalArgumentException(present ? "Preia cantitatea deja înregistrată în dosar."
                    : "Introdu cantitatea produsului pentru acest dosar.");
        if (present) {
            // Adopting existing lines changes their planning metadata and must invalidate stale dossier revisions.
            try (var s = c.prepareStatement("""
                    UPDATE stock_import SET revision=revision+1
                    WHERE vendor_group=? AND id=? AND revision=? AND deleted_at IS NULL AND finalized_at IS NULL
                    """)) {
                s.setString(1, group);
                s.setObject(2, doc.id());
                s.setLong(3, doc.revision());
                if (s.executeUpdate() != 1) throw new StockCategoryTable.Conflict();
            }
            return doc.version(doc.id(), doc.revision() + 1);
        }
        var lines = new ArrayList<>(doc.lines());
        lines.add(line(product, input.quantity()));
        return StockImportTable.save(c, group, doc.withLines(lines)).document();
    }

    static void assignProduct(Connection c, String group, int sheetId, String pnk, UUID importId) throws SQLException {
        try (var s = c.prepareStatement("""
                INSERT INTO stock_category_receipt_product(import_id,pnk,vendor_group,sheet_id) VALUES (?,?,?,?)
                ON CONFLICT (import_id,pnk) DO UPDATE SET sheet_id=excluded.sheet_id
                """)) {
            s.setObject(1, importId);
            s.setString(2, pnk);
            s.setString(3, group);
            s.setInt(4, sheetId);
            s.executeUpdate();
        }
    }

    private static void recordRequest(Connection c, String group, int id, YearMonth month, ShipmentRequest input,
                                      String actor, UUID importId) throws SQLException {
        // The anchor owns the month. Adopting another product never makes a second register row for this dossier.
        try (var s = c.prepareStatement("""
                INSERT INTO stock_category_shipment(request_id,import_id,vendor_group,sheet_id,month,pnk,requested_quantity,
                    created_by,requested_reference,legacy_category)
                VALUES (?,?,?,?,?,?,?,?,?,FALSE) ON CONFLICT (import_id) DO NOTHING
                """)) {
            s.setObject(1, input.requestId());
            s.setObject(2, importId);
            s.setString(3, group);
            s.setInt(4, id);
            s.setObject(5, month.atDay(1));
            s.setString(6, input.pnk());
            s.setObject(7, input.quantity());
            s.setString(8, actor);
            s.setString(9, input.reference());
            s.executeUpdate();
        }
        try (var s = c.prepareStatement("""
                INSERT INTO stock_category_shipment_request(request_id,import_id,vendor_group,sheet_id,month,pnk,quantity,
                    created_by,reference,target_revision) VALUES (?,?,?,?,?,?,?,?,?,?)
                """)) {
            s.setObject(1, input.requestId());
            s.setObject(2, importId);
            s.setString(3, group);
            s.setInt(4, id);
            s.setObject(5, month.atDay(1));
            s.setString(6, input.pnk());
            s.setObject(7, input.quantity());
            s.setString(8, actor);
            s.setString(9, input.reference());
            s.setObject(10, input.revision());
            s.executeUpdate();
        }
    }

    private static ShipmentResult replay(Connection c, String group, int id, YearMonth month, ShipmentRequest input,
                                         String actor) throws SQLException {
        var key = input.requestId();
        try (var lock = c.prepareStatement("SELECT pg_advisory_xact_lock(?)")) {
            lock.setLong(1, key.getMostSignificantBits() ^ key.getLeastSignificantBits());
            lock.execute();
        }
        try (var s = c.prepareStatement("""
                SELECT q.*,i.fields->>'reference' AS current_reference,i.deleted_at,
                       EXISTS (SELECT 1 FROM stock_import_line l WHERE l.import_id=q.import_id AND l.pnk=q.pnk) AS present
                FROM stock_category_shipment_request q JOIN stock_import i ON i.id=q.import_id
                WHERE q.request_id=?
                """)) {
            s.setObject(1, key);
            try (var r = s.executeQuery()) {
                if (!r.next()) return null;
                var importId = r.getObject("import_id", UUID.class);
                if (!group.equals(r.getString("vendor_group")) || id != r.getInt("sheet_id")
                        || !month.atDay(1).equals(r.getObject("month", LocalDate.class))
                        || !input.pnk().equals(r.getString("pnk")) || !Objects.equals(input.quantity(), r.getObject("quantity", Long.class))
                        || !actor.equals(r.getString("created_by")) || !Objects.equals(input.reference(), r.getString("reference"))
                        || !Objects.equals(input.revision(), r.getObject("target_revision", Long.class))
                        || (input.importId() != null && !importId.equals(input.importId())))
                    throw new StockCategoryTable.Conflict();
                if (r.getTimestamp("deleted_at") != null || !r.getBoolean("present")) throw StockImportTable.deletedRequest();
                return new ShipmentResult(importId, r.getString("current_reference"));
            }
        }
    }

    private static final String WORKSHEET_QUANTITY = """
            SELECT coalesce(o.planned_imports,(p->'months'->?->>'imports')::numeric,0) AS quantity
            FROM stock_category cat CROSS JOIN LATERAL jsonb_array_elements(cat.source->'products') p
            LEFT JOIN stock_category_observation o ON o.vendor_group=cat.vendor_group AND o.sheet_id=cat.sheet_id
                AND o.pnk=p->>'pnk' AND o.month=?
            WHERE cat.vendor_group=? AND p->>'pnk'=?
            """;

    static BigDecimal sheetQuantity(Connection c, String group, int id, YearMonth month, String pnk) throws SQLException {
        try (var s = c.prepareStatement(WORKSHEET_QUANTITY + " AND cat.sheet_id=?")) {
            s.setString(1, month.toString());
            s.setObject(2, month.atDay(1));
            s.setString(3, group);
            s.setString(4, pnk);
            s.setInt(5, id);
            try (var r = s.executeQuery()) { return r.next() ? r.getBigDecimal(1) : BigDecimal.ZERO; }
        }
    }

    /** Serialize register edits, sheet overrides and restoration with the same group lock as reference allocation. */
    static void requireFreeSlot(Connection c, String group, int sheetId, YearMonth month, String pnk) throws SQLException {
        StockImportReferences.lock(c, group);
        try (var s = c.prepareStatement("""
                SELECT i.fields->>'reference' FROM stock_category_receipt_scope scope
                JOIN stock_import i ON i.id=scope.import_id AND i.deleted_at IS NULL
                WHERE scope.vendor_group=? AND scope.month=? AND scope.pnk=?
                    AND EXISTS (SELECT 1 FROM stock_import_line l WHERE l.import_id=i.id AND l.pnk=scope.pnk)
                ORDER BY (scope.sheet_id=?) DESC,i.register_position DESC LIMIT 1
                """)) {
            s.setString(1, group);
            s.setObject(2, month.atDay(1));
            s.setString(3, pnk);
            s.setInt(4, sheetId);
            try (var r = s.executeQuery()) {
                if (r.next()) throw new StockImportTable.Conflict("Produsul " + pnk + " are deja importul "
                        + r.getString(1) + " în " + month + ".");
            }
        }
        try (var s = c.prepareStatement("SELECT 1 FROM (" + WORKSHEET_QUANTITY + ") q WHERE quantity>0 LIMIT 1")) {
            s.setString(1, month.toString());
            s.setObject(2, month.atDay(1));
            s.setString(3, group);
            s.setString(4, pnk);
            try (var r = s.executeQuery()) {
                if (r.next()) throw new StockImportTable.Conflict("Produsul " + pnk
                        + " are deja un import din foaie în " + month + ".");
            }
        }
    }

    public Map<String, Boolean> remove(String group, int id, Removal input, String actor) throws SQLException {
        if (input == null || input.importId() == null || input.revision() == null || input.revision() < 1
                || actor == null || actor.isBlank()) throw new IllegalArgumentException("Lipsesc dosarul, revizia sau angajatul.");
        return db.writeTX(c -> {
            c.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            StockImportReferences.lock(c, group);
            var selected = StockCategoryTable.productMonth(c, group, id, input.month(), input.pnk());
            try (var s = c.prepareStatement("""
                    SELECT 1 FROM stock_category_receipt_scope
                    WHERE vendor_group=? AND sheet_id=? AND month=? AND pnk=? AND import_id=?
                    """)) {
                s.setString(1, group);
                s.setInt(2, id);
                s.setObject(3, selected.month().atDay(1));
                s.setString(4, input.pnk());
                s.setObject(5, input.importId());
                try (var r = s.executeQuery()) { if (!r.next()) throw new StockCategoryTable.NotFound(); }
            }
            var doc = StockImportTable.get(c, group, input.importId()).document();
            if (doc.revision() != input.revision()) throw new StockCategoryTable.Conflict();
            var removed = new ArrayList<Line>();
            var keep = new ArrayList<Line>();
            for (var line : doc.lines()) {
                if (input.pnk().equals(line.pnk())) removed.add(line);
                else keep.add(line);
            }
            if (removed.isEmpty()) throw new StockCategoryTable.Conflict();
            if (keep.isEmpty()) {
                StockImportTrash.delete(c, group, doc.id(), doc.revision(), actor);
            } else {
                StockImportTable.save(c, group, doc.withLines(keep));
                try (var s = c.prepareStatement("""
                        INSERT INTO stock_category_removed_product(id,import_id,vendor_group,sheet_id,month,pnk,model,
                            quantity,lines,deleted_by) VALUES (?,?,?,?,?,?,?,?,?::jsonb,?)
                        """)) {
                    s.setObject(1, UUID.randomUUID());
                    s.setObject(2, doc.id());
                    s.setString(3, group);
                    s.setInt(4, id);
                    s.setObject(5, selected.month().atDay(1));
                    s.setString(6, input.pnk());
                    s.setString(7, selected.product().name());
                    s.setBigDecimal(8, removed.stream().map(Line::quantity).filter(Objects::nonNull)
                            .reduce(BigDecimal.ZERO, BigDecimal::add));
                    s.setString(9, JSON.toJson(removed));
                    s.setString(10, actor);
                    s.executeUpdate();
                }
            }
            return Map.of("ok", true);
        });
    }

    static void assertRestorable(Connection c, String group, UUID importId) throws SQLException {
        StockImportReferences.lock(c, group);
        try (var s = c.prepareStatement("""
                SELECT DISTINCT scope.sheet_id,scope.month,scope.pnk FROM stock_category_receipt_scope scope
                JOIN stock_import i ON i.id=scope.import_id
                JOIN stock_import_line l ON l.import_id=i.id AND l.pnk=scope.pnk
                WHERE i.vendor_group=? AND i.id=? AND i.deleted_at IS NOT NULL AND i.expires_at>statement_timestamp()
                """)) {
            s.setString(1, group);
            s.setObject(2, importId);
            try (var r = s.executeQuery()) {
                while (r.next()) requireFreeSlot(c, group, r.getInt(1), YearMonth.from(r.getObject(2, LocalDate.class)),
                        r.getString(3));
            }
        }
    }

    /** Direct changes in the register must observe the same occupancy rule for newly activated assignments. */
    static void checkAddedLines(Connection c, String group, Document previous, Document incoming) throws SQLException {
        if (previous == null || incoming.id() == null) return;
        var added = new HashSet<String>();
        for (var line : incoming.lines()) if (line.pnk() != null && !line.pnk().isBlank()) added.add(line.pnk());
        previous.lines().forEach(l -> added.remove(l.pnk()));
        if (added.isEmpty()) return;
        try (var s = c.prepareStatement("""
                SELECT p.sheet_id,a.month FROM stock_category_receipt_product p
                JOIN stock_category_shipment a ON a.import_id=p.import_id WHERE p.import_id=? AND p.pnk=?
                UNION
                SELECT a.sheet_id,a.month FROM stock_category_shipment a
                JOIN stock_category c ON c.vendor_group=a.vendor_group AND c.sheet_id=a.sheet_id
                WHERE a.import_id=? AND a.legacy_category AND EXISTS
                   (SELECT 1 FROM jsonb_array_elements(c.source->'products') p WHERE p->>'pnk'=?)
                """)) {
            for (String pnk : added) {
                s.setObject(1, incoming.id());
                s.setString(2, pnk);
                s.setObject(3, incoming.id());
                s.setString(4, pnk);
                try (var r = s.executeQuery()) {
                    while (r.next()) requireFreeSlot(c, group, r.getInt(1), YearMonth.from(r.getObject(2, LocalDate.class)), pnk);
                }
            }
        }
    }
}
