package ro.sellfluence.googleapi;

import com.google.api.client.http.LowLevelHttpResponse;
import com.google.api.client.json.gson.GsonFactory;
import com.google.api.client.testing.http.MockHttpTransport;
import com.google.api.client.testing.http.MockLowLevelHttpRequest;
import com.google.api.services.sheets.v4.Sheets;
import com.google.api.services.sheets.v4.model.UpdateValuesResponse;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/** Offline employee workbook that commits each successful range update independently. */
public class EmployeeTransferWorkbook extends SheetsAPI {
    private static final Pattern WRITE_RANGE = Pattern.compile("'((?:[^']|'')+)'!A(\\d+):N(\\d+)");
    private final Map<String, Tab> tabs = new HashMap<>();
    public final List<List<Object>> statistics = new ArrayList<>(Collections.nCopies(7, List.of()));
    public int statisticsReads;
    public boolean failStatistics;

    public EmployeeTransferWorkbook(String name) {
        super("test", name, name, timeoutService(), _ -> {});
    }

    private static Sheets timeoutService() {
        var request = new MockLowLevelHttpRequest() {
            @Override
            public LowLevelHttpResponse execute() throws IOException {
                throw new SocketTimeoutException("Read timed out");
            }
        };
        var transport = new MockHttpTransport.Builder().setLowLevelHttpRequest(request).build();
        return new Sheets.Builder(transport, GsonFactory.getDefaultInstance(), null).setApplicationName("test").build();
    }

    public static class Tab {
        public final List<Object> orderIds = new ArrayList<>(List.of("", "", "", "Order ID"));
        public final List<String> productKeys = new ArrayList<>(List.of("", "", "PNK", ""));
        public final List<List<Object>> appended = new ArrayList<>();
        public int orderIdReads;
        public int writeAttempts;
        public int failWriteAttempt;
        public boolean storeNumericOrderIds;
        public String failedColumn;
    }

    public Tab addTab(String title) {
        var tab = new Tab();
        tabs.put(title, tab);
        return tab;
    }

    @Override
    public List<List<Object>> getMultipleColumns(String tabName, String... columns) {
        assertEquals("Statistici/luna", tabName);
        assertArrayEquals(new String[]{"C", "E"}, columns);
        statisticsReads++;
        if (failStatistics) throw new IllegalStateException("Injected statistics failure");
        return statistics;
    }

    @Override
    public List<String> getColumn(String tabName, String columnName) {
        Tab tab = tabs.get(tabName);
        assertNotNull(tab, tabName);
        assertEquals("G", columnName);
        if (columnName.equals(tab.failedColumn)) return super.getColumn(tabName, columnName);
        return List.copyOf(tab.productKeys);
    }

    @Override
    public List<Object> getUnformattedColumn(String tabName, String columnName) {
        Tab tab = tabs.get(tabName);
        assertNotNull(tab, tabName);
        assertEquals("A", columnName);
        tab.orderIdReads++;
        if (columnName.equals(tab.failedColumn)) return super.getUnformattedColumn(tabName, columnName);
        return List.copyOf(tab.orderIds);
    }

    @Override
    public UpdateValuesResponse updateRange(String range, List<List<Object>> values) {
        GoogleApiCancellation.check();
        var match = WRITE_RANGE.matcher(range);
        assertTrue(match.matches(), range);
        var tab = tabs.get(match.group(1).replace("''", "'"));
        assertNotNull(tab, range);
        int firstRow = Math.max(5, tab.orderIds.size() + 1);
        assertEquals(firstRow, Integer.parseInt(match.group(2)), range);
        assertEquals(firstRow + values.size() - 1, Integer.parseInt(match.group(3)), range);
        if (++tab.writeAttempts == tab.failWriteAttempt) throw new IllegalStateException("Injected write failure");
        while (tab.orderIds.size() < firstRow - 1) tab.orderIds.add("");
        for (var row : values) {
            assertEquals(14, row.size());
            var id = (String) row.getFirst();
            tab.orderIds.add(tab.storeNumericOrderIds ? new BigDecimal(id).setScale(2) : id);
            tab.productKeys.add((String) row.get(6));
            tab.appended.add(row);
        }
        return new UpdateValuesResponse().setUpdatedRows(values.size()).setUpdatedRange(range);
    }
}
