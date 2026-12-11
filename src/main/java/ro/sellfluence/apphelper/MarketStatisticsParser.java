package ro.sellfluence.apphelper;

import org.jspecify.annotations.Nullable;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.Month;
import java.time.YearMonth;
import java.time.format.TextStyle;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

import static ro.sellfluence.support.UsefulMethods.toColumnName;

/** Reads unformatted effective values from A1 of one visible country statistics tab. */
public final class MarketStatisticsParser {
    public record Product(String pnk, String name, String link, int row, @Nullable BigDecimal averagePrice,
                          @Nullable BigDecimal unitsPerOrder, @Nullable BigDecimal monthlyGmv) {
        public Product(String pnk, String name, String link, int row) {
            this(pnk, name, link, row, null, null, null);
        }
    }
    public record Period(String pnk, String grain, LocalDate start, long units, String sourceCell) {}
    public record Tab(String country, List<Product> products, List<Period> periods, List<String> warnings) {}

    private static final Pattern TITLE = Pattern.compile("(?i)^Statistici\\s+(RO|HU|BG)$");
    private static final Pattern QUARTER = Pattern.compile("(?i)^Q([1-4])\\s+(Sales|[0-9]{4})$");
    private static final Pattern YEAR_TOTAL = Pattern.compile("(?i)^Sales\\s+([0-9]{4})$");
    private static final Pattern EMPTY_QUANTITY = Pattern.compile("(?U)\\s*[-–—]?\\s*");
    private static final Pattern HEADER_WHITESPACE = Pattern.compile("(?U)\\s+");
    private static final Map<String, Integer> MONTH_NAMES = new HashMap<>();
    static {
        for (var month : Month.values()) {
            MONTH_NAMES.put(month.getDisplayName(TextStyle.SHORT, Locale.ENGLISH).toLowerCase(Locale.ROOT), month.getValue());
            MONTH_NAMES.put(month.name().toLowerCase(Locale.ROOT), month.getValue());
        }
        MONTH_NAMES.put("sept", 9);
    }

    private record MonthColumn(int col, LocalDate date, String letter) {
        String cell(int row) { return letter + (row + 1); }
    }
    private record Rollup(int col, List<Integer> months, String letter) {}
    private record Layout(int header, int total, int rollupTotal, int pnk, int name, int link,
                          int averagePrice, int unitsPerOrder, int monthlyGmv,
                          List<MonthColumn> months, List<Rollup> rollups) {}
    private static final class Series {
        final Product product;
        final Map<Integer, Period> observations = new LinkedHashMap<>();
        final Set<Integer> conflicts = new HashSet<>();

        Series(Product product) { this.product = product; }
    }

    private MarketStatisticsParser() {}

    public static Optional<String> country(String title) {
        if (title == null) return Optional.empty();
        var m = TITLE.matcher(title.strip());
        return m.matches() ? Optional.of(m.group(1).toUpperCase(Locale.ROOT)) : Optional.empty();
    }

    public static Tab parse(String tabTitle, List<List<Object>> rows) {
        return parse(tabTitle, rows, Set.of());
    }

    /** Extra coverage must come from explicit reporting evidence for this country and month. */
    public static Tab parse(String tabTitle, List<List<Object>> rows, Set<YearMonth> covered) {
        String country = country(tabTitle).orElseThrow(() -> new IllegalArgumentException("Unrecognized statistics tab: " + tabTitle));
        var layout = layout(rows);
        var series = new LinkedHashMap<String, Series>();
        var warnings = new ArrayList<String>();
        var seenMonth = new boolean[layout.months.size()];
        for (int r = layout.header + 1; r < rows.size(); r++) {
            var row = rows.get(r);
            String pnk = string(row, layout.pnk);
            if (pnk.isEmpty() || pnk.startsWith("#") || pnk.equals("-")) {
                if (!string(row, layout.name).isEmpty()) warnings.add("Missing PNK at " + cell(r, layout.pnk));
                continue;
            }
            pnk = pnk.toUpperCase(Locale.ROOT);
            Series item = series.get(pnk);
            if (item == null) {
                var product = new Product(pnk, string(row, layout.name), string(row, layout.link), r + 1,
                        decimal(row, layout.averagePrice), decimal(row, layout.unitsPerOrder),
                        decimal(row, layout.monthlyGmv));
                item = new Series(product);
                series.put(pnk, item);
            } else {
                warnings.add("Duplicate PNK " + pnk + " at rows " + item.product.row + " and " + (r + 1));
            }
            var monthly = new Long[layout.months.size()];
            for (int i = 0; i < monthly.length; i++) {
                var column = layout.months.get(i);
                var value = units(row, column.col, r, warnings);
                if (value == null) continue;
                monthly[i] = value;
                seenMonth[i] = true;
                if (item.conflicts.contains(i)) continue;
                var period = new Period(pnk, "MONTH", column.date, value, column.cell(r));
                var previous = item.observations.putIfAbsent(i, period);
                if (previous != null && previous.units != value) {
                    warnings.add("Conflicting " + pnk + " units at " + previous.sourceCell + " and " + period.sourceCell);
                    item.observations.remove(i);
                    item.conflicts.add(i);
                }
            }
            validateRollups(layout.rollups, monthly, row, r, warnings);
        }

        var periods = new ArrayList<Period>();
        var sums = new long[seenMonth.length];
        for (var item : series.values()) {
            item.observations.forEach((i, period) -> {
                sums[i] = Math.addExact(sums[i], period.units);
                periods.add(period);
            });
        }
        var totals = new Long[seenMonth.length];
        for (int i = 0; i < sums.length; i++) {
            var column = layout.months.get(i);
            var total = units(rows.get(layout.total), column.col, layout.total, warnings);
            if (total == null) {
                if (seenMonth[i]) warnings.add("Missing category total at " + column.cell(layout.total) + " for reported product sales");
                continue;
            }
            if (total == 0 && !seenMonth[i] && !covered.contains(YearMonth.from(column.date))) continue;
            totals[i] = total;
            var address = column.cell(layout.total);
            if (total != sums[i]) warnings.add(address + " reports " + total + " units; identified products sum to " + sums[i]);
            periods.add(new Period(null, "MONTH", column.date, total, address));
        }
        validateRollups(layout.rollups, totals, rows.get(layout.rollupTotal), layout.rollupTotal, warnings);
        return new Tab(country, series.values().stream().map(s -> s.product).toList(), List.copyOf(periods), List.copyOf(warnings));
    }

    private static Layout layout(List<List<Object>> rows) {
        int header = -1, total = -1, pnk = -1, name = -1, link = -1;
        boolean rollupsInHeader = false;
        for (int r = 0; r < Math.min(rows.size(), 12) && header < 0; r++) {
            var row = rows.get(r);
            if (row == null) continue;
            for (int c = 0; c < row.size(); c++) {
                switch (string(row, c).toLowerCase(Locale.ROOT)) {
                    case "tot. sales / m." -> { total = r; rollupsInHeader = true; }
                    case "total vanzari/ luna" -> total = r;
                    case "pnk", "part number key" -> { pnk = c; header = r; }
                    case "nume produs", "product name" -> name = c;
                    case "link" -> link = c;
                }
            }
        }
        if (header < 1 || total < 0 || total >= header - 1 || pnk < 0)
            throw new IllegalArgumentException("Missing product headers or monthly sales total in statistics tab");
        var labels = rows.get(header - 1);
        var years = rows.get(header);
        int averagePrice = -1, unitsPerOrder = -1, monthlyGmv = -1;
        for (int c = 0; c < years.size(); c++) {
            String normalized = HEADER_WHITESPACE.matcher(string(years, c)).replaceAll("").toLowerCase(Locale.ROOT);
            switch (normalized) {
                case "pret", "preț", "preţ" -> averagePrice = c;
                case "unit./order" -> unitsPerOrder = c;
                case "gmw/month", "gmv/month" -> monthlyGmv = c;
            }
        }
        var monthColumns = new ArrayList<MonthColumn>();
        var rollups = new ArrayList<Rollup>();
        var keys = new HashSet<LocalDate>();
        int lastYear = 0;
        int width = Math.max(labels.size(), rows.get(total).size());
        for (int c = pnk + 1; c < width; c++) {
            String label = string(labels, c);
            Integer month = MONTH_NAMES.get(label.toLowerCase(Locale.ROOT));
            if (month != null) {
                String year = String.valueOf(value(years, c));
                if (!year.matches("[12][0-9]{3}(?:\\.0+)?"))
                    throw new IllegalArgumentException("Missing or invalid month year at " + cell(header, c));
                lastYear = new BigDecimal(year).intValueExact();
                var date = LocalDate.of(lastYear, month, 1);
                if (!keys.add(date)) throw new IllegalArgumentException("Duplicate month " + date + " at " + cell(header, c));
                monthColumns.add(new MonthColumn(c, date, toColumnName(c + 1)));
                continue;
            }
            var q = QUARTER.matcher(label);
            var y = YEAR_TOTAL.matcher(label);
            int year, quarter = 0;
            if (q.matches()) {
                year = q.group(2).equalsIgnoreCase("Sales") ? lastYear : Integer.parseInt(q.group(2));
                quarter = Integer.parseInt(q.group(1));
            } else if (y.matches()) {
                year = Integer.parseInt(y.group(1));
            } else if ("Total Sales".equalsIgnoreCase(string(rows.get(total), c))) {
                year = lastYear;
            } else {
                continue;
            }
            var indices = new ArrayList<Integer>();
            for (int i = 0; i < monthColumns.size(); i++) {
                var date = monthColumns.get(i).date;
                if (date.getYear() == year && (quarter == 0 || (date.getMonthValue() - 1) / 3 + 1 == quarter)) indices.add(i);
            }
            if (indices.size() == (quarter == 0 ? 12 : 3)) rollups.add(new Rollup(c, indices, toColumnName(c + 1)));
        }
        if (monthColumns.isEmpty()) throw new IllegalArgumentException("No monthly sales columns in statistics tab");
        return new Layout(header, total, rollupsInHeader ? header : total, pnk, name, link,
                averagePrice, unitsPerOrder, monthlyGmv, monthColumns, rollups);
    }

    private static void validateRollups(List<Rollup> rollups, Long[] monthly, List<Object> row, int rowIndex,
                                        List<String> warnings) {
        for (var rollup : rollups) {
            var actual = units(row, rollup.col, rowIndex, warnings);
            if (actual == null) continue;
            long expected = 0;
            for (var i : rollup.months) if (monthly[i] != null) expected = Math.addExact(expected, monthly[i]);
            if (actual != expected) warnings.add("Rollup at " + rollup.letter + (rowIndex + 1) + " is " + actual
                    + "; monthly units sum to " + expected);
        }
    }

    private static Long units(List<Object> row, int col, int rowIndex, List<String> warnings) {
        var v = value(row, col);
        if (v == null || v instanceof String s && EMPTY_QUANTITY.matcher(s).matches()) return null;
        if (v instanceof Number n) {
            try {
                // Order Quantity is net: some source reports have negative monthly product quantities.
                return new BigDecimal(n.toString()).longValueExact();
            } catch (ArithmeticException | NumberFormatException ignored) {
                // Include source coordinates for unusable numeric cells as well as formula errors.
            }
        }
        warnings.add("Invalid units at " + cell(rowIndex, col));
        return null;
    }

    private static @Nullable BigDecimal decimal(List<Object> row, int col) {
        if (!(value(row, col) instanceof Number number)) return null;
        try {
            return new BigDecimal(number.toString());
        } catch (NumberFormatException invalid) {
            return null;
        }
    }

    private static String cell(int row, int col) { return toColumnName(col + 1) + (row + 1); }
    private static Object value(List<Object> row, int col) {
        return row != null && col >= 0 && col < row.size() ? row.get(col) : null;
    }
    private static String string(List<Object> row, int col) {
        return value(row, col) instanceof String s ? s.strip() : "";
    }
}
