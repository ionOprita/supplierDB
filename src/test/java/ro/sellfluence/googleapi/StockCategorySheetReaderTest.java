package ro.sellfluence.googleapi;

import com.google.api.client.json.gson.GsonFactory;
import com.google.api.client.testing.http.MockHttpTransport;
import com.google.api.client.testing.http.MockLowLevelHttpResponse;
import com.google.api.services.sheets.v4.Sheets;
import com.google.api.services.sheets.v4.model.CellData;
import com.google.api.services.sheets.v4.model.ExtendedValue;
import com.google.api.services.sheets.v4.model.RowData;
import org.junit.jupiter.api.Test;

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
            new StockCategorySheetReader.Settings(LocalDate.of(2022, 1, 1), 5, new BigDecimal("0.5"));

    @Test
    void keepsFormulasForMovementsButOnlyLiteralNumericSalesAsComparisons() {
        var index = index("Trimmers", true);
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
    void distinguishesBlankTemplatesNamedEmptyTabsAndOmittedNames() {
        assertEquals(0, StockCategorySheetReader.lastProductRow(index("", false)));
        assertEquals(9, StockCategorySheetReader.lastProductRow(index("Trimmers", false)));
        assertThrows(IllegalArgumentException.class, () -> StockCategorySheetReader.lastProductRow(index("", true)));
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
        var response = new MockLowLevelHttpResponse().setContentType("application/json").setContent(json);
        var transport = new MockHttpTransport.Builder().setLowLevelHttpResponse(response).build();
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
