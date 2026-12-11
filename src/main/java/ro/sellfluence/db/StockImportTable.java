package ro.sellfluence.db;

import ch.claudio.db.DB;
import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import ro.sellfluence.db.StockImport.*;
import ro.sellfluence.tracking.ImportTrackingReference;

import java.lang.reflect.Type;
import java.math.BigDecimal;
import java.sql.*;
import java.time.LocalDate;
import java.util.*;

import static ro.sellfluence.db.StockImportCosts.calculate;
import static ro.sellfluence.db.StockImportCosts.date;

/** Repository for group-owned import aggregates. Every child write runs in its parent's transaction. */
public final class StockImportTable {
    private static final Gson GSON = new Gson();
    private static final Type FIELDS = new TypeToken<Map<String,String>>() {}.getType();
    private final DB db;

    public StockImportTable(DB db) { this.db = db; }

    public StockImportTrash trash() { return new StockImportTrash(db); }

    public String nextReference(String group) throws SQLException {
        return db.readTX(c -> {
            requireGroup(c,group);
            return StockImportReferences.next(c,group);
        });
    }

    public static class NotFound extends IllegalArgumentException {
        public NotFound() { super("Importul nu a fost găsit în grupul selectat."); }
    }
    public static class Conflict extends IllegalStateException {
        public Conflict(String message) { super(message); }
    }

    public List<Group> groups() throws SQLException { return db.readTX(StockImportTable::groups); }
    public List<CatalogProduct> products(String group) throws SQLException { return db.readTX(c -> products(c, group)); }
    public List<Summary> list(String group) throws SQLException { return db.readTX(c -> list(c, group)); }
    public Stored get(String group, UUID id) throws SQLException { return db.readTX(c -> get(c, group, id)); }
    public Stored preview(String group, Document doc) throws SQLException {
        return db.readTX(c -> preview(c, group, doc));
    }
    public Stored save(String group, Document doc) throws SQLException {
        return createOrSave(group,doc,null);
    }

    public Stored create(String group, Document doc, UUID requestId) throws SQLException {
        if (doc == null || doc.id() != null || doc.revision() != 0)
            throw new IllegalArgumentException("Un import nou trebuie să aibă revizia 0 și să nu aibă un ID.");
        return createOrSave(group,doc,requestId);
    }

    private Stored createOrSave(String group, Document doc, UUID requestId) throws SQLException {
        return writeTransaction(c -> {
            c.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            StockImportReferences.lock(c,group);
            if (requestId == null) return saveWithGroupLocked(c,group,doc);
            byte[] fingerprint;
            try (var s = c.prepareStatement("SELECT sha256(convert_to((?::jsonb)::text,'UTF8'))")) {
                s.setString(1,GSON.toJson(doc));
                try (var r = s.executeQuery()) { r.next(); fingerprint = r.getBytes(1); }
            }
            try (var s = c.prepareStatement("""
                    SELECT id,vendor_group,create_request_hash,deleted_at FROM stock_import WHERE create_request_id=?
                    """)) {
                s.setObject(1,requestId);
                try (var r = s.executeQuery()) {
                    if (r.next()) {
                        if (!group.equals(r.getString("vendor_group")) || !Arrays.equals(fingerprint,r.getBytes("create_request_hash")))
                            throw new Conflict("Această cerere a fost folosită pentru alt import.");
                        if (r.getTimestamp("deleted_at") != null) throw deletedRequest();
                        return get(c,group,r.getObject("id",UUID.class));
                    }
                }
            }
            rejectPurgedRequest(c,requestId);
            var saved = saveWithGroupLocked(c,group,doc);
            try (var s = c.prepareStatement("UPDATE stock_import SET create_request_id=?,create_request_hash=? WHERE id=?")) {
                s.setObject(1,requestId);
                s.setBytes(2,fingerprint);
                s.setObject(3,saved.document().id());
                s.executeUpdate();
            }
            return saved;
        });
    }

    static Conflict deletedRequest() {
        return new Conflict("Importul creat prin această cerere a fost șters.");
    }

    static void rejectPurgedRequest(Connection c, UUID key) throws SQLException {
        try (var s = c.prepareStatement("SELECT 1 FROM stock_import_deleted_request WHERE request_id=?")) {
            s.setObject(1,key);
            try (var r = s.executeQuery()) { if (r.next()) throw deletedRequest(); }
        }
    }

    public Stored setFinalized(String group, UUID id, long revision, String employee, boolean finalize) throws SQLException {
        return writeTransaction(c -> setFinalized(c, group, id, revision, employee, finalize));
    }

    private Stored writeTransaction(DB.TxFunction<Stored> action) throws SQLException {
        try {
            return db.writeTX(action);
        } catch (SQLException e) {
            if ("23505".equals(e.getSQLState()) || "40001".equals(e.getSQLState()))
                throw new Conflict("Referință duplicată sau modificare simultană. Reîncărcați registrul.");
            throw e;
        }
    }

    public static List<Group> groups(Connection c) throws SQLException {
        var result = new TreeMap<String,List<String>>();
        try (var s = c.prepareStatement("""
                SELECT DISTINCT btrim(vendor_group), NULLIF(btrim(company_name),'') FROM vendor
                WHERE btrim(vendor_group) <> '' ORDER BY 1,2
                """); var r = s.executeQuery()) {
            while (r.next()) {
                var companies = result.computeIfAbsent(r.getString(1), _ -> new ArrayList<>());
                if (r.getString(2) != null) companies.add(r.getString(2));
            }
        }
        return result.entrySet().stream().map(e -> new Group(e.getKey(), List.copyOf(e.getValue()))).toList();
    }

    static Group requireGroup(Connection c, String group) throws SQLException {
        return groups(c).stream().filter(g -> g.key().equals(group)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Grupul selectat nu există."));
    }

    private static final List<String> MODES = List.of("AIR","RAIL","SEA","TRUCK");

    public static List<CatalogProduct> products(Connection c, String group) throws SQLException {
        requireGroup(c, group);
        var columns = new ArrayList<String>();
        for (var mode : MODES) {
            var prefix = "p." + mode.toLowerCase(Locale.ROOT) + "_transport_";
            columns.add(prefix + "pcs_per_carton");
            columns.add(prefix + "kg_per_carton");
            columns.add(prefix + "volume_m3_per_carton");
        }
        var sql = "SELECT p.product_code, p.name, p.model, p.emag_pnk, p.import_tax, " + String.join(",", columns)
                + " FROM product p JOIN vendor v ON v.id=p.vendor WHERE btrim(v.vendor_group)=? ORDER BY p.product_code";
        var result = new ArrayList<CatalogProduct>();
        try (var s = c.prepareStatement(sql)) {
            s.setString(1, group);
            try (var r = s.executeQuery()) {
                while (r.next()) {
                    var packing = new LinkedHashMap<String,Packing>();
                    int index = 6;
                    for (String mode : MODES) {
                        packing.put(mode, new Packing(r.getBigDecimal(index++),r.getBigDecimal(index++),r.getBigDecimal(index++)));
                    }
                    result.add(new CatalogProduct(r.getString(1),r.getString(2),r.getString(3),r.getString(4),
                            r.getBigDecimal(5), Map.copyOf(packing)));
                }
            }
        }
        return List.copyOf(result);
    }

    public static List<Summary> list(Connection c, String group) throws SQLException {
        requireGroup(c, group);
        var lines = productLines(c, group, null);
        var transfers = payments(c, group, null);
        var tracking = ImportTrackingTable.views(c, group);
        var result = new ArrayList<Summary>();
        try (var s = c.prepareStatement("""
                SELECT id,revision,fields,units,eta,total_ron,finalized_by,finalized_at,
                       to_char(s.month,'YYYY-MM') AS planned_month
                FROM stock_import i LEFT JOIN stock_category_shipment s ON s.import_id=i.id
                WHERE i.vendor_group=? AND i.deleted_at IS NULL
                ORDER BY i.register_position DESC
                """)) {
            s.setString(1, group);
            try (var r = s.executeQuery()) {
                while (r.next()) {
                    UUID id = r.getObject("id", UUID.class);
                    Map<String,String> fields = GSON.fromJson(r.getString("fields"), FIELDS);
                    var document = new Document(id, r.getLong("revision"), fields, lines.get(id), transfers.get(id),
                            List.of(), List.of());
                    var workflow = calculate(document, r.getString("finalized_by"), finalizedAt(r)).workflow();
                    result.add(new Summary(id, document.revision(), fields.get("title"), fields.get("reference"),
                            fields.get("sellingCompany"), fields.get("orderDate"), fields.get("status"), fields.get("method"),
                            r.getBigDecimal("units"), fields.get("arrivalDate"), r.getString("eta"),
                            r.getBigDecimal("total_ron"), workflow, tracking.get(id), r.getString("planned_month")));
                }
            }
        }
        return List.copyOf(result);
    }

    record LotDossier(Document document, long registerPosition, LocalDate plannedMonth,
                      LocalDate transitEta, boolean arrivalLocked, Set<String> assignedPnks) {}

    /** The costing input must retain the other lines and payments from a matching shipment. */
    static List<LotDossier> readLotDossiers(Connection c, String group) throws SQLException {
        var lines = productLines(c, group, null);
        var transfers = payments(c, group, null);
        var result = new ArrayList<LotDossier>();
        try (var s = c.prepareStatement("""
                SELECT i.id, i.revision, i.fields, i.register_position, i.eta, i.tracking_arrival_locked, s.month,
                       ARRAY(SELECT DISTINCT scope.pnk FROM stock_category_receipt_scope scope
                             WHERE scope.import_id = i.id AND scope.vendor_group = i.vendor_group) AS assigned_pnks
                FROM stock_import i LEFT JOIN stock_category_shipment s ON s.import_id = i.id
                WHERE i.vendor_group = ? AND i.deleted_at IS NULL
                """)) {
            s.setString(1, group);
            try (var r = s.executeQuery()) {
                while (r.next()) {
                    var id = r.getObject("id", UUID.class);
                    var fields = GSON.<Map<String, String>>fromJson(r.getString("fields"), FIELDS);
                    var document = new Document(id, r.getLong("revision"), fields, lines.get(id), transfers.get(id),
                            List.of(), List.of());
                    var array = r.getArray("assigned_pnks");
                    Set<String> assigned;
                    try {
                        assigned = Set.copyOf(Arrays.asList((String[]) array.getArray()));
                    } finally {
                        array.free();
                    }
                    result.add(new LotDossier(document, r.getLong("register_position"), r.getObject("month", LocalDate.class),
                            r.getObject("eta", LocalDate.class), r.getBoolean("tracking_arrival_locked"), assigned));
                }
            }
        }
        return List.copyOf(result);
    }

    @FunctionalInterface private interface Row<T> { T read(ResultSet r) throws SQLException; }

    private static String finalizedAt(ResultSet row) throws SQLException {
        var timestamp = row.getTimestamp("finalized_at");
        return timestamp == null ? null : timestamp.toInstant().toString();
    }

    // Both the register and the editor use the same product and payment snapshots. Read an entire
    // group's children in two round trips; list rendering never issues a query per shipment.
    private static Map<UUID,List<Line>> productLines(Connection c, String group, UUID id) throws SQLException {
        return groupedChildren(c, group, id, "stock_import_line",
                "product_code,model,pnk,quantity,unit_usd,pieces_per_carton,kg_per_carton,m3_per_carton,duty_rate",
                r -> new Line(r.getString(1),r.getString(2),r.getString(3),r.getBigDecimal(4),r.getBigDecimal(5),
                        r.getBigDecimal(6),r.getBigDecimal(7),r.getBigDecimal(8),r.getBigDecimal(9)));
    }

    private static Map<UUID,List<Transfer>> payments(Connection c, String group, UUID id) throws SQLException {
        return groupedChildren(c, group, id, "stock_import_transfer", "kind,transfer_date,reference,ron,usd,rate",
                r -> new Transfer(r.getString(1),r.getString(2),r.getString(3),r.getBigDecimal(4),
                        r.getBigDecimal(5),r.getBigDecimal(6)));
    }

    private static <T> Map<UUID,List<T>> groupedChildren(Connection c, String group, UUID id, String table,
                                                          String columns, Row<T> read) throws SQLException {
        var result = new HashMap<UUID,List<T>>();
        String sql = "SELECT " + columns + ",import_id FROM " + table +
                " JOIN stock_import i ON i.id=import_id WHERE i.vendor_group=? AND i.deleted_at IS NULL" + (id == null ? "" : " AND i.id=?") +
                " ORDER BY import_id,position";
        try (var s = c.prepareStatement(sql)) {
            s.setString(1,group);
            if (id != null) s.setObject(2,id);
            try (var r = s.executeQuery()) {
                while (r.next()) result.computeIfAbsent(r.getObject("import_id",UUID.class),
                        _ -> new ArrayList<>()).add(read.read(r));
            }
        }
        return result;
    }
    private static <T> List<T> children(Connection c, UUID id, String sql, Row<T> row) throws SQLException {
        var result = new ArrayList<T>();
        try (var s = c.prepareStatement(sql)) {
            s.setObject(1,id);
            try (var r = s.executeQuery()) {
                while (r.next()) result.add(row.read(r));
            }
        }
        return result;
    }

    public static Stored get(Connection c, String group, UUID id) throws SQLException {
        final long revision;
        final Map<String,String> fields;
        final String employee, confirmationTime, plannedMonth;
        try (var s = c.prepareStatement("""
                SELECT revision,fields,finalized_by,finalized_at,to_char(s.month,'YYYY-MM') AS planned_month
                FROM stock_import i LEFT JOIN stock_category_shipment s ON s.import_id=i.id
                WHERE i.vendor_group=? AND i.id=? AND i.deleted_at IS NULL
                """)) {
            s.setString(1,group);
            s.setObject(2,id);
            try (var r = s.executeQuery()) {
                if (!r.next()) throw new NotFound();
                revision = r.getLong(1);
                fields = GSON.fromJson(r.getString(2), FIELDS);
                employee = r.getString("finalized_by");
                confirmationTime = finalizedAt(r);
                plannedMonth = r.getString("planned_month");
            }
        }
        var lines = productLines(c,group,id).get(id);
        var transfers = payments(c,group,id).get(id);
        var taric = children(c,id,"""
                SELECT code,net_kg,gross_kg,quantity FROM stock_import_taric WHERE import_id=? ORDER BY position
                """, r -> new Taric(r.getString(1),r.getBigDecimal(2),r.getBigDecimal(3),r.getBigDecimal(4)));
        var invoices = children(c,id,"""
                SELECT kind,reference FROM stock_import_invoice WHERE import_id=? ORDER BY position
                """, r -> new Invoice(r.getString(1),r.getString(2)));
        var doc = new Document(id,revision,fields,lines,transfers,taric,invoices);
        var tracking = ImportTrackingReference.enrolled(fields) ? ImportTrackingTable.view(c, id) : null;
        return new Stored(doc,calculate(doc, employee, confirmationTime), tracking, plannedMonth);
    }

    private static boolean blank(String value) { return value == null || value.isBlank(); }
    private static void nonnegative(BigDecimal... values) {
        for (var v : values)
            if (v != null && (v.signum() < 0 || v.precision() > 50 || Math.abs((long)v.scale()) > 50))
                throw new IllegalArgumentException("Cantitățile și sumele trebuie să fie numere pozitive sau zero.");
    }

    private static void validate(Document doc, boolean requireReference) {
        if (doc == null) throw new IllegalArgumentException("Lipsesc datele importului.");
        if (requireReference && blank(doc.fields().get("reference")))
            throw new IllegalArgumentException("Completați referința importului.");
        if (doc.lines().size() > 10000 || doc.transfers().size() > 10000 || doc.taric().size() > 10000)
            throw new IllegalArgumentException("Prea multe poziții într-un singur import.");
        for (var dateKey : List.of("orderDate","shipDate","arrivalDate","dviDate")) date(doc.fields().get(dateKey));
        for (var key : List.of("purchaseRate","freightRate","freightUsd","freightRon","vatRate","densityThreshold","transitDays")) {
            var v = StockImportCosts.decimal(doc.fields(), key);
            nonnegative(v);
            if ("transitDays".equals(key) && v != null && (v.stripTrailingZeros().scale() > 0 || v.compareTo(BigDecimal.valueOf(36500)) > 0))
                throw new IllegalArgumentException("Durata transportului trebuie să fie un număr întreg de zile.");
        }
        for (var line : doc.lines()) {
            // Discount and correction lines have signed quantities and a positive unit price.
            nonnegative(line.quantity() == null ? null : line.quantity().abs(), line.unitUsd(), line.piecesPerCarton(),
                    line.kgPerCarton(), line.m3PerCarton(), line.dutyRate());
        }
        for (var t : doc.transfers()) {
            if (!Set.of("purchase","freight","duty","vat").contains(Objects.toString(t.kind(),"")))
                throw new IllegalArgumentException("Tip de transfer nevalid.");
            date(t.date());
            // Refunds and payment corrections retain their signed amounts in each currency.
            nonnegative(t.usd() == null ? null : t.usd().abs(), t.ron() == null ? null : t.ron().abs(), t.rate());
            if (t.rate() != null && t.rate().signum() == 0) throw new IllegalArgumentException("Cursul trebuie să fie pozitiv.");
        }
        for (var t : doc.taric()) nonnegative(t.netKg(),t.grossKg(),t.quantity());
        for (var i : doc.invoices()) {
            if (!Set.of("purchase","freight").contains(Objects.toString(i.kind(),"")) || blank(i.reference()))
                throw new IllegalArgumentException("Completați tipul și numărul facturii.");
        }
    }

    private static void validateMembership(Connection c, Group group, Document doc, Document existing) throws SQLException {
        var company = doc.fields().get("sellingCompany");
        if (!blank(company) && !group.companies().contains(company)
                && (existing == null || !company.equals(existing.fields().get("sellingCompany"))))
            throw new IllegalArgumentException("Firma selectată nu aparține grupului.");
        var accepted = new HashSet<String>();
        if (existing != null) existing.lines().forEach(line -> accepted.add(line.productCode()));
        var codes = doc.lines().stream().map(Line::productCode).filter(code -> !blank(code) && !accepted.contains(code))
                .distinct().toArray(String[]::new);
        if (codes.length == 0) return;
        try (var s = c.prepareStatement("""
                SELECT 1 FROM product p LEFT JOIN vendor v ON v.id=p.vendor
                WHERE btrim(v.vendor_group) IS DISTINCT FROM ? AND p.product_code=ANY(?) LIMIT 1
                """)) {
            s.setString(1, group.key());
            var array = c.createArrayOf("text", codes);
            try {
                s.setArray(2,array);
                try (var r = s.executeQuery()) {
                    if (r.next())
                        throw new IllegalArgumentException("Produsul nu aparține catalogului grupului.");
                }
            } finally { array.free(); }
        }
    }

    public static Stored preview(Connection c, String group, Document doc) throws SQLException {
        validate(doc,false);
        var allowed = requireGroup(c,group);
        var existing = doc.id() == null ? null : get(c,group,doc.id());
        validateMembership(c,allowed,doc,existing == null ? null : existing.document());
        var snapshot = StockImportCosts.snapshot(doc);
        if (existing != null && existing.calculation().workflow().finalizedAt() != null) return existing;
        return new Stored(snapshot,calculate(snapshot));
    }

    public static Stored save(Connection c, String group, Document doc) throws SQLException {
        if (c.getAutoCommit()) throw new SQLException("Import writes require a transaction.");
        StockImportReferences.lock(c,group);
        return saveWithGroupLocked(c,group,doc);
    }

    private static Stored saveWithGroupLocked(Connection c, String group, Document doc) throws SQLException {
        validate(doc,false);
        var allowed = requireGroup(c,group);
        var existing = doc.id() == null ? null : get(c,group,doc.id());
        if (existing != null && existing.calculation().workflow().finalizedAt() != null)
            throw new Conflict("Redeschideți dosarul înainte de a-l modifica.");
        validateMembership(c,allowed,doc,existing == null ? null : existing.document());
        if ((existing == null ? 0 : existing.document().revision()) != doc.revision())
            throw new Conflict("Alt utilizator a modificat acest import. Reîncărcați datele.");
        if (existing != null && existing.plannedMonth() != null)
            StockCategoryShipments.checkAddedLines(c, group, existing.document(), doc);
        doc = StockImportReferences.assign(c,group,doc);
        var ref = ImportTrackingReference.enrolled(doc.fields()) ? ImportTrackingReference.from(doc.fields()) : null;
        var saved = write(c,group,doc,existing == null ? null : existing.plannedMonth());
        if (ref == null && (existing == null || !ImportTrackingReference.enrolled(existing.document().fields())))
            return saved;
        var previousArrival = existing == null ? null : existing.document().fields().get("arrivalDate");
        var arrival = doc.fields().get("arrivalDate");
        // Stopping updates on the same shipment keeps its confirmed receipt in the import.
        if (ref == null && !blank(arrival) && sameShipment(existing.document(), doc)) previousArrival = null;
        ImportTrackingTable.noteArrivalEdit(c, saved.document().id(), previousArrival, arrival);
        ImportTrackingTable.bind(c, saved.document().id(), ref);
        return get(c, group, saved.document().id());
    }

    private static boolean sameShipment(Document previous, Document current) {
        try {
            return ImportTrackingReference.from(previous.fields()).equals(ImportTrackingReference.from(current.fields()));
        } catch (IllegalArgumentException incompleteReference) {
            return false;
        }
    }

    private static Stored write(Connection c, String group, Document doc, String plannedMonth) throws SQLException {
        doc = StockImportCosts.snapshot(doc);
        var result = calculate(doc);
        boolean create = doc.id() == null;
        var saved = doc.version(create ? UUID.randomUUID() : doc.id(),doc.revision()+1);
        String sql = create ? """
                INSERT INTO stock_import(fields,units,eta,total_ron,id,vendor_group,revision) VALUES (?::jsonb,?,?,?,?,?,1)
                """ : """
                UPDATE stock_import SET fields=?::jsonb,units=?,eta=?,total_ron=?,revision=revision+1
                WHERE id=? AND vendor_group=? AND revision=? AND deleted_at IS NULL AND finalized_at IS NULL
                """;
        try (var s = c.prepareStatement(sql)) {
            s.setString(1,GSON.toJson(doc.fields()));
            s.setBigDecimal(2,result.totals().get("units"));
            s.setObject(3,date(result.eta()));
            s.setBigDecimal(4,result.totals().get("totalRon"));
            s.setObject(5,saved.id());
            s.setString(6,group);
            if (!create) s.setLong(7,doc.revision());
            if (s.executeUpdate() != 1) throw new Conflict("Importul a fost modificat simultan.");
        }
        writeChildren(c,saved,create);
        return new Stored(saved,result,null,plannedMonth);
    }

    static Stored setFinalized(Connection c, String group, UUID id, long revision, String employee, boolean finalize)
            throws SQLException {
        if (c.getAutoCommit()) throw new SQLException("Workflow changes require a transaction.");
        if (blank(employee) || revision < 1) throw new IllegalArgumentException("Lipsesc angajatul sau revizia dosarului.");
        var existing = get(c, group, id);
        if (existing.document().revision() != revision)
            throw new Conflict("Alt utilizator a modificat acest import. Reîncărcați datele.");
        var workflow = existing.calculation().workflow();
        if (finalize == (workflow.finalizedAt() != null)) throw new Conflict("Starea dosarului s-a schimbat.");
        if (finalize && !StockImportWorkflow.READY.equals(workflow.state()))
            throw new IllegalArgumentException("Dosarul trebuie să fie livrat și complet pentru finalizare.");

        String sql = finalize
                ? "UPDATE stock_import SET finalized_by=?,finalized_at=CURRENT_TIMESTAMP,revision=revision+1 " +
                  "WHERE id=? AND vendor_group=? AND revision=? AND deleted_at IS NULL AND finalized_at IS NULL"
                : "UPDATE stock_import SET finalized_by=NULL,finalized_at=NULL,revision=revision+1 " +
                  "WHERE id=? AND vendor_group=? AND revision=? AND deleted_at IS NULL AND finalized_at IS NOT NULL";
        try (var s = c.prepareStatement(sql)) {
            int position = 1;
            if (finalize) s.setString(position++, employee);
            s.setObject(position++,id);
            s.setString(position++,group);
            s.setLong(position,revision);
            if (s.executeUpdate() != 1) throw new Conflict("Importul a fost modificat simultan.");
        }
        return get(c,group,id);
    }

    @FunctionalInterface private interface Bind<T> { void bind(PreparedStatement s,T value) throws SQLException; }

    private static <T> void replace(Connection c, UUID id, boolean create, String table, String columns, String placeholders,
                                    List<T> values, Bind<T> bind) throws SQLException {
        if (!create) {
            try (var s = c.prepareStatement("DELETE FROM "+table+" WHERE import_id=?")) {
                s.setObject(1,id);
                s.executeUpdate();
            }
        }
        if (values.isEmpty()) return;
        try (var s = c.prepareStatement("INSERT INTO "+table+" (import_id,position,"+columns+") VALUES (?,?,"+placeholders+")")) {
            int position = 0;
            for (T value : values) {
                s.setObject(1,id);
                s.setInt(2,position++);
                bind.bind(s,value);
                s.addBatch();
            }
            s.executeBatch();
        }
    }

    private static void writeChildren(Connection c, Document doc, boolean create) throws SQLException {
        replace(c,doc.id(),create,"stock_import_line","product_code,model,pnk,quantity,unit_usd,pieces_per_carton,kg_per_carton,m3_per_carton,duty_rate",
                "?,?,?,?,?,?,?,?,?",doc.lines(),(s,l) -> {
                    s.setString(3,l.productCode()); s.setString(4,l.model()); s.setString(5,l.pnk());
                    s.setBigDecimal(6,l.quantity()); s.setBigDecimal(7,l.unitUsd()); s.setBigDecimal(8,l.piecesPerCarton());
                    s.setBigDecimal(9,l.kgPerCarton()); s.setBigDecimal(10,l.m3PerCarton()); s.setBigDecimal(11,l.dutyRate());
                });
        replace(c,doc.id(),create,"stock_import_transfer","kind,transfer_date,reference,ron,usd,rate","?,?,?,?,?,?",doc.transfers(),(s,t) -> {
            s.setString(3,t.kind()); s.setObject(4,date(t.date())); s.setString(5,t.reference());
            s.setBigDecimal(6,t.ron()); s.setBigDecimal(7,t.usd()); s.setBigDecimal(8,t.rate());
        });
        replace(c,doc.id(),create,"stock_import_taric","code,net_kg,gross_kg,quantity","?,?,?,?",doc.taric(),(s,t) -> {
            s.setString(3,t.code()); s.setBigDecimal(4,t.netKg()); s.setBigDecimal(5,t.grossKg()); s.setBigDecimal(6,t.quantity());
        });
        replace(c,doc.id(),create,"stock_import_invoice","kind,reference","?,?",doc.invoices(),(s,i) -> {
            s.setString(3,i.kind()); s.setString(4,i.reference());
        });
    }

    private record Existing(UUID id,long revision, String key, String fingerprint, Long sourceRevision,
                            String reference, int column, boolean finalized, boolean trackingPilot, String arrivalDate, boolean deleted,
                            boolean planned) {}
    private record Action(Source source, Existing target, boolean changed) {}

    /** Plan the complete set before writing anything. Caller commits one transaction for the whole workbook. */
    public static Reconcile reconcile(Connection c, String group, String workbookId, int tabId,
                                      List<Source> records, boolean apply) throws SQLException {
        return reconcile(c,group,workbookId,tabId,records,apply,false);
    }

    public static Reconcile reconcile(Connection c, String group, String workbookId, int tabId,
                                      List<Source> records, boolean apply, boolean missingOnly) throws SQLException {
        if (apply && c.getAutoCommit()) throw new SQLException("Import reconciliation requires a transaction.");
        requireGroup(c,group);
        if (blank(workbookId) || tabId < 0) throw new IllegalArgumentException("Identificator sursă nevalid.");
        if (apply) {
            StockImportReferences.lock(c,group);
            // Serialize source cutovers and employee writes while checking identities and replacing ordered children.
            try (var lock = c.createStatement()) { lock.execute("LOCK TABLE stock_import IN SHARE ROW EXCLUSIVE MODE"); }
        }
        var purgedSources = StockImportTrash.purgedSources(c,group,workbookId,tabId);
        var byKey = new HashMap<String,Existing>();
        var byReference = new HashMap<String,Existing>();
        try (var s = c.prepareStatement("""
                SELECT id,revision,source_book,source_tab,source_key,source_fingerprint,source_revision,
                       btrim(fields->>'reference'),source_column,finalized_at IS NOT NULL,
                       fields->>'trackingPilot'='true',fields->>'arrivalDate',deleted_at IS NOT NULL,
                       EXISTS (SELECT 1 FROM stock_category_shipment s WHERE s.import_id=i.id)
                FROM stock_import i WHERE vendor_group=?
                """)) {
            s.setString(1,group);
            try (var r = s.executeQuery()) {
                while (r.next()) {
                    var existing = new Existing(r.getObject(1,UUID.class),r.getLong(2),r.getString(5),r.getString(6),
                            r.getObject(7,Long.class),r.getString(8),r.getInt(9),r.getBoolean(10),
                            r.getBoolean(11),r.getString(12),r.getBoolean(13),r.getBoolean(14));
                    if (workbookId.equals(r.getString(3)) && tabId == r.getInt(4)) byKey.put(existing.key(),existing);
                    if (!blank(existing.reference())) byReference.put(existing.reference(),existing);
                }
            }
        }
        var keys = new HashSet<String>();
        var refs = new HashSet<String>();
        var conflicts = new ArrayList<String>();
        var actions = new ArrayList<Action>();
        var changes = new ArrayList<SourceChange>();
        int inserted = 0, updated = 0, unchanged = 0;
        for (var src : records) {
            if (src == null || src.document() == null || src.column() < 1 || blank(src.key()) || blank(src.fingerprint()))
                throw new IllegalArgumentException("Sursă incompletă.");
            try {
                validate(src.document(),true);
                calculate(src.document());
            } catch (IllegalArgumentException invalid) {
                throw new IllegalArgumentException("Import " + src.key() + ", coloana " + src.column() + ": "
                        + invalid.getMessage(), invalid);
            }
            var ref = src.document().fields().get("reference").strip();
            if (!keys.add(src.key()) || !refs.add(ref)) {
                conflicts.add(group+" — referință duplicată în sursă, coloana "+src.column()+": "+ref);
                continue;
            }
            var target = byKey.get(src.key());
            if (purgedSources.contains(src.key()) || target != null && target.deleted()) {
                unchanged++;
                continue;
            }
            var owner = byReference.get(ref);
            if (owner != null && !owner.equals(target)) {
                conflicts.add(group+" — referință deja folosită în registru, coloana "+src.column()+": "+ref);
                continue;
            }
            if (target != null && (missingOnly || target.finalized())) {
                if (!missingOnly && !src.fingerprint().equals(target.fingerprint())) {
                    conflicts.add(group+" — dosarul "+ref+" este finalizat, coloana "+src.column()+".");
                } else {
                    unchanged++;
                }
                continue;
            }
            boolean localEdit = target != null && !Objects.equals(target.sourceRevision(), target.revision());
            boolean changed = target == null || !src.fingerprint().equals(target.fingerprint()) || localEdit;
            actions.add(new Action(src,target,changed));
            if (changed) changes.add(new SourceChange(src.key(), src.column(), target == null, localEdit));
            if (target == null) inserted++;
            else if (changed) updated++;
            else unchanged++;
        }
        if (apply && conflicts.isEmpty()) {
            try (var s = c.prepareStatement("""
                    UPDATE stock_import SET source_book=?,source_tab=?,source_key=?,source_column=?,
                    source_fingerprint=?,source_revision=revision WHERE vendor_group=? AND id=?
                    """)) {
                for (var action : actions) {
                    var src = action.source();
                    var target = action.target();
                    if (!action.changed() && src.column() == target.column()) continue;
                    UUID id = target == null ? null : target.id();
                    if (action.changed()) {
                        var doc = src.document().version(id, target == null ? 0 : target.revision());
                        // Sheet reconciliation can replace an employee's edits. Detach the prior shipment
                        // in the same transaction so later updates cannot land on the replacement.
                        if (ImportTrackingReference.enrolled(doc.fields()))
                            throw new IllegalArgumentException("Urmărirea prin API se activează din fișa importului.");
                        if (target != null && target.planned())
                            StockCategoryShipments.checkAddedLines(c, group, get(c, group, id).document(), doc);
                        id = write(c,group,doc,null).document().id();
                        if (target != null && target.trackingPilot()) {
                            String arrival = doc.fields().get("arrivalDate");
                            ImportTrackingTable.noteArrivalEdit(c, id, blank(arrival) ? target.arrivalDate() : null, arrival);
                            ImportTrackingTable.bind(c,id,null);
                        }
                    }
                    s.setString(1,workbookId); s.setInt(2,tabId); s.setString(3,src.key()); s.setInt(4,src.column());
                    s.setString(5,src.fingerprint()); s.setString(6,group); s.setObject(7,id); s.addBatch();
                }
                s.executeBatch();
            }
        }
        var missing = byKey.keySet().stream().filter(key -> !byKey.get(key).deleted() && !keys.contains(key)).sorted().toList();
        return new Reconcile(inserted, updated, unchanged, List.copyOf(conflicts), missing, List.copyOf(changes));
    }
}
