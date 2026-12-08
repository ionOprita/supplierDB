package ro.sellfluence.googleapi;

import com.google.api.client.json.gson.GsonFactory;
import com.google.api.client.testing.http.MockHttpTransport;
import com.google.api.client.testing.http.MockLowLevelHttpResponse;
import com.google.api.services.sheets.v4.Sheets;
import com.google.api.services.sheets.v4.model.CellData;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SheetsAPITest {
    @Test
    void columnReadQuotesTabNamesAndPreservesEmptyRowPositions() {
        var response = new MockLowLevelHttpResponse().setContentType("application/json")
                .setContent("{\"values\":[[\"Header\",\"\",\"123\"]]}");
        var transport = new MockHttpTransport.Builder().setLowLevelHttpResponse(response).build();
        var sheets = new Sheets.Builder(transport, GsonFactory.getDefaultInstance(), null)
                .setApplicationName("test").build();
        var api = new SheetsAPI("test", "id", "employee", sheets, _ -> {});

        assertEquals(List.of("Header", "", "123"), api.getColumn("Employee's orders", "A"));
        String url = URLDecoder.decode(transport.getLowLevelHttpRequest().getUrl(), StandardCharsets.UTF_8);
        assertTrue(url.contains("'Employee''s orders'!A:A"), url);
    }

    @Test
    void emptyColumnReadHandlesAnOmittedValuesArray() {
        var response = new MockLowLevelHttpResponse().setContentType("application/json").setContent("{}");
        var transport = new MockHttpTransport.Builder().setLowLevelHttpResponse(response).build();
        var sheets = new Sheets.Builder(transport, GsonFactory.getDefaultInstance(), null)
                .setApplicationName("test").build();
        var api = new SheetsAPI("test", "id", "employee", sheets, _ -> {});

        assertEquals(List.of(), api.getColumn("Orders", "G"));
    }

    @Test
    void batchReadKeepsOrderRowsWhenTheProductKeyColumnIsEmpty() {
        var response = new MockLowLevelHttpResponse().setContentType("application/json").setContent("""
                {"valueRanges":[{"values":[["Order ID",123]]},{},{"values":[["Product","Legacy name"]]}]}
                """);
        var transport = new MockHttpTransport.Builder().setLowLevelHttpResponse(response).build();
        var sheets = new Sheets.Builder(transport, GsonFactory.getDefaultInstance(), null)
                .setApplicationName("test").build();
        var api = new SheetsAPI("test", "id", "orders", sheets, _ -> {});

        assertEquals(List.of(List.of("Order ID", 0, "Product"), List.of(new BigDecimal("123"), 0, "Legacy name")),
                api.getMultipleColumns("Orders", "B", "E", "F"));
    }

    @Test
    void replacementRequestsKeepProtectedEdgesAndWriteLiteralValues() {
        var clear = SheetsAPI.clearValues(42, 2, null, 1, null).getRepeatCell();
        assertEquals("userEnteredValue", clear.getFields());
        assertEquals(2, clear.getRange().getStartRowIndex());
        assertEquals(1, clear.getRange().getStartColumnIndex());
        assertNull(clear.getRange().getEndRowIndex());
        assertNull(clear.getRange().getEndColumnIndex());
        assertNull(clear.getCell().getUserEnteredFormat());

        var rows = List.of(
                List.of(SheetsAPI.toCellData("=1+1"), SheetsAPI.toCellData(45292)),
                List.of(SheetsAPI.toCellData("second"))
        );
        var write = SheetsAPI.writeValues(42, 2, 1, rows, 0, 2, 2).getUpdateCells();
        assertEquals("userEnteredValue", write.getFields());
        assertEquals(2, write.getStart().getRowIndex());
        assertEquals(1, write.getStart().getColumnIndex());
        assertEquals("=1+1", write.getRows().getFirst().getValues().getFirst().getUserEnteredValue().getStringValue());
        assertNull(write.getRows().get(1).getValues().get(1).getUserEnteredValue());

        var date = SheetsAPI.dateFormats(42, 2, 2, Map.of(3, "dd/MM/yyyy")).getFirst().getRepeatCell();
        assertEquals("userEnteredFormat.numberFormat", date.getFields());
        assertEquals(2, date.getRange().getStartRowIndex());
        assertEquals(4, date.getRange().getEndRowIndex());
        assertEquals(2, date.getRange().getStartColumnIndex());
        assertEquals(3, date.getRange().getEndColumnIndex());
        assertEquals("DATE", date.getCell().getUserEnteredFormat().getNumberFormat().getType());
        assertEquals("dd/MM/yyyy", date.getCell().getUserEnteredFormat().getNumberFormat().getPattern());
        assertNull(date.getCell().getUserEnteredValue());
    }

    @Test
    void formatsReviewTimestampsAndExtractionDateInTheirNewColumns() {
        var formats = SheetsAPI.dateFormats(42, 2, 2, Map.of(
                7, "dd/MM/yyyy hh:mm:ss", 13, "dd/MM/yyyy hh:mm:ss", 14, "dd/MM/yyyy"
        ));

        assertEquals(3, formats.size());
        var columns = List.of(7, 13, 14);
        for (int index = 0; index < formats.size(); index++) {
            var format = formats.get(index).getRepeatCell();
            assertEquals(columns.get(index) - 1, format.getRange().getStartColumnIndex());
            assertEquals(columns.get(index), format.getRange().getEndColumnIndex());
            assertEquals("userEnteredFormat.numberFormat", format.getFields());
            var numberFormat = format.getCell().getUserEnteredFormat().getNumberFormat();
            assertEquals(index < 2 ? "DATE_TIME" : "DATE", numberFormat.getType());
            assertEquals(index < 2 ? "dd/MM/yyyy hh:mm:ss" : "dd/MM/yyyy", numberFormat.getPattern());
            assertNull(format.getCell().getUserEnteredValue());
        }
    }

    @Test
    void emptyCellsClearOldValuesWithoutChangingFormatting() {
        List<List<CellData>> rows = List.of(List.of(new CellData()));

        var write = SheetsAPI.writeValues(42, 2, 1, rows, 0, 1, 1).getUpdateCells();

        assertEquals("userEnteredValue", write.getFields());
        assertNull(write.getRows().getFirst().getValues().getFirst().getUserEnteredValue());
        assertNull(write.getRows().getFirst().getValues().getFirst().getUserEnteredFormat());
    }
}
