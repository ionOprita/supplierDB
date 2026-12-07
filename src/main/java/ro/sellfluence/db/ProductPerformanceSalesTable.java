package ro.sellfluence.db;

import ro.sellfluence.db.ProductPerformanceSource.ProductSales;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** Sums posted sale and storno events for each inclusive report interval. */
final class ProductPerformanceSalesTable {
    private ProductPerformanceSalesTable() {}

    static Map<LocalDate, ProductSales> read(Connection db, UUID vendorId, String pnk,
                                             Map<LocalDate, LocalDate> periods) throws SQLException {
        Objects.requireNonNull(db, "db");
        Objects.requireNonNull(vendorId, "vendorId");
        Objects.requireNonNull(periods, "periods");
        if (pnk == null || pnk.isBlank() || periods.isEmpty()) return Map.of();
        OrderQuantityTable.validatePeriods(pnk, periods);

        var datePairs = String.join(", ", Collections.nCopies(periods.size(), "(?::date, ?::date)"));
        var sql = """
                WITH periods(start_date, end_date) AS (VALUES %s)
                SELECT p.start_date,
                       CASE WHEN COUNT(e.units) = COUNT(*) THEN SUM(e.units) END AS units,
                       CASE WHEN COUNT(e.net_amount) = COUNT(*) THEN SUM(e.net_amount) END AS net_sales
                FROM product_performance_sale_event AS e
                JOIN periods AS p ON e.event_date BETWEEN p.start_date AND p.end_date
                WHERE e.vendor_id = ? AND e.pnk = ?
                GROUP BY p.start_date
                """.formatted(datePairs);
        var result = new HashMap<LocalDate, ProductSales>();
        try (var statement = db.prepareStatement(sql)) {
            int parameter = 1;
            for (var period : periods.entrySet()) {
                statement.setObject(parameter++, period.getKey());
                statement.setObject(parameter++, period.getValue());
            }
            statement.setObject(parameter++, vendorId);
            statement.setString(parameter, pnk.strip());
            try (var rows = statement.executeQuery()) {
                while (rows.next()) {
                    result.put(rows.getObject("start_date", LocalDate.class),
                            new ProductSales(rows.getObject("units", Long.class), rows.getBigDecimal("net_sales")));
                }
            }
        }
        return Map.copyOf(result);
    }
}
