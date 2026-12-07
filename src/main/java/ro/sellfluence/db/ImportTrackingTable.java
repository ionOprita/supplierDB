package ro.sellfluence.db;

import ch.claudio.db.DB;
import ro.sellfluence.tracking.ImportTrackingProviders.Snapshot;
import ro.sellfluence.tracking.ImportTrackingReference;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** Shared carrier registrations. Only an explicit import binding puts a reference on the polling queue. */
public final class ImportTrackingTable {
    private final DB db;

    public ImportTrackingTable(DB db) { this.db = db; }

    public record View(String provider, String kind, String number, String state, String status, String etaFrom,
                       String etaTo, String port, String deliveredOn, String trackingUrl, String lastUpdated, String message) {}

    public record Claim(UUID id, UUID token, ImportTrackingReference reference, String externalId) {}

    // The carrier's delivery/arrival estimate must belong to this shipment, even when a number is recycled.
    private static final String LOCAL_TODAY = "(CURRENT_TIMESTAMP AT TIME ZONE 'Europe/Bucharest')::date";
    private static final String SHIPMENT_DATE = """
            COALESCE(NULLIF(btrim(i.fields->>'shipDate'),'')::date, NULLIF(btrim(i.fields->>'orderDate'),'')::date,
                     i.tracking_bound_on)
            """;
    private static final String STALE = "(i.tracking_needs_review OR CASE WHEN r.state='COMPLETE' THEN " +
            "COALESCE(COALESCE(r.delivered_on,r.last_event_on) < " + SHIPMENT_DATE +
            " OR COALESCE(r.delivered_on,r.last_event_on) > " + LOCAL_TODAY + ",TRUE) ELSE " +
            "COALESCE(COALESCE(r.delivered_on,r.eta_to,r.eta_from) < " + SHIPMENT_DATE + ",FALSE) END)";

    public static View view(Connection c, UUID id) throws SQLException {
        return readViews(c, "i.id=?", id).get(id);
    }

    public static Map<UUID,View> views(Connection c, String group) throws SQLException {
        return readViews(c, "i.vendor_group=?", group);
    }

    private static Map<UUID,View> readViews(Connection c, String predicate, Object value) throws SQLException {
        String sql = """
                SELECT i.id,r.provider,r.kind,r.number,r.state,r.status,r.eta_from,r.eta_to,r.port,
                       r.delivered_on,r.tracking_url,r.updated_at,r.message,
                """ + STALE + " AS stale FROM stock_import i JOIN stock_tracking_reference r ON r.id=i.tracking_reference_id WHERE i.deleted_at IS NULL AND " + predicate;
        var result = new LinkedHashMap<UUID,View>();
        try (var s = c.prepareStatement(sql)) {
            s.setObject(1,value);
            try (var rows = s.executeQuery()) {
                while (rows.next()) result.put(rows.getObject("id",UUID.class), readView(rows));
            }
        }
        return result;
    }

    private static View readView(ResultSet r) throws SQLException {
        String provider = r.getString("provider"), kind = r.getString("kind"), number = r.getString("number");
        if (r.getBoolean("stale")) {
            return new View(provider,kind,number,"REVIEW",null,null,null,null,null,null,null,
                    "Verificați referința transportului. Datele anterioare pot aparține altei expedieri.");
        }
        Timestamp last = r.getTimestamp("updated_at");
        return new View(provider,kind,number,r.getString("state"),r.getString("status"),r.getString("eta_from"),
                r.getString("eta_to"),r.getString("port"),r.getString("delivered_on"),r.getString("tracking_url"),
                last == null ? null : last.toInstant().toString(),r.getString("message"));
    }

    /** Called only when the old or the new document is opted in, in the same transaction as the employee's save. */
    public static void noteArrivalEdit(Connection c, UUID id, String previous, String current) throws SQLException {
        if (Objects.equals(clean(previous),clean(current))) return;
        try (var s = c.prepareStatement("""
                UPDATE stock_import SET tracking_auto_arrival=NULL, tracking_arrival_locked=TRUE
                WHERE id=? AND finalized_at IS NULL AND deleted_at IS NULL
                """)) {
            s.setObject(1,id);
            s.executeUpdate();
        }
    }

    private static String clean(String s) { return s == null || s.isBlank() ? null : s.strip(); }

    /** Called after the import upsert. A changed route can withdraw only a date filled by the previous source. */
    public static boolean bind(Connection c, UUID id, ImportTrackingReference ref) throws SQLException {
        if (c.getAutoCommit()) throw new SQLException("Tracking changes require an import transaction.");
        UUID prior;
        boolean twoStops;
        try (var s = c.prepareStatement("""
                SELECT tracking_reference_id, lower(btrim(fields->>'twoStop'))='da' AS two_stops
                FROM stock_import WHERE id=? AND finalized_at IS NULL AND deleted_at IS NULL FOR UPDATE
                """)) {
            s.setObject(1,id);
            try (var row = s.executeQuery()) {
                if (!row.next()) throw new StockImportTable.Conflict("Importul a fost finalizat sau modificat.");
                prior = row.getObject(1,UUID.class);
                twoStops = row.getBoolean(2);
            }
        }
        UUID next = ref == null ? null : resolve(c,ref);
        boolean changed = !Objects.equals(prior,next);
        boolean dateChanged = false;
        if (prior != null) {
            // A later order/shipping date can also invalidate an old automated arrival without changing the reference.
            dateChanged = clearUnverifiedArrival(c,id,changed || twoStops);
        }
        if (changed) {
            try (var s = c.prepareStatement("""
                    UPDATE stock_import SET tracking_reference_id=?, tracking_auto_arrival=NULL,
                        tracking_bound_on=CASE WHEN ? THEN (CURRENT_TIMESTAMP AT TIME ZONE 'Europe/Bucharest')::date ELSE NULL END,
                        tracking_needs_review=EXISTS(SELECT 1 FROM stock_tracking_reference WHERE id=? AND state='COMPLETE')
                    WHERE id=?
                    """)) {
                s.setObject(1,next); s.setBoolean(2,next != null); s.setObject(3,next); s.setObject(4,id);
                s.executeUpdate();
            }
        }
        if (next != null && !twoStops) dateChanged |= applyDelivery(c,next,id,false) != 0;
        return dateChanged;
    }

    private static boolean clearUnverifiedArrival(Connection c, UUID id, boolean withdraw) throws SQLException {
        String sql = """
                UPDATE stock_import i SET fields=i.fields-'arrivalDate', tracking_auto_arrival=NULL
                FROM stock_tracking_reference r WHERE i.id=? AND r.id=i.tracking_reference_id
                  AND NOT i.tracking_arrival_locked AND i.fields->>'arrivalDate'=i.tracking_auto_arrival::text
                  AND (? OR
                """ + STALE + ")";
        try (var s = c.prepareStatement(sql)) {
            s.setObject(1,id); s.setBoolean(2,withdraw);
            return s.executeUpdate() == 1;
        }
    }

    private static UUID resolve(Connection c, ImportTrackingReference r) throws SQLException {
        String hint = Objects.toString(r.carrierHint(), "");
        String find = "SELECT id FROM stock_tracking_reference WHERE provider=? AND kind=? AND number=? AND carrier_hint=?";
        try (var s = c.prepareStatement(find)) {
            s.setString(1,r.provider()); s.setString(2,r.kind()); s.setString(3,r.number()); s.setString(4,hint);
            try (var row = s.executeQuery()) { if (row.next()) return row.getObject(1,UUID.class); }
        }
        try (var s = c.prepareStatement("""
                INSERT INTO stock_tracking_reference (id,provider,kind,number,carrier_hint) VALUES (?,?,?,?,?)
                ON CONFLICT (provider,kind,number,carrier_hint) DO UPDATE SET provider=EXCLUDED.provider RETURNING id
                """)) {
            s.setObject(1,UUID.randomUUID()); s.setString(2,r.provider()); s.setString(3,r.kind());
            s.setString(4,r.number()); s.setString(5,hint);
            try (var row = s.executeQuery()) { row.next(); return row.getObject(1,UUID.class); }
        }
    }

    public Optional<Claim> claim() throws SQLException { return db.writeTX(ImportTrackingTable::claim); }

    static Optional<Claim> claim(Connection c) throws SQLException {
        try (var s = c.prepareStatement("""
                WITH candidate AS (
                    SELECT r.id FROM stock_tracking_reference r WHERE r.next_check <= CURRENT_TIMESTAMP
                      AND (lease_until IS NULL OR lease_until <= CURRENT_TIMESTAMP)
                      AND EXISTS (SELECT 1 FROM stock_import i WHERE i.tracking_reference_id=r.id AND i.finalized_at IS NULL
                                  AND i.deleted_at IS NULL AND NOT i.tracking_needs_review)
                    ORDER BY r.next_check,r.id LIMIT 1 FOR UPDATE SKIP LOCKED
                )
                UPDATE stock_tracking_reference r SET lease_token=?,lease_until=CURRENT_TIMESTAMP+interval '10 minutes'
                FROM candidate WHERE r.id=candidate.id
                RETURNING r.id,r.lease_token,r.provider,r.kind,r.number,NULLIF(r.carrier_hint,''),r.external_id
                """)) {
            s.setObject(1,UUID.randomUUID());
            try (var row = s.executeQuery()) {
                if (!row.next()) return Optional.empty();
                return Optional.of(new Claim(row.getObject(1,UUID.class),row.getObject(2,UUID.class),
                        new ImportTrackingReference(row.getString(3),row.getString(4),row.getString(5),row.getString(6)),
                        row.getString(7)));
            }
        }
    }

    public void registered(Claim claim, String externalId) throws SQLException {
        db.writeTX(c -> registered(c,claim,externalId));
    }

    static boolean registered(Connection c, Claim claim, String externalId) throws SQLException {
        if (externalId == null || externalId.isBlank()) throw new IllegalArgumentException("Missing provider registration ID.");
        try (var s = c.prepareStatement("""
                UPDATE stock_tracking_reference SET external_id=?,state='ACTIVE',lease_token=NULL,lease_until=NULL,
                    message=NULL,failures=0,next_check=CURRENT_TIMESTAMP WHERE id=? AND lease_token=?
                """)) {
            s.setString(1,externalId); s.setObject(2,claim.id()); s.setObject(3,claim.token());
            return s.executeUpdate() == 1;
        }
    }

    public void refreshed(Claim claim, Snapshot snapshot) throws SQLException {
        db.writeTX(c -> refreshed(c,claim,snapshot));
    }

    static boolean refreshed(Connection c, Claim claim, Snapshot snapshot) throws SQLException {
        // Only a confirmed final-recipient parcel event can supply the receiving date of an import.
        LocalDate delivered = "17TRACK".equals(claim.reference().provider()) ? snapshot.deliveredOn() : null;
        if (delivered != null && delivered.isAfter(LocalDate.now(ZoneId.of("Europe/Bucharest")))) {
            return failed(c,claim,"RETRY","Furnizorul a raportat o livrare cu dată viitoare. Se va verifica din nou.");
        }
        try (var s = c.prepareStatement("""
                UPDATE stock_tracking_reference SET state=?,status=?,eta_from=?,eta_to=?,port=?,
                    delivered_on=COALESCE(?,delivered_on),tracking_url=?,updated_at=CURRENT_TIMESTAMP,
                    last_event_on=?,
                    next_check=CASE WHEN ? THEN NULL ELSE CURRENT_TIMESTAMP+interval '6 hours' END,
                    lease_token=NULL,lease_until=NULL,failures=0,message=NULL WHERE id=? AND lease_token=?
                """)) {
            s.setString(1,snapshot.terminal()?"COMPLETE":"ACTIVE"); s.setString(2,snapshot.status());
            s.setObject(3,snapshot.etaFrom()); s.setObject(4,snapshot.etaTo()); s.setString(5,snapshot.port());
            s.setObject(6,delivered); s.setString(7,snapshot.trackingUrl()); s.setObject(8,snapshot.lastEventOn());
            s.setBoolean(9,snapshot.terminal()); s.setObject(10,claim.id()); s.setObject(11,claim.token());
            if (s.executeUpdate() == 0) return false;
        }
        if (delivered != null) applyDelivery(c,claim.id(),null,true);
        return true;
    }

    static int applyDelivery(Connection c, UUID reference, UUID importId, boolean bumpRevision) throws SQLException {
        String sql = """
                UPDATE stock_import i SET fields=jsonb_set(i.fields,'{arrivalDate}',to_jsonb(r.delivered_on::text)),
                    tracking_auto_arrival=r.delivered_on, revision=i.revision+?
                FROM stock_tracking_reference r WHERE r.id=? AND i.tracking_reference_id=r.id AND r.provider='17TRACK'
                  AND i.finalized_at IS NULL AND i.deleted_at IS NULL AND NOT i.tracking_arrival_locked AND r.delivered_on IS NOT NULL
                  AND COALESCE(lower(btrim(i.fields->>'twoStop')),'') <> 'da'
                  AND NULLIF(btrim(i.fields->>'arrivalDate'),'') IS NULL AND NOT
                """ + STALE + (importId == null ? "" : " AND i.id=?");
        try (var s = c.prepareStatement(sql)) {
            s.setInt(1,bumpRevision?1:0); s.setObject(2,reference);
            if (importId != null) s.setObject(3,importId);
            return s.executeUpdate();
        }
    }

    public void failed(Claim claim, String state, String message) throws SQLException {
        db.writeTX(c -> failed(c,claim,state,message));
    }

    static boolean failed(Connection c, Claim claim, String state, String message) throws SQLException {
        if (!java.util.Set.of("RETRY","ERROR","UNCONFIGURED").contains(state)) throw new IllegalArgumentException("Invalid tracking state.");
        try (var s = c.prepareStatement("""
                UPDATE stock_tracking_reference SET state=?,message=?,failures=failures+1,
                    next_check=CASE WHEN ?='ERROR' THEN NULL WHEN ?='UNCONFIGURED' THEN CURRENT_TIMESTAMP+interval '1 hour'
                                    ELSE CURRENT_TIMESTAMP+least(24,1 << least(failures,5))*interval '1 hour' END,
                    lease_token=NULL,lease_until=NULL WHERE id=? AND lease_token=?
                """)) {
            s.setString(1,state); s.setString(2,message); s.setString(3,state); s.setString(4,state);
            s.setObject(5,claim.id()); s.setObject(6,claim.token());
            return s.executeUpdate() == 1;
        }
    }
}
