package ro.sellfluence.googleapi;

import com.google.api.client.json.gson.GsonFactory;
import com.google.api.client.testing.http.MockHttpTransport;
import com.google.api.client.testing.http.MockLowLevelHttpResponse;
import com.google.api.services.sheets.v4.Sheets;
import com.google.api.services.sheets.v4.model.CellData;
import com.google.api.services.sheets.v4.model.ErrorValue;
import com.google.api.services.sheets.v4.model.ExtendedValue;
import com.google.api.services.sheets.v4.model.GetSpreadsheetByDataFilterRequest;
import com.google.api.services.sheets.v4.model.RowData;
import org.junit.jupiter.api.Test;
import ro.sellfluence.db.StockCategoryReport.TransportSettings;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class StockCategorySheetReaderTest {
    private static final SheetsAPI.SheetGrid TAB = new SheetsAPI.SheetGrid(123, "2. Trim.", 39, 18);
    private static final StockCategorySheetReader.Settings SETTINGS =
            new StockCategorySheetReader.Settings(LocalDate.of(2022, 1, 1), 5, new BigDecimal("0.5"),
                    new TransportSettings(3, 6, 12, 42, 90));

    @Test
    void capturesLabeledTransportSettingsFromSetariAndToleratesIncompleteWorkbooks() {
        var rows = new ArrayList<List<Object>>(Collections.nCopies(22, List.of()));
        rows.set(0, List.of("Data start", 44562));
        rows.set(1, List.of("Nr. zile pana cand luam in calcul datele dintr-o luna noua", 5));
        rows.set(3, List.of("Zile intarziere", 0.5));
        assertEquals(TransportSettings.EMPTY, StockCategorySheetReader.settings(rows.subList(0, 4)).transport());
        String lead = "In cate luni de la plasarea comenzii ajung in stoc produsele ";
        rows.set(15, List.of(lead + "(AIR)", 3));
        rows.set(16, List.of(lead + "(SEA)", 6));
        rows.set(18, List.of("Metoda transport", "Aprox. zile tranzit"));
        rows.set(19, List.of("RAIL", 42));
        rows.set(20, List.of("SEA", 90));
        rows.set(21, List.of("AIR", 12));
        assertEquals(SETTINGS, StockCategorySheetReader.settings(rows));
        rows.set(16, List.of(lead + "(SEA)", 6.5));
        rows.set(19, List.of("RAIL", -1));
        rows.set(20, List.of("SEA", "#REF!"));
        assertEquals(new TransportSettings(3, null, 12, null, null), StockCategorySheetReader.settings(rows).transport());
    }

    @Test
    void keepsFormulasForMovementsButOnlyLiteralNumericSalesAsComparisons() {
        var index = index("Trimmers", true);
        var rows = categoryRows();
        cell(rows, 3, 7, 5709);
        cell(rows, 10, 2, "Trimmer");
        cell(rows, 10, 4, "PNK1");
        cell(rows, 10, 6, false);
        cell(rows, 10, 7, -90); // computed or spilled result
        cell(rows, 10, 8, 7);
        cell(rows, 10, 9, 3);
        cell(rows, 10, 10, -2);
        cell(rows, 10, 11, 1);
        cell(rows, 10, 12, 12345); // computed EOM never becomes a physical inventory
        cell(rows, 10, 13, 0).setUserEnteredValue(new ExtendedValue().setNumberValue(0d));
        var stock = StockCategorySheetReader.stockCounts(List.of(
                List.of("PNK", "Categorie", "Am retras produsul?", 44562, 44575, 44593),
                List.of("PNK1", "Trimmers", false, 0, 234, 910)), LocalDate.of(2022, 1, 20));
        var grid = new SheetsAPI.CategoryGrid(8, rows);
        var source = StockCategorySheetReader.category(TAB, index, grid, SETTINGS, stock).source();
        assertEquals(SETTINGS.transport(), source.transportSettings());
        assertEquals(Map.of("2022-01", new BigDecimal("5709")), source.marketUnits());
        var monthly = source.products().getFirst().months();
        var january = monthly.get("2022-01");
        assertNull(january.manualSales());
        assertEquals(0, BigDecimal.TEN.compareTo(january.imports()));
        assertEquals(new BigDecimal("-2"), january.withdrawals());
        assertEquals(BigDecimal.ONE, january.offset());
        assertEquals(BigDecimal.ZERO, january.openingStock());
        assertEquals(BigDecimal.ZERO, monthly.get("2022-02").manualSales());
        assertNull(monthly.get("2022-02").openingStock());
        cell(rows, 7, 14, "Different heading");
        assertThrows(IllegalArgumentException.class, () -> StockCategorySheetReader.category(TAB, index, grid, SETTINGS, stock));
    }

    @Test
    void capturesSheetMarketShareRatiosAndSkipsMissingOrUnusableResults() {
        var rows = categoryRows();
        var grid = new SheetsAPI.CategoryGrid(8, rows);
        var index = index("Trimmers", false);
        cell(rows, 6, 6, "  Sellfluence MARKETSHARE ");
        cell(rows, 6, 7, 1.125).setUserEnteredValue(new ExtendedValue().setFormulaValue("=G5/G3"));
        cell(rows, 6, 13, 0);
        var source = StockCategorySheetReader.category(TAB, index, grid, SETTINGS, Map.of()).source();
        assertEquals(Map.of("2022-01", new BigDecimal("1.125"), "2022-02", BigDecimal.ZERO), source.sheetMarketShare());

        cell(rows, 6, 6, "Different total");
        assertTrue(StockCategorySheetReader.category(TAB, index, grid, SETTINGS, Map.of()).source().sheetMarketShare().isEmpty());
        cell(rows, 6, 6, " Marketshare");
        cell(rows, 6, 7, "—");
        cell(rows, 6, 13, "").setEffectiveValue(new ExtendedValue().setErrorValue(new ErrorValue().setType("DIVIDE_BY_ZERO")));
        assertTrue(StockCategorySheetReader.category(TAB, index, grid, SETTINGS, Map.of()).source().sheetMarketShare().isEmpty());
    }

    private static ArrayList<RowData> categoryRows() {
        var rows = new ArrayList<RowData>();
        for (int i = 0; i < 9; i++) rows.add(new RowData().setValues(new ArrayList<>(Collections.nCopies(17, null))));
        cell(rows, 2, 2, "Trimmers");
        cell(rows, 2, 6, "Data");
        cell(rows, 3, 6, "Tot. cat. sales/month");
        cell(rows, 2, 7, 44562);
        cell(rows, 2, 13, 44593);
        for (int col : List.of(7, 13)) {
            cell(rows, 7, col, "Sales");
            cell(rows, 7, col + 1, "Imports");
            cell(rows, 7, col + 3, "Retrageri");
            cell(rows, 7, col + 4, "Offset");
            cell(rows, 7, col + 5, "Stock EOM");
        }
        return rows;
    }

    @Test
    void distinguishesBlankTemplatesNamedEmptyTabsAndOmittedNames() {
        assertEquals(0, StockCategorySheetReader.lastProductRow(index("", false)));
        assertEquals(9, StockCategorySheetReader.lastProductRow(index("Trimmers", false)));
        assertThrows(IllegalArgumentException.class, () -> StockCategorySheetReader.lastProductRow(index("", true)));
    }

    @Test
    void readsOnlyHeaderRowsByWorkbookAndTabIdForExistingSnapshots() throws IOException {
        String response = """
                {"sheets":[{"properties":{"sheetId":123},"data":[{"startRow":1,"startColumn":1,"rowData":[
                {"values":[{},{},{},{},{"effectiveValue":{"stringValue":"Data"}},{"effectiveValue":{"numberValue":44562}},
                           {},{},{},{},{},{"effectiveValue":{"numberValue":44593}}]}, {}, {}, {},
                {"values":[{},{},{},{},{"effectiveValue":{"stringValue":" Marketshare"}},{"effectiveValue":{"numberValue":0.042}},
                           {},{},{},{},{},{"effectiveValue":{"numberValue":0}}]}
                ]}]}]}
                """;
        var transport = transport(response);
        var rows = api(transport).readCategoryHeaders(123);
        assertEquals(Map.of("2022-01", new BigDecimal("0.042"), "2022-02", BigDecimal.ZERO), StockCategorySheetReader.marketShares(rows));
        var request = transport.getLowLevelHttpRequest();
        assertTrue(request.getUrl().contains("/spreadsheets/id:getByDataFilter?"));
        var body = GsonFactory.getDefaultInstance().fromString(request.getContentAsString(), GetSpreadsheetByDataFilterRequest.class);
        assertEquals(1, body.getDataFilters().size());
        var range = body.getDataFilters().getFirst().getGridRange();
        assertEquals(123, range.getSheetId());
        assertEquals(1, range.getStartRowIndex());
        assertEquals(6, range.getEndRowIndex());
        assertEquals(1, range.getStartColumnIndex());
        assertThrows(IOException.class, () -> api(response).readCategoryHeaders(321));
    }

    @Test
    void acceptsOnlyTheRequestedSheetAndRectangleBeforeParsing() throws IOException {
        String response = """
                {"sheets":[{"properties":{"sheetId":123,"index":8},
                 "data":[{"startRow":1,"startColumn":1,"rowData":[{"values":[
                 {"effectiveValue":{"numberValue":9},"userEnteredValue":{"numberValue":9}},
                 {"effectiveValue":{"numberValue":5}}]}]}]}]}
                """;
        var grid = api(response).readCategoryCells(TAB, 10);
        assertEquals(8, grid.position());
        var cells = grid.rows().getFirst().getValues();
        assertEquals(9d, cells.getFirst().getUserEnteredValue().getNumberValue());
        assertNull(cells.get(1).getUserEnteredValue());
        assertThrows(IOException.class, () -> api(response.replace("123", "124")).readCategoryCells(TAB, 10));
        assertThrows(IOException.class, () -> api("{\"sheets\":[]}").readCategoryCells(TAB, 10));
    }

    private static SheetsAPI api(String json) {
        return api(transport(json));
    }

    private static MockHttpTransport transport(String json) {
        var response = new MockLowLevelHttpResponse().setContentType("application/json").setContent(json);
        return new MockHttpTransport.Builder().setLowLevelHttpResponse(response).build();
    }

    private static SheetsAPI api(MockHttpTransport transport) {
        var service = new Sheets.Builder(transport, GsonFactory.getDefaultInstance(), null).setApplicationName("test").build();
        return new SheetsAPI("test", "id", "S. Stocuri", service, _ -> {});
    }

    private static List<List<Object>> index(String name, boolean hasProduct) {
        var rows = new ArrayList<List<Object>>(Collections.nCopies(8, List.of()));
        rows.set(0, List.of(name));
        rows.set(7, List.of("Produse:", "Entitate", "PNK", "Categorie", "Am retras produsul"));
        if (hasProduct) rows.add(List.of("Trimmer", "Firm", "PNK1", "Trimmers", false));
        return rows;
    }
    private static CellData cell(List<RowData> rows, int row, int col, Object value) {
        var typed = new ExtendedValue();
        if (value instanceof Number n) typed.setNumberValue(n.doubleValue());
        else if (value instanceof Boolean b) typed.setBoolValue(b);
        else typed.setStringValue(value.toString());
        var cell = new CellData().setEffectiveValue(typed);
        rows.get(row - 2).getValues().set(col - 2, cell);
        return cell;
    }
}
