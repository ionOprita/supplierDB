package ro.sellfluence.db;

import org.jspecify.annotations.Nullable;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.net.URI;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/** Read model for one country sheet in the current revision of a market workbook. */
public final class MikiReports {
    private MikiReports() {}

    public record WorkbookOption(String fileId, String title, String folderPath) {}
    public record SheetOption(int sourceSheetId, String title, String country) {}
    public record Column(int year, String label, String kind) {}
    public record Cell(@Nullable BigInteger units, boolean partial, @Nullable BigDecimal growthPercent) {}
    public record ProductRow(String pnk, @Nullable String name, @Nullable String link,
                             @Nullable BigDecimal averagePrice, @Nullable BigDecimal unitsPerOrder,
                             @Nullable BigDecimal monthlyGmv, List<Cell> cells) {
        public @Nullable BigDecimal returnPercent() {
            if (unitsPerOrder == null || unitsPerOrder.signum() < 0 || unitsPerOrder.compareTo(BigDecimal.ONE) > 0) {
                return null;
            }
            return BigDecimal.ONE.subtract(unitsPerOrder).movePointRight(2);
        }

        public @Nullable BigDecimal monthlyProfit() {
            return monthlyGmv == null ? null : monthlyGmv.movePointLeft(1);
        }
    }
    public record Report(WorkbookOption workbook, List<SheetOption> sheets, SheetOption selectedSheet,
                         List<Integer> availableYears, @Nullable Integer selectedYear, List<Column> columns,
                         List<Cell> categoryTotals, List<ProductRow> products,
                         int page, int totalPages, long totalProducts, @Nullable String sourceUrl) {}

    public static final class NotFound extends RuntimeException {}

    private record Sheet(long id, SheetOption option) {}
    private record Workbook(WorkbookOption option, List<Sheet> sheets) {}
    private record Months(List<Integer> years, Map<YearMonth, BigInteger> totals) {}
    private record Product(String pnk, @Nullable String name, @Nullable String link,
                           @Nullable BigDecimal averagePrice, @Nullable BigDecimal unitsPerOrder,
                           @Nullable BigDecimal monthlyGmv) {}

    private static final int PAGE_SIZE = 100;
    private static final List<String> MONTH_NAMES = List.of(
            "Ian", "Feb", "Mar", "Apr", "Mai", "Iun", "Iul", "Aug", "Sep", "Oct", "Nov", "Dec");
    private static final Pattern FILE_ID = Pattern.compile("[A-Za-z0-9_-]+");
    private static final Set<String> PRODUCT_HOSTS = Set.of(
            "emag.ro", "www.emag.ro", "emag.hu", "www.emag.hu", "emag.bg", "www.emag.bg");
    private static final String PRODUCT_FILTER = """
            FROM market_report_product
            WHERE sheet_id=? AND (strpos(lower(pnk), lower(?)) > 0 OR strpos(lower(coalesce(name, '')), lower(?)) > 0)
            """;

    public static List<WorkbookOption> catalog(Connection db, @Nullable String query) throws SQLException {
        var matches = new ArrayList<WorkbookOption>();
        try (var s = db.prepareStatement("""
                SELECT r.file_id, r.file_name, r.folder_path
                FROM market_report_current_revision r
                CROSS JOIN (SELECT CAST(? AS text) AS query) search_term
                WHERE EXISTS (SELECT 1 FROM market_report_sheet s
                              WHERE s.revision_id=r.id AND s.country IN ('RO', 'HU', 'BG'))
                  AND CASE WHEN search_term.query ~ '^[0-9]+[.]?$'
                           THEN ltrim(r.category, '0') = ltrim(rtrim(search_term.query, '.'), '0')
                           ELSE strpos(lower(r.file_name), lower(search_term.query)) > 0
                      END
                ORDER BY CASE WHEN r.category ~ '^[0-9]+$' THEN r.category::numeric END NULLS LAST,
                         lower(r.file_name), r.is_update DESC, r.folder_path, r.file_id
                """)) {
            s.setString(1, searchText(query));
            try (var r = s.executeQuery()) {
                while (r.next()) matches.add(new WorkbookOption(r.getString(1), r.getString(2), r.getString(3)));
            }
        }
        return List.copyOf(matches);
    }

    public static Report report(Connection db, String fileId, @Nullable Integer sourceSheetId,
                                @Nullable Integer year, @Nullable String productQuery, int requestedPage)
            throws SQLException {
        if (requestedPage < 1) throw new IllegalArgumentException("Număr de pagină invalid.");
        var workbook = workbook(db, fileId);
        var sheet = sourceSheetId == null ? workbook.sheets().getFirst() : workbook.sheets().stream()
                .filter(s -> s.option().sourceSheetId() == sourceSheetId)
                .findFirst().orElseThrow(NotFound::new);

        var months = months(db, sheet.id());
        if (year != null && !months.years().contains(year))
            throw new IllegalArgumentException("Anul selectat nu este disponibil în această foaie.");
        var displayedYears = year == null ? months.years() : List.of(year);
        var category = cells(displayedYears, months.totals(), true);

        String filter = searchText(productQuery);
        long totalProducts = countProducts(db, sheet.id(), filter);
        int totalPages = Math.toIntExact(Math.max(1, (totalProducts + PAGE_SIZE - 1) / PAGE_SIZE));
        int page = Math.min(requestedPage, totalPages);
        var products = products(db, sheet.id(), filter, page);
        var quantities = productMonths(db, sheet.id(), products, displayedYears);
        var rows = products.stream().map(p -> new ProductRow(p.pnk(), p.name(), p.link(),
                p.averagePrice(), p.unitsPerOrder(), p.monthlyGmv(),
                cells(displayedYears, quantities.getOrDefault(p.pnk(), Map.of()), false))).toList();

        return new Report(workbook.option(), workbook.sheets().stream().map(Sheet::option).toList(), sheet.option(),
                months.years(), year, columns(displayedYears), category, rows, page, totalPages, totalProducts,
                sourceUrl(fileId, sheet.option().sourceSheetId()));
    }

    /** Pin a revision's sheet IDs together so a concurrent import cannot mix versions in one report. */
    private static Workbook workbook(Connection db, String fileId) throws SQLException {
        try (var s = db.prepareStatement("""
                SELECT r.file_id, r.file_name, r.folder_path, s.id, s.source_sheet_id, s.title, s.country
                FROM market_report_current_revision r JOIN market_report_sheet s ON s.revision_id=r.id
                WHERE r.file_id=? AND s.country IN ('RO', 'HU', 'BG')
                ORDER BY CASE s.country WHEN 'RO' THEN 0 WHEN 'HU' THEN 1 ELSE 2 END, s.source_sheet_id
                """)) {
            s.setString(1, fileId);
            try (var r = s.executeQuery()) {
                if (!r.next()) throw new NotFound();
                var workbook = new WorkbookOption(r.getString(1), r.getString(2), r.getString(3));
                var sheets = new ArrayList<Sheet>();
                do {
                    sheets.add(new Sheet(r.getLong(4), new SheetOption(r.getInt(5), r.getString(6), r.getString(7))));
                } while (r.next());
                return new Workbook(workbook, List.copyOf(sheets));
            }
        }
    }

    private static Months months(Connection db, long sheetId) throws SQLException {
        var years = new TreeSet<Integer>();
        var totals = new HashMap<YearMonth, BigInteger>();
        try (var s = db.prepareStatement("SELECT month, units FROM market_report_month WHERE sheet_id=?")) {
            s.setLong(1, sheetId);
            try (var r = s.executeQuery()) {
                while (r.next()) {
                    var month = YearMonth.from(r.getObject(1, LocalDate.class));
                    years.add(month.getYear());
                    long units = r.getLong(2);
                    if (!r.wasNull()) totals.put(month, BigInteger.valueOf(units));
                }
            }
        }
        return new Months(List.copyOf(years), totals);
    }

    private static long countProducts(Connection db, long sheetId, String filter) throws SQLException {
        try (var s = db.prepareStatement("SELECT count(*) " + PRODUCT_FILTER)) {
            bindProductFilter(s, sheetId, filter);
            try (var r = s.executeQuery()) {
                r.next();
                return r.getLong(1);
            }
        }
    }

    private static List<Product> products(Connection db, long sheetId, String filter, int page) throws SQLException {
        var products = new ArrayList<Product>();
        try (var s = db.prepareStatement("SELECT pnk, name, link, average_price, units_per_order, monthly_gmv " + PRODUCT_FILTER + """
                ORDER BY source_row, pnk
                LIMIT ? OFFSET ?
                """)) {
            bindProductFilter(s, sheetId, filter);
            s.setInt(4, PAGE_SIZE);
            s.setLong(5, (page - 1L) * PAGE_SIZE);
            try (var r = s.executeQuery()) {
                while (r.next()) {
                    products.add(new Product(r.getString(1), r.getString(2), safeProductUrl(r.getString(3)),
                            r.getBigDecimal(4), r.getBigDecimal(5), r.getBigDecimal(6)));
                }
            }
        }
        return products;
    }

    private static void bindProductFilter(PreparedStatement s, long sheetId, String filter) throws SQLException {
        s.setLong(1, sheetId);
        s.setString(2, filter);
        s.setString(3, filter);
    }

    private static Map<String, Map<YearMonth, BigInteger>> productMonths(
            Connection db, long sheetId, List<Product> products, List<Integer> years) throws SQLException {
        if (products.isEmpty() || years.isEmpty()) return Map.of();
        var quantities = new HashMap<String, Map<YearMonth, BigInteger>>();
        var pnks = db.createArrayOf("text", products.stream().map(Product::pnk).toArray(String[]::new));
        try (var s = db.prepareStatement("""
                SELECT pnk, month, units
                FROM market_report_product_month
                WHERE sheet_id=? AND month BETWEEN ? AND ? AND pnk=ANY(?)
                """)) {
            s.setLong(1, sheetId);
            s.setObject(2, LocalDate.of(years.getFirst(), 1, 1));
            s.setObject(3, LocalDate.of(years.getLast(), 12, 1));
            s.setArray(4, pnks);
            try (var r = s.executeQuery()) {
                while (r.next()) quantities.computeIfAbsent(r.getString(1), pnk -> new HashMap<>())
                        .put(YearMonth.from(r.getObject(2, LocalDate.class)), BigInteger.valueOf(r.getLong(3)));
            }
        } finally {
            pnks.free();
        }
        return quantities;
    }

    private static List<Column> columns(List<Integer> years) {
        var columns = new ArrayList<Column>();
        for (int year : years) {
            for (String name : MONTH_NAMES) columns.add(new Column(year, name, "month"));
            for (int quarter = 1; quarter <= 4; quarter++) columns.add(new Column(year, "T" + quarter, "quarter"));
            columns.add(new Column(year, "Total an", "year"));
        }
        return List.copyOf(columns);
    }

    private static List<Cell> cells(List<Integer> years, Map<YearMonth, BigInteger> quantities, boolean showGrowth) {
        var cells = new ArrayList<Cell>();
        for (int year : years) {
            var monthly = new ArrayList<BigInteger>(12);
            for (int offset = 1; offset <= 12; offset++) {
                var month = YearMonth.of(year, offset);
                var units = quantities.get(month);
                monthly.add(units);
                var growth = showGrowth ? growth(units, quantities.get(month.minusMonths(1))) : null;
                cells.add(new Cell(units, false, growth));
            }
            for (int offset = 0; offset < 12; offset += 3)
                cells.add(rollup(monthly.subList(offset, offset + 3)));
            cells.add(rollup(monthly));
        }
        return List.copyOf(cells);
    }

    private static Cell rollup(List<BigInteger> monthly) {
        var sum = BigInteger.ZERO;
        int known = 0;
        for (var units : monthly) {
            if (units == null) continue;
            sum = sum.add(units);
            known++;
        }
        return known == 0 ? new Cell(null, false, null) : new Cell(sum, known != monthly.size(), null);
    }

    private static @Nullable BigDecimal growth(@Nullable BigInteger units, @Nullable BigInteger previous) {
        if (units == null || previous == null || previous.signum() <= 0) return null;
        return new BigDecimal(units.subtract(previous)).movePointRight(2)
                .divide(new BigDecimal(previous), 2, RoundingMode.HALF_UP);
    }

    private static String searchText(@Nullable String value) {
        return value == null ? "" : value.strip();
    }

    private static @Nullable String sourceUrl(String fileId, int sourceSheetId) {
        if (!FILE_ID.matcher(fileId).matches() || sourceSheetId < 0) return null;
        return "https://docs.google.com/spreadsheets/d/" + fileId + "/edit#gid=" + sourceSheetId;
    }

    private static @Nullable String safeProductUrl(@Nullable String value) {
        if (value == null || value.isBlank()) return null;
        try {
            var uri = URI.create(value.strip());
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))
                    && host != null && uri.getUserInfo() == null && uri.getPort() == -1
                    && PRODUCT_HOSTS.contains(host.toLowerCase(Locale.ROOT))) return uri.toASCIIString();
        } catch (IllegalArgumentException invalid) {
            return null;
        }
        return null;
    }
}
