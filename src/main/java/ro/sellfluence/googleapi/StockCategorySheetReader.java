package ro.sellfluence.googleapi;

import com.google.api.services.sheets.v4.model.CellData;
import com.google.api.services.sheets.v4.model.ExtendedValue;
import com.google.api.services.sheets.v4.model.RowData;
import ro.sellfluence.db.StockCategoryMarketLinks;
import ro.sellfluence.db.StockCategoryReport.Movement;
import ro.sellfluence.db.StockCategoryReport.Source;
import ro.sellfluence.db.StockCategoryReport.SourceProduct;
import ro.sellfluence.db.StockCategoryReport.TransportSettings;
import ro.sellfluence.googleapi.SheetsAPI.SheetGrid;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

import static ro.sellfluence.apphelper.Defaults.defaultGoogleApp;
import static ro.sellfluence.support.UsefulMethods.sheetToLocalDate;
import static ro.sellfluence.support.UsefulMethods.toColumnName;

/** Read the numbered category tabs, capturing only inputs used by the stock report. */
public final class StockCategorySheetReader {
    private StockCategorySheetReader() {}
    public record Capture(String group, String spreadsheetId, List<Tab> categories) {}
    public record Tab(int sheetId, String title, int position, Source source) {}
    record Settings(LocalDate first, int startAfterDays, BigDecimal delay, TransportSettings transport) {}

    static TransportSettings readTransportSettings(String spreadsheetId) throws IOException {
        var book = SheetsAPI.getReadOnlySpreadSheetById(defaultGoogleApp, spreadsheetId);
        return transportSettings(book.getRawValueRanges(List.of("'Setari'!B20:C26")).getFirst());
    }

    public static Map<String, BigDecimal> readMarketShares(String spreadsheetId, int sheetId) throws IOException {
        var book = SheetsAPI.getReadOnlySpreadSheetById(defaultGoogleApp, spreadsheetId);
        return marketShares(book.readCategoryHeaders(sheetId));
    }

    public static Capture read(String group, LocalDate today) throws IOException {
        String name = group + ". Stocuri";
        var book = SheetsAPI.getReadOnlySpreadSheetByName(defaultGoogleApp, name);
        if (book == null) throw new IOException("No visible workbook with the exact name " + name);
        var tabs = book.readSheetGrids();
        var counts = tabs.stream().filter(tab -> tab.title().equals("Stoc la data")).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Missing Stoc la data tab"));
        var categories = tabs.stream().filter(tab -> tab.title().matches("[0-9]+\\.\\s*.*")).toList();
        if (categories.isEmpty()) throw new IllegalArgumentException("Missing numbered category tabs in " + name);
        var ranges = new ArrayList<String>();
        ranges.add("'Setari'!B5:C26");
        ranges.add("'Stoc la data'!D2:" + toColumnName(counts.columns()) + counts.rows());
        for (var tab : categories) ranges.add("'" + tab.title().replace("'", "''") + "'!B2:F" + tab.rows());
        var values = book.getRawValueRanges(ranges);
        var settings = settings(values.get(0));
        var physical = stockCounts(values.get(1), today);
        var captured = new ArrayList<Tab>();
        for (int i = 0; i < categories.size(); i++) {
            var tab = categories.get(i);
            var index = values.get(i + 2);
            try {
                int lastRow = lastProductRow(index);
                if (lastRow == 0) continue;
                var grid = book.readCategoryCells(tab, lastRow);
                var category = category(tab, index, grid, settings, physical);
                var link = StockCategoryMarketLinks.verified(book.getSpreadSheetId(), category.sheetId(), category.title());
                if (link != null) {
                    var source = category.source();
                    category = new Tab(category.sheetId(), category.title(), category.position(), new Source(source.spreadsheetId(),
                            source.firstMonth(), source.lastMonth(), source.startAfterDays(), source.delayDays(), source.marketUnits(),
                            source.products(), source.sheetMarketShare(), source.transportSettings(), link));
                }
                captured.add(category);
            } catch (IllegalArgumentException ex) {
                throw new IllegalArgumentException(name + " / " + tab.title() + ": " + ex.getMessage(), ex);
            }
        }
        if (captured.isEmpty()) throw new IllegalArgumentException("No named category in " + name);
        return new Capture(group, book.getSpreadSheetId(), captured);
    }

    // Ranges are trimmed by the API, including trailing empty rows and cells.
    private static <T> T at(List<T> values, int index) {
        return values != null && index >= 0 && index < values.size() ? values.get(index) : null;
    }
    private static Object raw(List<List<Object>> rows, int row, int col) {
        return at(at(rows, row), col);
    }
    private static boolean blank(Object cell) {
        return cell == null || cell instanceof String s && s.isBlank();
    }
    private static String text(Object value) {
        if (blank(value)) return null;
        if (!(value instanceof String text) || text.startsWith("#")) throw new IllegalArgumentException("Expected text, got " + value);
        return text.strip();
    }
    private static BigDecimal number(Object value) {
        if (blank(value)) return null;
        if (!(value instanceof Number n)) throw new IllegalArgumentException("Expected a numeric cell, got " + value);
        return new BigDecimal(n.toString()).stripTrailingZeros();
    }
    private static LocalDate date(Object value) {
        var serial = number(value);
        if (serial == null || serial.scale() > 0) throw new IllegalArgumentException("Expected a whole Sheets date serial");
        return sheetToLocalDate(serial);
    }
    private static void expect(Object actual, String label) {
        if (!label.equals(actual)) throw new IllegalArgumentException("Expected column or row label '" + label + "', got " + actual);
    }

    static Settings settings(List<List<Object>> rows) {
        expect(raw(rows, 0, 0), "Data start");
        expect(raw(rows, 1, 0), "Nr. zile pana cand luam in calcul datele dintr-o luna noua");
        expect(raw(rows, 3, 0), "Zile intarziere");
        var first = date(raw(rows, 0, 1));
        var start = number(raw(rows, 1, 1));
        var delay = number(raw(rows, 3, 1));
        if (first.getDayOfMonth() != 1 || start == null || delay == null || start.signum() < 0 || delay.signum() < 0)
            throw new IllegalArgumentException("Invalid month or forecast settings in Setari!C5:C8");
        // The transport section starts at row 20; older workbooks can end before this row.
        var transportRows = rows.subList(Math.min(15, rows.size()), rows.size());
        return new Settings(first, start.intValueExact(), delay, transportSettings(transportRows));
    }

    static TransportSettings transportSettings(List<List<Object>> rows) {
        Integer airMonths = null, seaMonths = null, airDays = null, railDays = null, seaDays = null;
        for (var row : rows) {
            if (!(at(row, 0) instanceof String text) || !(at(row, 1) instanceof Number number)) continue;
            int amount;
            try {
                amount = new BigDecimal(number.toString()).intValueExact();
            } catch (ArithmeticException | NumberFormatException ignored) {
                continue;
            }
            if (amount < 0) continue;
            String label = text.strip().toUpperCase(Locale.ROOT);
            if (label.contains("LUNI") && label.endsWith("(AIR)")) airMonths = amount;
            else if (label.contains("LUNI") && label.endsWith("(SEA)")) seaMonths = amount;
            else switch (label) {
                case "AIR" -> airDays = amount;
                case "RAIL" -> railDays = amount;
                case "SEA" -> seaDays = amount;
            }
        }
        return new TransportSettings(airMonths, seaMonths, airDays, railDays, seaDays);
    }

    /** Counts are keyed by PNK and the actual date of inventory. Midmonth counts are not opening stock. */
    static Map<String, Map<String, BigDecimal>> stockCounts(List<List<Object>> rows, LocalDate today) {
        expect(raw(rows, 0, 0), "PNK");
        var dates = new LinkedHashMap<Integer, String>();
        for (int c = 3; c < rows.getFirst().size(); c++) {
            var value = raw(rows, 0, c);
            if (blank(value)) continue;
            var day = date(value);
            if (day.getDayOfMonth() != 1 || day.isAfter(today)) continue;
            var month = YearMonth.from(day).toString();
            if (dates.containsValue(month)) throw new IllegalArgumentException("Repeated physical inventory date " + month);
            dates.put(c, month);
        }
        var result = new HashMap<String, Map<String, BigDecimal>>();
        for (int i = 1; i < rows.size(); i++) {
            String pnk = text(raw(rows, i, 0));
            if (pnk == null) continue;
            var months = new LinkedHashMap<String, BigDecimal>();
            for (var entry : dates.entrySet()) {
                var value = number(raw(rows, i, entry.getKey()));
                if (value != null && value.signum() < 0)
                    throw new IllegalArgumentException("Negative physical inventory for " + pnk + " in " + entry.getValue());
                if (value != null) months.put(entry.getValue(), value);
            }
            if (result.put(pnk, months) != null) throw new IllegalArgumentException("Repeated inventory PNK " + pnk);
        }
        return result;
    }

    static int lastProductRow(List<List<Object>> index) {
        expect(raw(index, 7, 0), "Produse:");
        expect(raw(index, 7, 1), "Entitate");
        expect(raw(index, 7, 2), "PNK");
        expect(raw(index, 7, 3), "Categorie");
        expect(raw(index, 7, 4), "Am retras produsul");
        int last = 9;
        for (int i = 8; i < index.size(); i++) {
            if (!blank(raw(index, i, 0)) || !blank(raw(index, i, 2))) last = i + 2;
        }
        if (!blank(raw(index, 0, 0))) return last;
        if (last > 9) throw new IllegalArgumentException("Product present but no category in B2");
        return 0;
    }

    private static CellData cell(List<RowData> rows, int sheetRow, int sheetColumn) {
        var row = at(rows, sheetRow - 2);
        return row == null ? null : at(row.getValues(), sheetColumn - 2);
    }
    private static ExtendedValue effectiveValue(List<RowData> rows, int row, int col) {
        var cell = cell(rows, row, col);
        return cell == null ? null : cell.getEffectiveValue();
    }
    private static Object value(List<RowData> rows, int row, int col) {
        var v = effectiveValue(rows, row, col);
        if (v == null) return null;
        if (v.getErrorValue() != null) throw new IllegalArgumentException("Sheet error: " + v.getErrorValue().getType());
        if (v.getNumberValue() != null) return v.getNumberValue();
        if (v.getBoolValue() != null) return v.getBoolValue();
        return v.getStringValue();
    }
    private static BigDecimal nonzero(BigDecimal value) {
        return value == null || value.signum() == 0 ? null : value;
    }

    static Map<String, BigDecimal> marketShares(List<RowData> rows) {
        var shareHeader = effectiveValue(rows, 6, 6);
        String label = shareHeader == null ? null : shareHeader.getStringValue();
        if (label == null || !label.strip().matches("(?i)(?:.+\\s+)?marketshare")) return Map.of();
        expect(value(rows, 2, 6), "Data");
        var result = new LinkedHashMap<String, BigDecimal>();
        int lastColumn = rows.getFirst().getValues().size() + 1;
        for (int c = 7; c <= lastColumn; c += 6) {
            var serial = value(rows, 2, c);
            if (blank(serial)) continue;
            var month = date(serial);
            if (month.getDayOfMonth() != 1) throw new IllegalArgumentException("Invalid month at " + toColumnName(c) + "2");
            var share = effectiveValue(rows, 6, c);
            // The numeric result is already a ratio. Blanks, placeholders and formula errors have no estimate.
            if (share != null && share.getNumberValue() != null)
                result.put(YearMonth.from(month).toString(), number(share.getNumberValue()));
        }
        return result;
    }

    static Tab category(SheetGrid tab, List<List<Object>> index, SheetsAPI.CategoryGrid grid,
                        Settings settings, Map<String, Map<String, BigDecimal>> stock) {
        var rows = grid.rows();
        String title = text(value(rows, 2, 2));
        if (title == null || !title.equals(text(raw(index, 0, 0)))) throw new IllegalArgumentException("Category changed during capture");
        expect(value(rows, 2, 6), "Data");
        expect(value(rows, 3, 6), "Tot. cat. sales/month");
        var months = new ArrayList<String>();
        var market = new LinkedHashMap<String, BigDecimal>();
        LocalDate expected = settings.first();
        boolean ended = false;
        for (int c = 7; c <= tab.columns(); c += 6) {
            var serial = value(rows, 2, c);
            if (blank(serial) && blank(value(rows, 7, c))) {
                ended = true;
                continue;
            }
            if (ended || !date(serial).equals(expected) || c + 5 > tab.columns())
                throw new IllegalArgumentException("Invalid six-column month starting at " + toColumnName(c) + "2");
            expect(value(rows, 7, c), "Sales");
            expect(value(rows, 7, c + 1), "Imports");
            expect(value(rows, 7, c + 3), "Retrageri");
            expect(value(rows, 7, c + 4), "Offset");
            expect(value(rows, 7, c + 5), "Stock EOM");
            String month = YearMonth.from(expected).toString();
            months.add(month);
            var volume = number(value(rows, 3, c));
            if (volume != null) market.put(month, volume);
            expected = expected.plusMonths(1);
        }
        if (months.isEmpty()) throw new IllegalArgumentException("Missing category months");
        var products = new ArrayList<SourceProduct>();
        int last = lastProductRow(index);
        for (int row = 10; row <= last; row++) {
            String name = text(value(rows, row, 2)), pnk = text(value(rows, row, 4));
            if (!Objects.equals(name, text(raw(index, row - 2, 0))) || !Objects.equals(pnk, text(raw(index, row - 2, 2))))
                throw new IllegalArgumentException("Product changed during capture at row " + row);
            if (name == null && pnk == null) continue;
            if (name == null) throw new IllegalArgumentException("Missing product name at row " + row);
            var withdrawn = value(rows, row, 6);
            if (!blank(withdrawn) && !(withdrawn instanceof Boolean)) throw new IllegalArgumentException("Expected checkbox at F" + row);
            var movements = new LinkedHashMap<String, Movement>();
            var opening = pnk == null ? Map.<String, BigDecimal>of() : stock.getOrDefault(pnk, Map.of());
            for (int m = 0; m < months.size(); m++) {
                int col = 7 + m * 6;
                String month = months.get(m);
                var salesCell = cell(rows, row, col);
                var input = salesCell == null ? null : salesCell.getUserEnteredValue();
                var manual = input == null ? null : number(input.getNumberValue());
                var first = number(value(rows, row, col + 1));
                var second = number(value(rows, row, col + 2));
                var imports = nonzero(Objects.requireNonNullElse(first, BigDecimal.ZERO)
                        .add(Objects.requireNonNullElse(second, BigDecimal.ZERO)));
                var withdrawals = nonzero(number(value(rows, row, col + 3)));
                var offset = nonzero(number(value(rows, row, col + 4)));
                var counted = opening.get(month);
                if (imports != null || withdrawals != null || offset != null || counted != null || manual != null)
                    movements.put(month, new Movement(imports, withdrawals, offset, counted, manual == null ? null : manual.abs()));
            }
            products.add(new SourceProduct(name, text(value(rows, row, 3)), pnk, Boolean.TRUE.equals(withdrawn), movements));
        }
        return new Tab(tab.sheetId(), title, grid.position(), new Source(null, months.getFirst(), months.getLast(),
                settings.startAfterDays(), settings.delay(), market, products, marketShares(rows), settings.transport()));
    }
}
