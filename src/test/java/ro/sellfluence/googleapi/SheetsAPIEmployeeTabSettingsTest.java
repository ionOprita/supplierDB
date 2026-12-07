package ro.sellfluence.googleapi;

import com.google.api.client.http.LowLevelHttpRequest;
import com.google.api.client.http.LowLevelHttpResponse;
import com.google.api.client.json.gson.GsonFactory;
import com.google.api.client.testing.http.MockHttpTransport;
import com.google.api.client.testing.http.MockLowLevelHttpRequest;
import com.google.api.client.testing.http.MockLowLevelHttpResponse;
import com.google.api.services.sheets.v4.Sheets;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class SheetsAPIEmployeeTabSettingsTest {
    private static final String SETTINGS = """
            {"valueRanges":[
              {"range":"Setari!C1:C1000","majorDimension":"COLUMNS","values":[["PNK", "", "P2"]]},
              {"range":"Setari!E1:E1000","majorDimension":"COLUMNS","values":[["Tab", "", "Second"]]}
            ]}
            """;
    private static final String CATALOG = """
            {"valueRanges":[
              {"range":"'Products'' list'!C4:C400","majorDimension":"COLUMNS","values":[["First", "", "Third"]]},
              {"range":"'Products'' list'!BH4:BH400","majorDimension":"COLUMNS","values":[["P1"]]}
            ]}
            """;

    @Test
    void enteredValuesKeepFormulaLiteralTypesOffsetsAndTrailingBlanks() {
        var fixture = new Fixture("""
                {"sheets":[{"data":[{"startRow":3,"startColumn":2,"rowData":[
                  {"values":[{"userEnteredValue":{"formulaValue":"=F5"}},{},{"userEnteredValue":{"stringValue":"=F5"}}]},
                  {},
                  {"values":[{"userEnteredValue":{"numberValue":0}},{"userEnteredValue":{"boolValue":false}}]}
                ]}]}]}
                """);
        var rows = fixture.api.getUserEnteredCells("Seller's data", 3, 7, 2, 5);
        assertEquals(5, rows.size());
        assertTrue(rows.stream().allMatch(row -> row.size() == 4));
        assertNull(rows.get(0).get(0));
        assertEquals("=F5", rows.get(1).get(1).getFormulaValue());
        assertNull(rows.get(1).get(2));
        assertEquals("=F5", rows.get(1).get(3).getStringValue());
        assertEquals(0.0, rows.get(3).get(1).getNumberValue());
        assertEquals(false, rows.get(3).get(2).getBoolValue());
        assertNull(rows.getLast().getLast());
        assertEquals(1, fixture.urls.size());
        var url = fixture.urls.getFirst();
        assertTrue(url.contains("ranges='Seller''s data'!B3:E7"), url);
        assertTrue(url.contains("fields=sheets(data(startRow,startColumn,rowData(values(userEnteredValue))))"), url);
        assertFalse(url.contains("effectiveValue"), url);
        assertThrows(IllegalArgumentException.class, () -> fixture.api.getUserEnteredCells("x", 1, 50_001, 1, 1));
    }

    @Test
    void gridReadFailsOnMissingOrMisalignedData() {
        var fixture = new Fixture("{}", "{\"sheets\":[{\"data\":[{\"startRow\":5}]}]}");
        assertThrows(IllegalStateException.class, () -> fixture.api.getUserEnteredCells("x", 4, 4, 1, 1));
        assertThrows(IllegalStateException.class, () -> fixture.api.getUserEnteredCells("x", 4, 4, 1, 1));
    }

    @Test
    void evaluatedSettingsSurfaceFirstTimeoutAndRetryOtherIoFailures() throws Exception {
        var timeout = new SocketTimeoutException("timed out");
        var failed = new Fixture(timeout);
        assertSame(timeout, assertThrows(SocketTimeoutException.class, failed.api::getEmployeeTabSettings));
        assertEquals(1, failed.urls.size());
        assertTrue(failed.sleeps.isEmpty());
        var wrapped = new Fixture(new IOException("response read failed", timeout));
        assertSame(timeout, assertThrows(SocketTimeoutException.class, wrapped.api::getEmployeeTabSettings));
        assertTrue(wrapped.sleeps.isEmpty());

        var retried = new Fixture(new IOException("transient"), SETTINGS);
        var rows = retried.api.getEmployeeTabSettings();
        assertEquals(List.of("P2", "Second"), rows.get(2));
        assertEquals(List.of(5000L), retried.sleeps);
        assertEquals(2, retried.urls.size());

        var normal = new Fixture(timeout, SETTINGS);
        assertEquals(List.of("P2", "Second"), normal.api.getMultipleColumns("Setari", "C", "E").get(2));
        assertEquals(List.of(5000L), normal.sleeps);
    }

    @Test
    void catalogReadsBothFieldsInOneSnapshotAndPadsThroughRow400() {
        var fixture = new Fixture(CATALOG, CATALOG.replace(",\"values\":[[\"P1\"]]", ""));
        for (int attempt = 0; attempt < 2; attempt++) {
            var rows = fixture.api.getEmployeeTabCatalog("Products' list");
            assertEquals(397, rows.size());
            assertEquals(Arrays.asList("First", attempt == 0 ? "P1" : null), rows.get(0));
            assertEquals(Arrays.asList("", null), rows.get(1));
            assertEquals(Arrays.asList("Third", null), rows.get(2));
            assertEquals(Arrays.asList(null, null), rows.getLast());
            String url = fixture.urls.get(attempt);
            assertTrue(url.contains("values:batchGet"), url);
            assertTrue(url.contains("ranges='Products'' list'!C4:C400"), url);
            assertTrue(url.contains("ranges='Products'' list'!BH4:BH400"), url);
            assertTrue(url.contains("valueRenderOption=UNFORMATTED_VALUE"), url);
        }
        assertEquals(2, fixture.urls.size());
    }

    @Test
    void catalogRejectsMissingWrongOrMisalignedColumnResults() {
        for (String invalid : List.of("{\"valueRanges\":[]}", CATALOG.replace("BH4:BH400", "BH5:BH400"),
                CATALOG.replace("BH4:BH400", "C4:C400"), CATALOG.replace("COLUMNS", "ROWS"),
                CATALOG.replace("[[\"P1\"]]", "[[\"P1\"],[\"P2\"]]"))) {
            var fixture = new Fixture(invalid);
            assertThrows(IllegalStateException.class, () -> fixture.api.getEmployeeTabCatalog("Products' list"));
        }
    }

    private static class Fixture extends MockHttpTransport {
        final List<String> urls = new ArrayList<>();
        final List<Long> sleeps = new ArrayList<>();
        final SheetsAPI api;
        private final List<Object> responses;

        Fixture(Object... responses) {
            this.responses = List.of(responses);
            var service = new Sheets.Builder(this, GsonFactory.getDefaultInstance(), null).setApplicationName("test").build();
            this.api = new SheetsAPI("test", "id", "workbook", service, sleeps::add);
        }

        @Override public LowLevelHttpRequest buildRequest(String method, String url) {
            assertEquals("GET", method);
            return new MockLowLevelHttpRequest(url) {
                @Override public LowLevelHttpResponse execute() throws IOException {
                    int index = urls.size();
                    urls.add(URLDecoder.decode(url, StandardCharsets.UTF_8));
                    var response = responses.get(index);
                    if (response instanceof IOException error) throw error;
                    return new MockLowLevelHttpResponse().setContentType("application/json").setContent((String) response);
                }
            };
        }
    }
}
