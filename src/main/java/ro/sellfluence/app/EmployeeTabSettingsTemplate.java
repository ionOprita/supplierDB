package ro.sellfluence.app;

import com.google.api.services.sheets.v4.model.ExtendedValue;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Reconstructs settings only for the known catalog import, lookup and tab-name formulas. */
final class EmployeeTabSettingsTemplate {
    static final String CATALOG_TAB = "Cons. Date Prod. MIC";
    private static final String PROJECTION = "SELECT Col1, Col2, Col3, Col4, Col5, Col6, Col7, Col8, Col9, Col10, "
            + "Col11, Col12, Col13, Col14, Col15, Col16, Col17, Col18, Col19, Col20, Col21, Col22, "
            + "Col60, Col61, Col62, Col63, Col64, Col65, Col66";
    private static final Pattern CELL_ADDRESS = Pattern.compile("CELL\\(\"address\",'([^'!\\r\\n]+)'!A([1-9][0-9]*)\\)");

    private EmployeeTabSettingsTemplate() {}

    static void verifyImport(List<List<ExtendedValue>> rawMirror, String canonicalId) {
        if (canonicalId == null || canonicalId.isBlank() || rawMirror.size() != 400) {
            throw invalid("Incomplete catalog mirror");
        }
        String prefix = "=QUERY(IMPORTRANGE(\"https://docs.google.com/spreadsheets/d/" + canonicalId + "/edit";
        String suffix = "\", \"" + CATALOG_TAB + "!A4:BN400\"),\"" + PROJECTION + "\")";
        var anchorPattern = Pattern.compile(Pattern.quote(prefix) + "(?:#gid=[0-9]+)?" + Pattern.quote(suffix));
        for (int i = 0; i < rawMirror.size(); i++) {
            var row = rawMirror.get(i);
            if (row.size() != 29) throw invalid("Incomplete catalog mirror");
            for (int j = 0; j < row.size(); j++) {
                var cell = row.get(j);
                if (i == 3 && j == 0) {
                    if (!anchorPattern.matcher(formula(cell)).matches()) throw invalid("Unrecognized catalog import");
                } else if (i < 3) {
                    // A header formula could spill into column C, or a label in C could shadow a product.
                    if (cell != null && (cell.getFormulaValue() != null || j == 2 && cell.getNumberValue() == null)) {
                        throw invalid("Unrecognized catalog header");
                    }
                } else if (cell != null) {
                    throw invalid("Catalog import area contains another value");
                }
            }
        }
    }

    static Map<String, String> mappings(List<List<ExtendedValue>> settingsRows, Map<String, Integer> tabRowCounts,
                                        List<List<Object>> catalogRows, Set<String> requiredPnks) {
        // QUERY can coerce minority types to null. Only the known text catalog is reproducible.
        for (var pair : catalogRows) {
            if (pair.size() != 2 || pair.stream().anyMatch(v -> v != null && !(v instanceof String))) {
                throw invalid("Unsupported catalog column type");
            }
        }
        var mapped = new LinkedHashMap<String, String>();
        for (int index = 0; index < settingsRows.size(); index++) {
            var cells = settingsRows.get(index);
            if (cells.size() != 4) throw invalid("Incomplete settings row");
            int row = index + 3;
            var label = cells.get(0);
            var lookup = cells.get(1);
            var tab = cells.get(3);
            String expectedLookup = "=IFERROR(INDEX('" + CATALOG_TAB + "'!W:W,MATCH($B" + row
                    + ",'" + CATALOG_TAB + "'!$C:$C,0)),)";
            if (label == null && tab == null && (lookup == null || expectedLookup.equals(formula(lookup)))) continue;
            if (label == null || label.getStringValue() == null || label.getStringValue().isBlank()
                    || !expectedLookup.equals(formula(lookup))) {
                throw invalid("Unrecognized settings lookup in row " + row);
            }
            var pnk = findPnk(label.getStringValue(), catalogRows, row);
            var title = tabTitle(formula(tab), tabRowCounts, row);
            if (mapped.putIfAbsent(pnk, title) != null) throw invalid("Duplicate settings mapping in row " + row);
        }
        if (!mapped.keySet().containsAll(requiredPnks)) throw invalid("Settings do not cover every assigned product");
        return Map.copyOf(mapped);
    }

    private static String findPnk(String label, List<List<Object>> catalog, int settingsRow) {
        if (label.matches("(?s).*[?*~].*")) throw invalid("Wildcard lookup in row " + settingsRow);
        String pnk = null;
        for (int i = 0; i < catalog.size(); i++) {
            var pair = catalog.get(i);
            if (!(pair.get(0) instanceof String name) || !name.equalsIgnoreCase(label)) continue;
            // QUERY infers its header count. Do not rely on the first imported row being data.
            if (i == 0 || pnk != null || !name.equals(label)
                    || !(pair.get(1) instanceof String key) || key.isBlank() || key.startsWith("#")) {
                throw invalid("Ambiguous or unsupported catalog match in row " + settingsRow);
            }
            pnk = key;
        }
        if (pnk == null) throw invalid("Catalog match missing in row " + settingsRow);
        return pnk;
    }

    private static String tabTitle(String expression, Map<String, Integer> tabRowCounts, int row) {
        var address = CELL_ADDRESS.matcher(expression);
        if (address.find()) {
            var title = address.group(1);
            String cleaned = "SUBSTITUTE(" + address.group() + ",\"'\",\"\")";
            String expected = "=LEFT(" + cleaned + ",SEARCH(\"!\"," + cleaned + ")-1)";
            if (expected.equals(expression)) {
                try {
                    if (Integer.parseInt(address.group(2)) <= tabRowCounts.getOrDefault(title, 0)) return title;
                } catch (NumberFormatException ignored) {
                    // A row outside the integer range cannot be inside the sheet grid.
                }
            }
        }
        throw invalid("Unrecognized destination formula in row " + row);
    }

    private static String formula(ExtendedValue cell) {
        return cell != null && cell.getFormulaValue() != null ? cell.getFormulaValue() : "";
    }

    private static IllegalStateException invalid(String reason) {
        return new IllegalStateException("Cannot verify employee settings. " + reason + ".");
    }
}
