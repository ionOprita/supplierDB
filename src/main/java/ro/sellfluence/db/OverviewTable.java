package ro.sellfluence.db;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

import static java.time.temporal.ChronoUnit.DAYS;

/** Product quantities for company dashboards. The caller owns the read transaction. */
public final class OverviewTable {
    private OverviewTable() {
    }

    public record OverviewData(String month, String throughDate, List<String> days,
                               List<CompanySeries> companies, long unassignedReturns, List<ProductSeries> products) {
        public OverviewData(String month, String throughDate, List<String> days,
                            List<CompanySeries> companies, long unassignedReturns) {
            this(month, throughDate, days, companies, unassignedReturns, List.of());
        }
    }

    public record RangeData(String fromDate, String throughDate, List<String> days,
                            List<CompanySeries> companies, long unassignedReturns, List<ProductSeries> products) {
    }

    public record CompanySeries(String key, String name, List<Long> orders, List<Long> returns) {
    }

    public record ProductSeries(String pnk, String name, List<String> companyKeys, List<ProductDay> days) {
    }

    public record ProductDay(String companyKey, int day, long orders, long returns) {
    }

    private static final String COMPANY_VENDORS = """
            WITH company_vendors AS (
              SELECT id,
                     CASE WHEN NULLIF(BTRIM(company_name, E' \\t\\n\\r\\f'), '') IS NULL
                          THEN 'vendor:' || id::text
                          ELSE 'company:' || BTRIM(company_name, E' \\t\\n\\r\\f') END AS company_key,
                     COALESCE(NULLIF(BTRIM(company_name, E' \\t\\n\\r\\f'), ''),
                              NULLIF(BTRIM(vendor_name, E' \\t\\n\\r\\f'), ''), id::text) AS company_name
              FROM vendor
            )
            """;

    private static final String ORDER_PERIOD = COMPANY_VENDORS + """
            , requested_periods AS (
              SELECT ?::timestamp AS period_start, ?::timestamp AS end_exclusive
            ),
            """;

    private static final String ORDERS_SQL = ORDER_PERIOD + OrderQuantityTable.PICKED_CTE + """
            SELECT v.company_key, o.event_date, COALESCE(SUM(o.picked_qty), 0)::bigint AS quantity
            FROM picked_order_quantities o
            JOIN company_vendors v ON v.id = o.vendor_id
            GROUP BY v.company_key, o.event_date
            """;

    // Keep the original aggregate query for the default chart. Grouping by PNK can change which
    // tied line PostgreSQL picks when one snapshot has multiple lines for the same PNK.
    private static final String PRODUCT_ORDERS_SQL = ORDER_PERIOD + OrderQuantityTable.DASHBOARD_PRODUCT_PICKED_CTE + """
            SELECT v.company_key, o.event_date, NULLIF(BTRIM(o.pnk), '') AS pnk,
                   COALESCE(SUM(o.picked_qty), 0)::bigint AS quantity
            FROM picked_order_quantities o
            JOIN company_vendors v ON v.id = o.vendor_id
            GROUP BY v.company_key, o.event_date, NULLIF(BTRIM(o.pnk), '')
            """;

    private static final String RETURNS_SQL = COMPANY_VENDORS + """
            , month_returns AS (
              SELECT r.emag_id, r.order_id, r.date::date AS event_date
              FROM rma_result r
              WHERE r.request_status = 7 AND r.date >= ? AND r.date < ?
            ), candidate_companies AS (
              SELECT DISTINCT r.emag_id, v.company_key
              FROM month_returns r
              JOIN emag_order o ON o.id = r.order_id
              JOIN company_vendors v ON v.id = o.vendor_id
            ), candidate_counts AS (
              SELECT emag_id, COUNT(*) AS company_count
              FROM candidate_companies
              GROUP BY emag_id
            ), matching_companies AS (
              SELECT c.emag_id, c.company_key
              FROM candidate_companies c
              JOIN candidate_counts n ON n.emag_id = c.emag_id AND n.company_count > 1
              JOIN month_returns r ON r.emag_id = c.emag_id
              WHERE EXISTS (
                SELECT 1 FROM emag_returned_products rp WHERE rp.emag_id = r.emag_id
              ) AND NOT EXISTS (
                SELECT 1
                FROM emag_returned_products rp
                WHERE rp.emag_id = r.emag_id AND NOT EXISTS (
                  SELECT 1
                  FROM emag_order o
                  JOIN company_vendors v ON v.id = o.vendor_id
                  JOIN product_in_order pio ON pio.emag_order_surrogate_id = o.surrogate_id
                  WHERE o.id = r.order_id AND v.company_key = c.company_key
                    AND pio.product_id = rp.product_id AND pio.mkt_id = rp.product_emag_id
                )
              )
            ), resolved_returns AS (
              SELECT c.emag_id, c.company_key
              FROM candidate_companies c
              JOIN candidate_counts n ON n.emag_id = c.emag_id AND n.company_count = 1
              UNION ALL
              SELECT emag_id, MIN(company_key)
              FROM matching_companies
              GROUP BY emag_id
              HAVING COUNT(*) = 1
            )
            SELECT resolved.company_key, r.event_date, product.pnk, COALESCE(SUM(rp.quantity), 0)::bigint AS quantity
            FROM month_returns r
            LEFT JOIN resolved_returns resolved ON resolved.emag_id = r.emag_id
            LEFT JOIN emag_returned_products rp ON rp.emag_id = r.emag_id
            LEFT JOIN LATERAL (
              SELECT CASE WHEN COUNT(DISTINCT NULLIF(BTRIM(pio.part_number_key), '')) = 1
                          THEN MIN(NULLIF(BTRIM(pio.part_number_key), '')) END AS pnk
              FROM emag_order o
              JOIN company_vendors v ON v.id = o.vendor_id
              JOIN product_in_order pio ON pio.emag_order_surrogate_id = o.surrogate_id
              WHERE o.id = r.order_id AND v.company_key = resolved.company_key
                AND pio.product_id = rp.product_id AND pio.mkt_id = rp.product_emag_id
            ) product ON TRUE
            GROUP BY resolved.company_key, r.event_date, product.pnk
            """;

    private static final String PRODUCT_CATALOG_SQL = COMPANY_VENDORS + """
            SELECT NULLIF(BTRIM(p.emag_pnk), '') AS pnk, NULLIF(BTRIM(p.name, E' \\t\\n\\r\\f'), '') AS product_name,
                   v.company_key
            FROM product p
            LEFT JOIN company_vendors v ON v.id = p.vendor
            WHERE NULLIF(BTRIM(p.emag_pnk), '') IS NOT NULL
            ORDER BY pnk, product_name NULLS LAST
            """;

    public static OverviewData read(Connection db, LocalDate throughDate) throws SQLException {
        Objects.requireNonNull(throughDate, "throughDate");
        var month = YearMonth.from(throughDate);
        var data = readRange(db, month.atDay(1), throughDate, throughDate);
        return new OverviewData(month.toString(), data.throughDate(), data.days(), data.companies(),
                data.unassignedReturns(), data.products());
    }

    /** Reads inclusive calendar dates, clipping the Orders buckets after monthly snapshot selection. */
    public static RangeData readRange(Connection db, LocalDate from, LocalDate to, LocalDate today) throws SQLException {
        Objects.requireNonNull(db, "db");
        Objects.requireNonNull(from, "from");
        Objects.requireNonNull(to, "to");
        Objects.requireNonNull(today, "today");
        if (from.isAfter(to) || to.isAfter(today)) throw new IllegalArgumentException("Invalid dashboard date range.");

        var end = to.plusDays(1);
        var days = from.datesUntil(end).map(LocalDate::toString).toList();
        var companies = readCompanies(db, days.size());
        var products = readProducts(db);
        readOrders(db, from, to, today, days.size(), companies, products);

        long unassignedReturns = 0;
        try (var statement = db.prepareStatement(RETURNS_SQL)) {
            setRange(statement, from, end);
            try (var rows = statement.executeQuery()) {
                while (rows.next()) {
                    var key = rows.getString("company_key");
                    if (key == null) {
                        unassignedReturns += rows.getLong("quantity");
                    } else {
                        int day = dayNumber(rows, from);
                        long quantity = rows.getLong("quantity");
                        companies.get(key).returns[day - 1] += quantity;
                        recordProduct(products, rows.getString("pnk"), key, day, 0, quantity);
                    }
                }
            }
        }

        var series = companies.values().stream()
                .sorted(Comparator.comparing((CompanyCounts c) -> c.name).thenComparing(c -> c.key))
                .map(c -> new CompanySeries(c.key, c.name, boxed(c.orders), boxed(c.returns)))
                .toList();
        var productSeries = products.values().stream()
                .sorted(Comparator.comparing((ProductCounts p) -> p.name).thenComparing(p -> p.pnk))
                .map(ProductCounts::series)
                .toList();
        return new RangeData(from.toString(), to.toString(), days, series, unassignedReturns, productSeries);
    }

    private static void readOrders(Connection db, LocalDate from, LocalDate to, LocalDate today, int dayCount,
                                   Map<String, CompanyCounts> companies, Map<String, ProductCounts> products)
            throws SQLException {
        var lastMonth = YearMonth.from(to);
        var currentMonth = YearMonth.from(today);
        try (var totals = db.prepareStatement(ORDERS_SQL); var byProduct = db.prepareStatement(PRODUCT_ORDERS_SQL)) {
            // The product and legacy overall queries keep the same snapshot windows as the month view.
            for (var month = YearMonth.from(from); !month.isAfter(lastMonth); month = month.plusMonths(1)) {
                var start = month.atDay(1);
                var end = (month.equals(currentMonth) ? today : month.atEndOfMonth()).plusDays(1);
                setRange(totals, start, end);
                try (var rows = totals.executeQuery()) {
                    while (rows.next()) {
                        int day = dayNumber(rows, from);
                        if (day < 1 || day > dayCount) continue;
                        companies.get(rows.getString("company_key")).orders[day - 1] += rows.getLong("quantity");
                    }
                }
                setRange(byProduct, start, end);
                try (var rows = byProduct.executeQuery()) {
                    while (rows.next()) {
                        int day = dayNumber(rows, from);
                        if (day < 1 || day > dayCount) continue;
                        recordProduct(products, rows.getString("pnk"), rows.getString("company_key"),
                                day, rows.getLong("quantity"), 0);
                    }
                }
            }
        }
    }

    private static int dayNumber(ResultSet rows, LocalDate from) throws SQLException {
        return Math.toIntExact(DAYS.between(from, rows.getDate("event_date").toLocalDate()) + 1);
    }

    private static Map<String, CompanyCounts> readCompanies(Connection db, int dayCount) throws SQLException {
        var companies = new HashMap<String, CompanyCounts>();
        try (var statement = db.prepareStatement(COMPANY_VENDORS + """
                SELECT DISTINCT company_key, company_name FROM company_vendors
                """); var rows = statement.executeQuery()) {
            while (rows.next()) {
                var key = rows.getString("company_key");
                companies.put(key, new CompanyCounts(key, rows.getString("company_name"), dayCount));
            }
        }
        return companies;
    }

    private static Map<String, ProductCounts> readProducts(Connection db) throws SQLException {
        var products = new HashMap<String, ProductCounts>();
        try (var statement = db.prepareStatement(PRODUCT_CATALOG_SQL); var rows = statement.executeQuery()) {
            while (rows.next()) {
                var pnk = rows.getString("pnk");
                var name = rows.getString("product_name");
                var product = products.computeIfAbsent(pnk, key -> new ProductCounts(key, name == null ? key : name));
                var companyKey = rows.getString("company_key");
                if (companyKey != null) product.companyKeys.add(companyKey);
            }
        }
        return products;
    }

    private static void recordProduct(Map<String, ProductCounts> products, String pnk, String companyKey, int day,
                                      long orders, long returns) {
        if (pnk != null) products.computeIfAbsent(pnk, key -> new ProductCounts(key, key))
                .record(companyKey, day, orders, returns);
    }

    private static void setRange(PreparedStatement statement, LocalDate start, LocalDate end) throws SQLException {
        statement.setTimestamp(1, Timestamp.valueOf(start.atStartOfDay()));
        statement.setTimestamp(2, Timestamp.valueOf(end.atStartOfDay()));
    }

    private static List<Long> boxed(long[] counts) {
        var result = new ArrayList<Long>(counts.length);
        for (long count : counts) result.add(count);
        return List.copyOf(result);
    }

    private static final class CompanyCounts {
        private final String key;
        private final String name;
        private final long[] orders;
        private final long[] returns;

        private CompanyCounts(String key, String name, int days) {
            this.key = key;
            this.name = name;
            this.orders = new long[days];
            this.returns = new long[days];
        }
    }

    private record ProductDayKey(String companyKey, int day) {}

    private static final class ProductCounts {
        private final String pnk;
        private final String name;
        private final Set<String> companyKeys = new TreeSet<>();
        private final Map<ProductDayKey, ProductDay> days = new HashMap<>();

        private ProductCounts(String pnk, String name) {
            this.pnk = pnk;
            this.name = name;
        }

        private void record(String companyKey, int day, long orders, long returns) {
            companyKeys.add(companyKey);
            if (orders == 0 && returns == 0) return;
            var key = new ProductDayKey(companyKey, day);
            days.merge(key, new ProductDay(companyKey, day, orders, returns), (current, added) ->
                    new ProductDay(companyKey, day, current.orders() + added.orders(), current.returns() + added.returns()));
        }

        private ProductSeries series() {
            var activity = days.values().stream()
                    .filter(day -> day.orders() != 0 || day.returns() != 0)
                    .sorted(Comparator.comparing(ProductDay::companyKey).thenComparingInt(ProductDay::day))
                    .toList();
            return new ProductSeries(pnk, name, List.copyOf(companyKeys), activity);
        }
    }
}
