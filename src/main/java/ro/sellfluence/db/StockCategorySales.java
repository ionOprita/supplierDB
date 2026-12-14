package ro.sellfluence.db;

import org.jspecify.annotations.Nullable;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Monthly finalized units used to forecast a stock category's own sales. */
public final class StockCategorySales {
    private StockCategorySales() {}

    /** Earliest observed order of any status for the group, or null if its history is empty. */
    public static @Nullable LocalDate firstOrderDate(Connection c, String group) throws SQLException {
        try (var s = c.prepareStatement("""
                SELECT min(first_order.date)::date
                FROM vendor v
                CROSS JOIN LATERAL (
                    SELECT o.date
                    FROM emag_order o
                    WHERE o.vendor_id = v.id AND o.date IS NOT NULL
                    ORDER BY o.date
                    LIMIT 1
                ) first_order
                WHERE btrim(v.vendor_group) = ?
                """)) {
            s.setString(1, group);
            try (var r = s.executeQuery()) {
                r.next();
                return r.getObject(1, LocalDate.class);
            }
        }
    }

    /**
     * The mirror keeps one snapshot per seller, order ID and status. Look for superseding
     * snapshots across all dates and lines: a cancellation can arrive in a later month and
     * its payload can omit the product. At the same timestamp a cancellation or storno
     * prevails over a finalization, and a finalization prevails over earlier processing steps.
     * Order timestamps are local timestamps in the mirror; bucket by order month.
     */
    public static Map<String, Map<LocalDate, Long>> monthly(Connection c, String group, List<String> pnks,
                                                           LocalDate firstMonth, LocalDate lastMonth)
            throws SQLException {
        return monthly(c, group, pnks, firstMonth, lastMonth, null).units();
    }

    record MonthlySales(Map<String, Map<LocalDate, Long>> units, Set<String> unknownCurrentQuantities,
                        Map<String, Set<YearMonth>> incompleteMonths) {
        MonthlySales(Map<String, Map<LocalDate, Long>> units, Set<String> unknownCurrentQuantities) {
            this(units, unknownCurrentQuantities, Map.of());
        }
    }

    static MonthlySales monthly(Connection c, String group, List<String> pnks, LocalDate firstMonth,
                                LocalDate lastMonth, LocalDate through) throws SQLException {
        var start = firstMonth.withDayOfMonth(1);
        var endExclusive = lastMonth.withDayOfMonth(1).plusMonths(1);
        if (through != null && through.isBefore(endExclusive)) endExclusive = through.plusDays(1);
        if (!start.isBefore(endExclusive)) throw new IllegalArgumentException("Invalid range of sales months");
        if (pnks.isEmpty()) return new MonthlySales(Map.of(), Set.of());
        var result = new HashMap<String, Map<LocalDate, Long>>();
        var unknownQuantities = new HashSet<String>();
        var incompleteMonths = new HashMap<String, Set<YearMonth>>();
        String sql = """
                SELECT line.part_number_key, date_trunc('month', sale.date)::date, SUM(line.quantity),
                       COUNT(*) <> COUNT(line.quantity)
                FROM emag_order sale
                JOIN vendor seller ON seller.id = sale.vendor_id
                JOIN product_in_order line ON line.emag_order_surrogate_id = sale.surrogate_id
                WHERE btrim(seller.vendor_group) = ? AND line.part_number_key = ANY (?)
                  AND sale.status = 4 AND sale.date >= ? AND sale.date < ?
                  AND NOT EXISTS (
                    SELECT FROM emag_order other
                    WHERE other.vendor_id = sale.vendor_id AND other.id = sale.id
                      AND other.status IS DISTINCT FROM 4
                      AND (?::date IS NULL OR COALESCE(other.modified, other.created, other.date) < ?::date)
                      AND (COALESCE(other.modified, other.created, other.date, '-infinity'::timestamp),
                           CASE WHEN other.status IN (0, 5) THEN 1 ELSE 0 END)
                        > (COALESCE(sale.modified, sale.created, sale.date), 0)
                  )
                GROUP BY 1, 2
                HAVING SUM(line.quantity) <> 0 OR COUNT(*) <> COUNT(line.quantity)
                """;
        var keys = c.createArrayOf("varchar", pnks.toArray(String[]::new));
        try (var statement = c.prepareStatement(sql)) {
            statement.setString(1, group);
            statement.setArray(2, keys);
            statement.setObject(3, start);
            statement.setObject(4, endExclusive);
            var supersedingEndExclusive = through == null ? null : through.plusDays(1);
            statement.setObject(5, supersedingEndExclusive);
            statement.setObject(6, supersedingEndExclusive);
            try (var rows = statement.executeQuery()) {
                while (rows.next()) {
                    var pnk = rows.getString(1);
                    var month = rows.getObject(2, LocalDate.class);
                    if (rows.getBoolean(4)) {
                        incompleteMonths.computeIfAbsent(pnk, _ -> new HashSet<>()).add(YearMonth.from(month));
                        if (through != null && month.equals(through.withDayOfMonth(1))) unknownQuantities.add(pnk);
                    }
                    var units = rows.getObject(3, Long.class);
                    if (units != null && units != 0) {
                        result.computeIfAbsent(pnk, _ -> new HashMap<>()).put(month, units);
                    }
                }
            }
        } finally {
            keys.free();
        }
        result.replaceAll((pnk, months) -> Map.copyOf(months));
        incompleteMonths.replaceAll((pnk, months) -> Set.copyOf(months));
        return new MonthlySales(Map.copyOf(result), Set.copyOf(unknownQuantities), Map.copyOf(incompleteMonths));
    }
}
