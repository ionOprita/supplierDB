package ro.sellfluence.app;

import com.google.api.services.sheets.v4.model.ExtendedValue;
import org.junit.jupiter.api.Test;
import ro.sellfluence.db.ProductTable.EmployeeSheetTabUpdate;
import ro.sellfluence.db.ProductTable.ProductInfo;
import ro.sellfluence.googleapi.EmployeeTransferWorkbook;

import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static ro.sellfluence.apphelper.Defaults.mainSpreadsheet;

class UpdateProductEmployeeSheetTabsFromSheetsTest {

    @Test
    void timeoutResolvesVerifiedTemplateWhileHealthyWorkbookUsesCalculatedSettings() {
        var catalog = new EmployeeTransferWorkbook("catalog-id") {
            @Override
            public List<List<Object>> getEmployeeTabCatalog(String sheetName) {
                assertEquals("Cons. Date Prod. MIC", sheetName);
                return List.of(List.of("First", "PNK-FIRST"), List.of("Widget", "PNK-1"));
            }
        };
        var delayed = new EmployeeTransferWorkbook("Delayed") {
            @Override
            public List<List<Object>> getEmployeeTabSettings() throws SocketTimeoutException {
                throw new SocketTimeoutException("Read timed out");
            }

            @Override
            public List<SheetGrid> getSheetGrids() {
                return List.of(new SheetGrid(1, "Setari", 3, 5), new SheetGrid(2, "Widget tab", 10, 14),
                        new SheetGrid(3, "Cons. Date Prod. MIC", 400, 29));
            }

            @Override
            public List<List<ExtendedValue>> getUserEnteredCells(String name, int firstRow, int lastRow,
                                                                   int firstColumn, int lastColumn) {
                if (name.equals("Setari")) {
                    assertEquals(List.of(3, 3, 2, 5), List.of(firstRow, lastRow, firstColumn, lastColumn));
                    return List.of(EmployeeTabSettingsTemplateTest.settingsRow(3, "Widget", "Widget tab"));
                }
                assertEquals("Cons. Date Prod. MIC", name);
                assertEquals(List.of(1, 400, 1, 29), List.of(firstRow, lastRow, firstColumn, lastColumn));
                return EmployeeTabSettingsTemplateTest.validMirror(catalog.getSpreadSheetId());
            }
        };
        var workbooks = Map.of("Delayed", delayed, "Healthy", healthyWorkbook(), mainSpreadsheet, catalog);
        var products = List.of(product("PNK-1", "C1", "Delayed", "Old tab"),
                product("PNK-2", "C2", "Healthy", "Old tab"));
        var writes = new ArrayList<EmployeeSheetTabUpdate>();
        UpdateProductEmployeeSheetTabsFromSheets.updateEmployeeSheetTabs(products, workbooks::get,
                updates -> { writes.addAll(updates); return updates.size(); });
        assertEquals(List.of(new EmployeeSheetTabUpdate("C1", "PNK-1", "Delayed", "Widget tab"),
                new EmployeeSheetTabUpdate("C2", "PNK-2", "Healthy", "Healthy tab")), writes);
    }

    @Test
    void failedTemplateLeavesEverySavedMappingForThatWorkbookAndUpdatesHealthyPeers() {
        var delayed = new EmployeeTransferWorkbook("Delayed") {
            @Override
            public List<List<Object>> getEmployeeTabSettings() throws SocketTimeoutException {
                throw new SocketTimeoutException("Read timed out");
            }

            @Override
            public List<SheetGrid> getSheetGrids() {
                return List.of(new SheetGrid(1, "Other", 100, 14));
            }
        };
        var workbooks = Map.of("Delayed", delayed, "Healthy", healthyWorkbook());
        var products = List.of(product("PNK-1", "C1", "Delayed", "Saved 1"),
                product("PNK-3", "C3", "Delayed", "Saved 3"), product("PNK-2", "C2", "Healthy", "Saved 2"));
        var writes = new ArrayList<EmployeeSheetTabUpdate>();
        var failure = assertThrows(RuntimeException.class, () ->
                UpdateProductEmployeeSheetTabsFromSheets.updateEmployeeSheetTabs(products, workbooks::get,
                        updates -> { writes.addAll(updates); return updates.size(); }));
        assertTrue(failure.getMessage().contains("1 of 2"));
        assertEquals("Missing Setari tab.", failure.getSuppressed()[0].getCause().getMessage());
        assertEquals(List.of(new EmployeeSheetTabUpdate("C2", "PNK-2", "Healthy", "Healthy tab")), writes);
    }

    private static EmployeeTransferWorkbook healthyWorkbook() {
        return new EmployeeTransferWorkbook("Healthy") {
            @Override
            public List<List<Object>> getEmployeeTabSettings() {
                return List.of(List.of(), List.of(), List.of("PNK-2", "Healthy tab"));
            }
        };
    }

    @Test
    void mappingsFromSkipsHeadersAndMalformedRows() {
        var rows = List.of(
                List.<Object>of("Header C", "Header E"),
                List.<Object>of("Second header C", "Second header E"),
                List.<Object>of("PNK-1", "Tab 1"),
                List.<Object>of("PNK without a tab"),
                List.<Object>of(42, "Tab for a non-string PNK"),
                List.<Object>of("", "Tab for a blank PNK"),
                List.<Object>of("PNK with a blank tab", "  "),
                List.<Object>of("PNK-2", "Tab 2")
        );

        var mappings = UpdateProductEmployeeSheetTabsFromSheets.mappingsFrom(rows);

        assertEquals(Map.of("PNK-1", "Tab 1", "PNK-2", "Tab 2"), mappings);
    }

    @Test
    void mappingsFromUsesTheLastTabForADuplicatePNK() {
        var rows = List.of(
                List.<Object>of("Header C", "Header E"),
                List.<Object>of("Second header C", "Second header E"),
                List.<Object>of("PNK-1", "Old tab"),
                List.<Object>of("PNK-1", "Current tab")
        );

        var mappings = UpdateProductEmployeeSheetTabsFromSheets.mappingsFrom(rows);

        assertEquals(Map.of("PNK-1", "Current tab"), mappings);
    }

    @Test
    void tabUpdatesForClearsMissingMappingsIncludingProductsWithoutAPNK() {
        var products = List.of(
                product("PNK-1", "CODE-1", "Employee sheet", "Old tab 1"),
                product("PNK-2", "CODE-2", "Employee sheet", "Old tab 2"),
                product("", "CODE-3", "Employee sheet", "Old tab 3"),
                product(null, "CODE-4", "Employee sheet", "Old tab 4")
        );

        var updates = UpdateProductEmployeeSheetTabsFromSheets.tabUpdatesFor(
                products,
                Map.of("PNK-1", "New tab 1")
        );

        assertEquals(
                List.of(
                        new EmployeeSheetTabUpdate("CODE-1", "PNK-1", "Employee sheet", "New tab 1"),
                        new EmployeeSheetTabUpdate("CODE-2", "PNK-2", "Employee sheet", null),
                        new EmployeeSheetTabUpdate("CODE-3", "", "Employee sheet", null),
                        new EmployeeSheetTabUpdate("CODE-4", null, "Employee sheet", null)
                ),
                updates
        );
    }

    private static ProductInfo product(String pnk, String productCode, String sheetName, String tabName) {
        return new ProductInfo(
                pnk,
                productCode,
                "Z. 1 - Test product",
                null,
                false,
                false,
                null,
                null,
                sheetName,
                tabName
        );
    }
}
