package ro.sellfluence.app;

import com.google.api.services.sheets.v4.model.ExtendedValue;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class EmployeeTabSettingsTemplateTest {
    private static final String PRODUCT = "Catalog label";
    private static final String TAB = "1. Product tab";
    private static final List<List<Object>> CATALOG = List.of(List.of("First", "PNK-0"), List.of(PRODUCT, "PNK-1"));

    static List<List<ExtendedValue>> validMirror(String canonicalId) {
        var result = new ArrayList<List<ExtendedValue>>();
        for (int i = 0; i < 400; i++) result.add(new ArrayList<>(Collections.nCopies(29, null)));
        result.get(0).set(2, new ExtendedValue().setNumberValue(3.0));
        result.get(2).set(22, text("Product key"));
        result.get(3).set(0, formula("=QUERY(IMPORTRANGE(\"https://docs.google.com/spreadsheets/d/" + canonicalId
                + "/edit#gid=1665919160\", \"Cons. Date Prod. MIC!A4:BN400\"),"
                + "\"SELECT Col1, Col2, Col3, Col4, Col5, Col6, Col7, Col8, Col9, Col10, Col11, Col12, Col13, "
                + "Col14, Col15, Col16, Col17, Col18, Col19, Col20, Col21, Col22, Col60, Col61, Col62, Col63, "
                + "Col64, Col65, Col66\")"));
        return result;
    }

    static List<ExtendedValue> settingsRow(int row, String label, String tab) {
        String lookup = "=IFERROR(INDEX('Cons. Date Prod. MIC'!W:W,MATCH($B" + row + ",'Cons. Date Prod. MIC'!$C:$C,0)),)";
        String address = "SUBSTITUTE(CELL(\"address\",'" + tab + "'!A4),\"'\",\"\")";
        return Arrays.asList(label == null ? null : text(label), formula(lookup), null,
                tab == null ? null : formula("=LEFT(" + address + ",SEARCH(\"!\"," + address + ")-1)"));
    }

    @Test
    void recognizesTheVerifiedImportAndResolvesTheTwoFormulasAtTheirOwnRows() {
        EmployeeTabSettingsTemplate.verifyImport(validMirror("master-id"), "master-id");
        var rows = List.of(settingsRow(3, PRODUCT, TAB), settingsRow(4, null, null),
                settingsRow(5, "Another label", "2. Product tab"));
        var catalog = new ArrayList<>(CATALOG);
        catalog.add(List.of("Another label", "PNK-2"));
        assertEquals(Map.of("PNK-1", TAB, "PNK-2", "2. Product tab"),
                EmployeeTabSettingsTemplate.mappings(rows, Map.of(TAB, 20, "2. Product tab", 10), catalog, Set.of("PNK-1")));
    }

    @Test
    void rejectsAnotherImportEvenWhenItLooksLikeTheSameCatalog() {
        var wrongSource = validMirror("master-id-copy");
        assertThrows(IllegalStateException.class, () -> EmployeeTabSettingsTemplate.verifyImport(wrongSource, "master-id"));
        var mirror = validMirror("master-id");
        var anchor = mirror.get(3).getFirst();
        anchor.setFormulaValue(anchor.getFormulaValue().replace("Col60", "Col59"));
        assertThrows(IllegalStateException.class, () -> EmployeeTabSettingsTemplate.verifyImport(mirror, "master-id"));
    }

    @Test
    void rejectsShadowedHeadersAndBlockedImportSpills() {
        var mirror = validMirror("id");
        mirror.get(1).set(2, text(PRODUCT));
        assertThrows(IllegalStateException.class, () -> EmployeeTabSettingsTemplate.verifyImport(mirror, "id"));
        mirror.get(1).set(2, null);
        mirror.get(100).set(28, text("value within spill area"));
        assertThrows(IllegalStateException.class, () -> EmployeeTabSettingsTemplate.verifyImport(mirror, "id"));
    }

    @Test
    void rejectsTheWholeFallbackOnAmbiguousMissingOrUnsupportedCatalogData() {
        var rows = List.of(settingsRow(3, PRODUCT, TAB));
        var duplicate = new ArrayList<>(CATALOG);
        duplicate.add(List.of("CATALOG LABEL", "PNK-3"));
        var mixedTypes = new ArrayList<>(CATALOG);
        mixedTypes.add(List.of("Different label", 42));
        for (var catalog : List.of(duplicate, mixedTypes, List.<List<Object>>of(List.of(PRODUCT, "PNK-1")),
                List.<List<Object>>of(List.of("First", "PNK-0"), List.of("Different label", "PNK-1")))) {
            assertThrows(IllegalStateException.class, () -> EmployeeTabSettingsTemplate.mappings(rows,
                    Map.of(TAB, 20), catalog, Set.of("PNK-1")));
        }
        assertThrows(IllegalStateException.class, () -> EmployeeTabSettingsTemplate.mappings(rows,
                Map.of(TAB, 20), CATALOG, Set.of("PNK-1", "PNK-without-settings")));
        assertThrows(IllegalStateException.class, () -> EmployeeTabSettingsTemplate.mappings(
                List.of(settingsRow(3, "Product*", TAB)), Map.of(TAB, 20), CATALOG, Set.of()));
    }

    @Test
    void rejectsUnknownTabsInconsistentReferencesAndLookalikeFormulas() {
        var row = settingsRow(3, PRODUCT, TAB);
        assertThrows(IllegalStateException.class, () -> EmployeeTabSettingsTemplate.mappings(
                List.of(row), Map.of("Renamed tab", 20), CATALOG, Set.of()));
        assertThrows(IllegalStateException.class, () -> EmployeeTabSettingsTemplate.mappings(
                List.of(row), Map.of(TAB, 3), CATALOG, Set.of()));
        var original = row.get(3).getFormulaValue();
        row.set(3, formula(original.replaceFirst("!A4", "!A5")));
        assertThrows(IllegalStateException.class, () -> resolve(row));
        row.set(3, text(original));
        assertThrows(IllegalStateException.class, () -> resolve(row));
        assertThrows(IllegalStateException.class, () -> resolve(settingsRow(4, PRODUCT, TAB)));
    }

    private static Map<String, String> resolve(List<ExtendedValue> row) {
        return EmployeeTabSettingsTemplate.mappings(List.of(row), Map.of(TAB, 20), CATALOG, Set.of("PNK-1"));
    }

    private static ExtendedValue text(String value) { return new ExtendedValue().setStringValue(value); }
    private static ExtendedValue formula(String value) { return new ExtendedValue().setFormulaValue(value); }
}
