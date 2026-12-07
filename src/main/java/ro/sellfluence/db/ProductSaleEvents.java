package ro.sellfluence.db;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.Objects;

/** Account-scoped finalizations and subsequent changes to each line's retained units and net revenue. */
public final class ProductSaleEvents {
    private ProductSaleEvents() {}

    /**
     * The stock feature and older application releases share this database but have different
     * numbered migrations. Install this independent feature atomically, on either schema version.
     */
    public static void install(Connection db) throws SQLException {
        if (db.getAutoCommit()) throw new SQLException("Sale event installation requires a transaction.");
        try (var s = db.createStatement()) {
            if (installed(db)) return;
            // Blocks concurrent installations and order ingestion while the initial balances are read.
            s.execute("LOCK TABLE emag_order IN SHARE ROW EXCLUSIVE MODE");
            if (installed(db)) return;
            try (var source = Objects.requireNonNull(ProductSaleEvents.class
                    .getResourceAsStream("/db/product-performance-sale-events.sql"))) {
                s.execute(new String(source.readAllBytes(), StandardCharsets.UTF_8));
            } catch (IOException e) {
                throw new SQLException("Cannot read the sale event schema.", e);
            }
        }
    }

    private static boolean installed(Connection db) throws SQLException {
        try (var s = db.createStatement(); var r = s.executeQuery("""
                SELECT to_regclass(format('%I.product_performance_sale_event', current_schema())) IS NOT NULL
                """)) {
            r.next();
            return r.getBoolean(1);
        }
    }

    /** Called after line and voucher updates, in the same transaction as the incoming order snapshot. */
    static void capture(Connection db, int surrogateId, LocalDateTime modified) throws SQLException {
        // Lock each seller/order/line consistently across different order status snapshots. A late
        // original invoice can supply a missing original amount but cannot move a recorded reversal.
        try (var s = db.prepareStatement("""
                INSERT INTO product_performance_sale_line AS l
                    (vendor_id, order_id, line_id, pnk, finalized_at, initial_units, initial_net, last_status)
                SELECT vendor_id, order_id, line_id, pnk, finalization_date, initial_units, initial_net, 0
                FROM product_performance_sale_source
                WHERE surrogate_id = ? AND pnk IS NOT NULL AND btrim(pnk) <> ''
                ORDER BY line_id
                ON CONFLICT (vendor_id, order_id, line_id) DO UPDATE
                SET finalized_at = COALESCE(l.finalized_at, excluded.finalized_at),
                    initial_units = COALESCE(l.initial_units, excluded.initial_units),
                    initial_net = COALESCE(l.initial_net, excluded.initial_net)
                """)) {
            s.setInt(1, surrogateId);
            s.executeUpdate();
        }
        if (modified == null) return;
        try (var s = db.prepareStatement("""
                WITH observed AS MATERIALIZED (
                    SELECT src.vendor_id, src.order_id, src.line_id, src.status, src.reversed, src.remaining_net,
                           ?::timestamp AS changed_at, l.initial_net,
                           (l.last_modified IS NULL OR (l.last_modified, l.last_status)
                                                       <= (?::timestamp, src.status)) AS current_observation
                    FROM product_performance_sale_source src
                    JOIN product_performance_sale_line l USING (vendor_id, order_id, line_id)
                    WHERE src.surrogate_id = ?
                ), changed AS (
                    INSERT INTO product_performance_sale_balance (vendor_id, order_id, line_id, changed_at, reversed, remaining_net)
                    SELECT n.vendor_id, n.order_id, n.line_id, n.changed_at, n.reversed, n.remaining_net
                    FROM observed n
                    LEFT JOIN LATERAL (
                        SELECT b.changed_at, b.reversed, b.remaining_net FROM product_performance_sale_balance b
                        WHERE b.vendor_id=n.vendor_id AND b.order_id=n.order_id AND b.line_id=n.line_id
                          AND b.changed_at <= n.changed_at
                        ORDER BY b.changed_at DESC LIMIT 1
                    ) prev ON true
                    LEFT JOIN LATERAL (
                        SELECT b.reversed FROM product_performance_sale_balance b
                        WHERE NOT n.current_observation AND b.vendor_id=n.vendor_id AND b.order_id=n.order_id
                          AND b.line_id=n.line_id AND b.changed_at > n.changed_at
                        ORDER BY b.changed_at LIMIT 1
                    ) following ON true
                    WHERE (n.current_observation AND (n.reversed <> COALESCE(prev.reversed, 0)
                        OR n.remaining_net IS DISTINCT FROM
                              CASE WHEN prev.changed_at IS NULL THEN n.initial_net ELSE prev.remaining_net END))
                        -- An older snapshot can prove an intermediate return without moving a known reversal.
                        OR (NOT n.current_observation AND following.reversed IS NOT NULL
                            AND prev.changed_at IS DISTINCT FROM n.changed_at
                            AND n.reversed > least(COALESCE(prev.reversed, 0), following.reversed)
                            AND n.reversed < greatest(COALESCE(prev.reversed, 0), following.reversed))
                    ON CONFLICT (vendor_id, order_id, line_id, changed_at) DO UPDATE
                    SET reversed=excluded.reversed, remaining_net=excluded.remaining_net
                )
                UPDATE product_performance_sale_line AS l
                SET last_modified=n.changed_at, last_status=n.status
                FROM observed n WHERE n.current_observation AND l.vendor_id=n.vendor_id
                                  AND l.order_id=n.order_id AND l.line_id=n.line_id
                """)) {
            s.setObject(1, modified);
            s.setObject(2, modified);
            s.setInt(3, surrogateId);
            s.executeUpdate();
        }
    }
}
