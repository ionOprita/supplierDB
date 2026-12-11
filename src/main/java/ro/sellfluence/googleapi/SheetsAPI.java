package ro.sellfluence.googleapi;

import com.google.api.client.googleapis.javanet.GoogleNetHttpTransport;
import com.google.api.client.googleapis.json.GoogleJsonResponseException;
import com.google.api.client.http.HttpRequestInitializer;
import com.google.api.client.http.HttpTransport;
import com.google.api.client.http.javanet.NetHttpTransport;
import com.google.api.client.json.JsonFactory;
import com.google.api.client.json.gson.GsonFactory;
import com.google.api.client.util.Sleeper;
import com.google.api.services.drive.DriveScopes;
import com.google.api.services.sheets.v4.Sheets;
import com.google.api.services.sheets.v4.SheetsScopes;
import com.google.api.services.sheets.v4.model.AddSheetRequest;
import com.google.api.services.sheets.v4.model.BatchGetValuesResponse;
import com.google.api.services.sheets.v4.model.BatchUpdateSpreadsheetRequest;
import com.google.api.services.sheets.v4.model.BatchUpdateSpreadsheetResponse;
import com.google.api.services.sheets.v4.model.BatchUpdateValuesRequest;
import com.google.api.services.sheets.v4.model.BatchUpdateValuesResponse;
import com.google.api.services.sheets.v4.model.BooleanCondition;
import com.google.api.services.sheets.v4.model.CellData;
import com.google.api.services.sheets.v4.model.CellFormat;
import com.google.api.services.sheets.v4.model.CopyPasteRequest;
import com.google.api.services.sheets.v4.model.DataFilter;
import com.google.api.services.sheets.v4.model.DataValidationRule;
import com.google.api.services.sheets.v4.model.DeleteSheetRequest;
import com.google.api.services.sheets.v4.model.ExtendedValue;
import com.google.api.services.sheets.v4.model.GetSpreadsheetByDataFilterRequest;
import com.google.api.services.sheets.v4.model.GridCoordinate;
import com.google.api.services.sheets.v4.model.GridProperties;
import com.google.api.services.sheets.v4.model.GridRange;
import com.google.api.services.sheets.v4.model.NumberFormat;
import com.google.api.services.sheets.v4.model.ProtectedRange;
import com.google.api.services.sheets.v4.model.RepeatCellRequest;
import com.google.api.services.sheets.v4.model.Request;
import com.google.api.services.sheets.v4.model.RowData;
import com.google.api.services.sheets.v4.model.Sheet;
import com.google.api.services.sheets.v4.model.SheetProperties;
import com.google.api.services.sheets.v4.model.Spreadsheet;
import com.google.api.services.sheets.v4.model.UpdateCellsRequest;
import com.google.api.services.sheets.v4.model.UpdateSheetPropertiesRequest;
import com.google.api.services.sheets.v4.model.UpdateValuesResponse;
import com.google.api.services.sheets.v4.model.ValueRange;
import com.google.auth.http.HttpCredentialsAdapter;
import org.jspecify.annotations.Nullable;
import ro.sellfluence.googleapi.DriveAPI.FileResult;
import ro.sellfluence.support.Logs;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.SocketTimeoutException;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.logging.Logger;
import java.util.stream.Collectors;

import static java.util.Objects.requireNonNull;
import static java.util.logging.Level.INFO;
import static java.util.logging.Level.WARNING;
import static ro.sellfluence.googleapi.Credentials.getCredentials;
import static ro.sellfluence.support.UsefulMethods.toColumnName;

/**
 * This class represents a spreadsheet in Google-Drive.
 */
public class SheetsAPI {

    private static final Logger logger = Logs.getConsoleAndFileLogger("SheetsAPI", INFO, 10, 10_000_000);

    public static final String COLUMNS = "COLUMNS";
    public static final String ROWS = "ROWS";
    public static final String UNFORMATTED_VALUE = "UNFORMATTED_VALUE";

    private static final JsonFactory jsonFactory = GsonFactory.getDefaultInstance();
    public static final String USER_ENTERED = "USER_ENTERED";
    private final String appName;
    private final String spreadSheetId;
    private final String spreadSheetName;
    private final Sheets service;
    private final Sleeper sleeper;

    private List<SheetMetaData> sheetMetaData = null;

    /**
     * Initialise the sheets API.
     *
     * @param appName name of the application
     *                as registered in the <a href="https://console.cloud.google.com/apis/credentials/consent">console</a>
     */
    private SheetsAPI(String appName, String spreadSheetId, String spreadSheetName) {
        this(appName, spreadSheetId, spreadSheetName, null, Sleeper.DEFAULT);
    }

    /** A supplied client retains its own credential scopes and request configuration. */
    SheetsAPI(String appName, String spreadSheetId, String spreadSheetName, Sheets service, Sleeper sleeper) {
        this.appName = appName;
        this.spreadSheetId = spreadSheetId;
        this.spreadSheetName = spreadSheetName;
        this.service = service;
        this.sleeper = requireNonNull(sleeper);
    }

    /**
     * Cache spreadsheets by app name and ID.
     */
    private static final Map<String, SheetsAPI> spreadSheets = new HashMap<>();

    /**
     * Get a spreadsheet by its ID.
     *
     * @param appName       name of the application
     *                      as registered in the <a href="https://console.cloud.google.com/apis/credentials/consent">console</a>
     * @param spreadSheetId ID of the spreadsheet.
     * @return instance of this class representing the spreadsheet, or null if not found.
     */
    public static SheetsAPI getSpreadSheetById(String appName, String spreadSheetId) {
        requireNonNull(appName);
        if (spreadSheetId == null) {
            return null;
        }
        var name = DriveAPI.getDriveAPI(appName).getNameForId(spreadSheetId);
        if (name == null) {
            return null;
        }
        var key = "%s\t%s".formatted(appName, spreadSheetId);
        return spreadSheets.computeIfAbsent(key, _ -> new SheetsAPI(appName, spreadSheetId, name));
    }

    /**
     * Get a spreadsheet by File information gathered from DriveAPI.
     *
     * @param appName       name of the application
     *                      as registered in the <a href="https://console.cloud.google.com/apis/credentials/consent">console</a>
     * @param file DriveAPI.FileResult.
     * @return instance of this class representing the spreadsheet, or null if not found.
     */
    public static SheetsAPI getSpreadSheetByFileResult(String appName, FileResult file) {
        requireNonNull(appName);
        requireNonNull(file);
        var key = "%s\t%s".formatted(appName, file.fileId());
        return spreadSheets.computeIfAbsent(key, _ -> new SheetsAPI(appName, file.fileId(), file.name()));
    }

    /**
     * Get a spreadsheet by its name.
     *
     * @param appName         name of the application
     *                        as registered in the <a href="https://console.cloud.google.com/apis/credentials/consent">console</a>
     * @param spreadSheetName name of the spreadsheet.
     * @return instance of this class representing the spreadsheet, or null if not found.
     */
    public static @Nullable SheetsAPI getSpreadSheetByName(String appName, String spreadSheetName) {
        requireNonNull(appName);
        if (spreadSheetName == null) {
            return null;
        }
        var id = DriveAPI.getDriveAPI(appName).getFileId(spreadSheetName);
        if (id == null) {
            return null;
        }
        var key = "%s\t%s".formatted(appName, id);
        return spreadSheets.computeIfAbsent(key, _ -> new SheetsAPI(appName, id, spreadSheetName));
    }

    /** Opens a workbook with read-only service-account credentials and resolves its current Drive ID. */
    public static @Nullable SheetsAPI getReadOnlySpreadSheetByName(String appName, String name) throws IOException {
        var transport = trustedTransport();
        var credentials = Credentials.scopedCredentials(List.of(DriveScopes.DRIVE_METADATA_READONLY,
                SheetsScopes.SPREADSHEETS_READONLY));
        var initializer = setHttpTimeout(new HttpCredentialsAdapter(credentials));
        return getReadOnlySpreadSheetByName(appName, name, transport, initializer);
    }

    static SheetsAPI getReadOnlySpreadSheetById(String appName, String id) throws IOException {
        var auth = new HttpCredentialsAdapter(Credentials.scopedCredentials(List.of(SheetsScopes.SPREADSHEETS_READONLY)));
        var service = sheetsService(appName, trustedTransport(), request -> {
            auth.initialize(request);
            request.setConnectTimeout(3_000);
            request.setReadTimeout(6_000);
        });
        return new SheetsAPI(appName, id, id, service, Sleeper.DEFAULT);
    }

    private static NetHttpTransport trustedTransport() throws IOException {
        try {
            return GoogleNetHttpTransport.newTrustedTransport();
        } catch (GeneralSecurityException e) {
            throw new IOException("Could not initialize the Google API transport.", e);
        }
    }

    static @Nullable SheetsAPI getReadOnlySpreadSheetByName(String appName, String name, HttpTransport transport,
                                                           HttpRequestInitializer initializer) throws IOException {
        var id = new DriveAPI(appName, transport, initializer).lookupFileId(name);
        if (id == null) return null;
        // Bind reads to these credentials for the lifetime of the workbook.
        return new SheetsAPI(appName, id, name, sheetsService(appName, transport, initializer), Sleeper.DEFAULT);
    }

    public String getSpreadSheetName() {
        return spreadSheetName;
    }

    public String getSpreadSheetId() {
        return spreadSheetId;
    }

    public List<ProtectedRange> getProtectedRanges(String name) {
        requireNonNull(name);
        var spreadsheets = getSheetsService().spreadsheets();
        var get = repeatCellRequest(4, "get(%s)".formatted(spreadSheetId), () -> spreadsheets.get(spreadSheetId));
        var response = repeatCellRequest(4, "", get::execute);
        var matchingSheets = response.getSheets().stream()
                .filter(sheet -> name.equals(sheet.getProperties().getTitle())).toList();
        if (matchingSheets.isEmpty()) {
            return null;
        } else if (matchingSheets.size() == 1) {
            return matchingSheets.getFirst().getProtectedRanges();
        } else {
            throw new RuntimeException("More than one sheet matches %s.".formatted(name));
        }
    }

    public String getTitle() {
        return spreadSheetId;
    }

    public record SheetMetaData(int index, int sheetId, String title) {
    }

    /** Grid bounds for read-only importers; retrieving metadata never changes the spreadsheet. */
    public record SheetGrid(int sheetId, String title, int rows, int columns, boolean hidden) {
        public SheetGrid(int sheetId, String title, int rows, int columns) {
            this(sheetId, title, rows, columns, false);
        }
    }

    public List<SheetGrid> getSheetGrids() {
        var request = repeatCellRequest(4, "history grid metadata", this::gridMetadataRequest);
        var response = repeatCellRequest(5, "history grid metadata", request::execute);
        return sheetGrids(response);
    }

    /** A fresh metadata read that preserves Google's HTTP status and checked I/O errors. */
    public List<SheetGrid> readSheetGrids() throws IOException {
        return sheetGrids(gridMetadataRequest().execute());
    }

    private Sheets.Spreadsheets.Get gridMetadataRequest() throws IOException {
        return getSheetsService().spreadsheets().get(spreadSheetId)
                .setFields("sheets(properties(sheetId,title,hidden,gridProperties(rowCount,columnCount)))");
    }

    private static List<SheetGrid> sheetGrids(Spreadsheet response) {
        var result = new ArrayList<SheetGrid>();
        if (response.getSheets() == null) return List.of();
        for (var sheet : response.getSheets()) {
            if (sheet == null) continue;
            var p = sheet.getProperties();
            if (p == null || p.getSheetId() == null || p.getTitle() == null) continue;
            var grid = p.getGridProperties();
            if (grid != null && grid.getRowCount() != null && grid.getColumnCount() != null) {
                result.add(new SheetGrid(p.getSheetId(), p.getTitle(), grid.getRowCount(), grid.getColumnCount(),
                        Boolean.TRUE.equals(p.getHidden())));
            }
        }
        return List.copyOf(result);
    }

    /** Reads ordered A1 ranges in one batch, retaining typed cell values and serial-number dates. */
    public List<List<List<Object>>> getRawValueRanges(List<String> ranges) throws IOException {
        if (ranges.isEmpty()) return List.of();
        var response = getSheetsService().spreadsheets().values().batchGet(spreadSheetId)
                .setRanges(ranges).setMajorDimension(ROWS).setValueRenderOption(UNFORMATTED_VALUE)
                .setDateTimeRenderOption("SERIAL_NUMBER").execute();
        var values = response.getValueRanges();
        if (values == null || values.size() != ranges.size() || values.stream().anyMatch(Objects::isNull)) {
            throw new IOException("Incomplete sheet response.");
        }
        return values.stream().map(SheetsAPI::rawRows).toList();
    }

    record CategoryGrid(int position, List<RowData> rows) {}

    /** Read literal numbers and effective values together, including formula results and array spills. */
    CategoryGrid readCategoryCells(SheetGrid tab, int lastProductRow) throws IOException {
        String range = "'" + tab.title().replace("'", "''") + "'!B2:" + toColumnName(tab.columns()) + lastProductRow;
        var result = getSheetsService().spreadsheets().get(spreadSheetId).setRanges(List.of(range))
                .setFields("sheets(properties(sheetId,index),data(startRow,startColumn,rowData(values(effectiveValue,userEnteredValue(numberValue)))))")
                .execute().getSheets();
        var sheet = categoryGridSheet(result, tab.sheetId());
        if (sheet.getProperties().getIndex() == null) throw new IOException("Missing tab position for " + tab.title());
        return new CategoryGrid(sheet.getProperties().getIndex(), sheet.getData().getFirst().getRowData());
    }

    /** Reads B2 through row 6 by stable sheet ID, including month headers and evaluated ratios. */
    List<RowData> readCategoryHeaders(int sheetId) throws IOException {
        var range = new GridRange().setSheetId(sheetId).setStartRowIndex(1).setEndRowIndex(6).setStartColumnIndex(1);
        var filter = new GetSpreadsheetByDataFilterRequest().setDataFilters(List.of(new DataFilter().setGridRange(range)));
        var sheets = getSheetsService().spreadsheets().getByDataFilter(spreadSheetId, filter)
                .setFields("sheets(properties(sheetId),data(startRow,startColumn,rowData(values(effectiveValue))))")
                .execute().getSheets();
        return categoryGridSheet(sheets, sheetId).getData().getFirst().getRowData();
    }

    private static Sheet categoryGridSheet(List<Sheet> result, int sheetId) throws IOException {
        if (result == null || result.size() != 1 || result.getFirst().getProperties() == null
                || !Objects.equals(result.getFirst().getProperties().getSheetId(), sheetId)
                || result.getFirst().getData() == null || result.getFirst().getData().size() != 1)
            throw new IOException("Incomplete category grid for tab " + sheetId);
        var grid = result.getFirst().getData().getFirst();
        if (!Objects.equals(grid.getStartRow(), 1) || !Objects.equals(grid.getStartColumn(), 1) || grid.getRowData() == null)
            throw new IOException("Unexpected category range for tab " + sheetId);
        return result.getFirst();
    }

    /**
     * Reads a bounded rectangle without converting numeric cells to strings or filling blanks
     * with zero. Dates remain Sheets serial numbers. A separate FORMULA read can capture source
     * formulas. No existing convenience reader is changed by this typed import path.
     */
    public List<List<Object>> getBoundedValues(String sheetName, int firstRow, int lastRow,
                                              int firstColumn, int lastColumn, boolean formulas) {
        checkRectangle(firstRow, lastRow, firstColumn, lastColumn);
        String range = "'" + sheetName.replace("'", "''") + "'!"
                + toColumnName(firstColumn) + firstRow + ":" + toColumnName(lastColumn) + lastRow;
        var request = repeatCellRequest(4, "bounded history read " + range,
                () -> getSheetsService().spreadsheets().values().get(spreadSheetId, range)
                        .setMajorDimension(ROWS).setValueRenderOption(formulas ? "FORMULA" : UNFORMATTED_VALUE)
                        .setDateTimeRenderOption("SERIAL_NUMBER"));
        var response = repeatCellRequest(5, "bounded history read " + range, request::execute);
        return rawRows(response);
    }

    private static List<List<Object>> rawRows(ValueRange range) {
        if (range.getValues() == null) return List.of();
        return range.getValues().stream()
                .map(row -> Collections.unmodifiableList(new ArrayList<>(row))).toList();
    }

    public List<SheetMetaData> getSheetProperties() {
        if (sheetMetaData == null) {
            var spreadsheets = getSheetsService().spreadsheets();
            var get = repeatCellRequest(
                    4,
                    "get(%s)".formatted(spreadSheetId),
                    () -> spreadsheets.get(spreadSheetId)
            );
            var response = repeatCellRequest(
                    5,
                    "getSheetProperties()",
                    get::execute
            );
            sheetMetaData = response.getSheets().stream()
                    .map(sheet -> {
                        var properties = sheet.getProperties();
                        return new SheetMetaData(properties.getIndex(), properties.getSheetId(), properties.getTitle());
                    }).toList();
        }
        return sheetMetaData;
    }

    /**
     * Convert from the name of a single tab to its id.
     *
     * @param name name of the tab.
     * @return id of the tab.
     */
    public Integer getSheetId(String name) {
        requireNonNull(name);
        var matchingIds = getSheetProperties().stream().filter(metaData -> name.equals(metaData.title)).toList();
        if (matchingIds.isEmpty()) {
            return null;
        } else if (matchingIds.size() == 1) {
            return matchingIds.getFirst().sheetId;
        } else {
            throw new RuntimeException("More than one file with matches %s.".formatted(name));
        }
    }

    /**
     * Given an index returns the name of the sheet.
     *
     * @param index starting with 1.
     * @return name of the n-th sheet.
     */
    public String getNameFromIndex(int index) {
        return getSheetProperties().stream().filter(m -> m.index() == index - 1).toList().getFirst().title();
    }

    public int getLastRow(String sheetName, String columnName) {
        return getColumn(sheetName, columnName).size();
    }

    public List<String> getColumn(String sheetName, String columnName) {
        return getColumnValues(sheetName, columnName, "FORMATTED_VALUE").stream().map(o -> (String) o).toList();
    }

    /** Reads column values without applying spreadsheet display formatting to numbers. */
    public List<Object> getUnformattedColumn(String sheetName, String columnName) {
        return getColumnValues(sheetName, columnName, UNFORMATTED_VALUE);
    }

    private List<Object> getColumnValues(String sheetName, String columnName, String valueRenderOption) {
        try {
            var range = "'%1$s'!%2$s:%2$s".formatted(sheetName.replace("'", "''"), columnName);
            var command = getSheetsService().spreadsheets().values().get(spreadSheetId, range)
                    .setMajorDimension(COLUMNS).setValueRenderOption(valueRenderOption);
            var response = repeatCellRequest(
                    5,
                    "getColumn(%s,%s)".formatted(sheetName, columnName),
                    command::execute
            );
            return columnValues(response);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    private static List<Object> columnValues(ValueRange range) {
        var values = range.getValues();
        return values == null || values.isEmpty() ? List.of() : values.getFirst();
    }

    public List<String> getColumnInChunks(String sheetName, String columnName, int chunkSize) {
        List<String> allValues = new ArrayList<>();
        int startRow = 1;
        while (true) {
            int endRow = startRow + chunkSize - 1;
            String range = "%1$s!%2$s%3$d:%2$s%4$d".formatted(sheetName, columnName, startRow, endRow);
            var valuesCommand = getSheetsService().spreadsheets().values();
            var get = repeatCellRequest(
                    4,
                    "get(%s,%s)".formatted(spreadSheetName, range),
                    () -> valuesCommand.get(spreadSheetId, range)
            );
            var command = get.setMajorDimension("COLUMNS");
            var response = repeatCellRequest(
                    5,
                    "getColumnInChunks(%s,%s, %d)".formatted(sheetName, columnName, chunkSize),
                    command::execute
            );
            var values = response.getValues();

            // If no data is returned, break
            if (values == null || values.isEmpty() || values.getFirst().isEmpty()) {
                break;
            }

            List<String> chunk = values.getFirst().stream()
                    .map(o -> (String) o)
                    .toList();

            allValues.addAll(chunk);

            // If we got fewer than chunkSize rows, we're done
            if (chunk.size() < chunkSize) {
                break;
            }

            startRow += chunkSize;
            try {
                Thread.sleep(2_000);
            } catch (InterruptedException e) {
                throw new RuntimeException(e);
            }
        }
        return allValues;
    }

    public List<String> getRow(String sheetName, int rowNumber) {
        var range = "%1$s!%2$s:%2$s".formatted(sheetName, rowNumber);
        var inputValues = getSheetsService().spreadsheets().values();
        var get = repeatCellRequest(
                4,
                "get(%s,%s)".formatted(spreadSheetId, range),
                () -> inputValues.get(spreadSheetId, range)
        );
        var command = get.setMajorDimension(ROWS);
        var result = repeatCellRequest(
                5,
                "getRow(%s,%d)".formatted(sheetName, rowNumber),
                command::execute
        );
        var values = result.getValues();
        if (values == null || values.isEmpty()) {
            return Collections.emptyList();
        }
        return values.getFirst().stream().map(o -> (String) o).toList();
    }

    public List<Object> getRowAsDates(String sheetName, int rowNumber) {
        var range = "%1$s!A%2$s:AC%2$s".formatted(sheetName, rowNumber);
        var inputValues = getSheetsService().spreadsheets().values();
        var get = repeatCellRequest(
                4,
                "get(%s,%s)".formatted(spreadSheetId, range),
                () -> inputValues.get(spreadSheetId, range)
        );
        var command = get.setMajorDimension("ROWS").setValueRenderOption("UNFORMATTED_VALUE").setFields("values");
        var response = repeatCellRequest(
                5,
                "getRowAsDates(%s,%d)".formatted(sheetName, rowNumber),
                command::execute
        );
        var values = response.getValues();
        if (values == null || values.isEmpty()) {
            return Collections.emptyList();
        }
        return values.getFirst();
    }

    public List<List<String>> getRowsInColumnRange(String sheetName, String firstColumn, String lastColumns) {
        var range = "%1$s!%2$s:%3$s".formatted(sheetName, firstColumn, lastColumns);
        var inputValues = getSheetsService().spreadsheets().values();
        var getCommand = repeatCellRequest(
                4,
                "get(%s,%s)".formatted(spreadSheetId, range),
                () -> inputValues.get(spreadSheetId, range)
        );
        var command = getCommand.setMajorDimension(ROWS);
        var response = repeatCellRequest(
                5,
                "getRowsInColumnRange(%s,%s,%s)".formatted(sheetName, firstColumn, lastColumns),
                command::execute
        );
        var result = response.getValues();
        if (result != null) {
            return result.stream().map(objects -> objects.stream().map(o -> (String) o).toList()).toList();
        } else {
            return List.of(List.of());
        }
    }

    public UpdateValuesResponse updateRange(String range, List<List<Object>> values) {
        ValueRange content = new ValueRange().setValues(values).setMajorDimension(ROWS).setRange(range);
        var inputValues = getSheetsService().spreadsheets().values();
        var update = repeatCellRequest(
                4,
                "update(%s,%s)".formatted(spreadSheetId, range),
                () -> inputValues.update(spreadSheetId, range, content)
        );
        Sheets.Spreadsheets.Values.Update command = update
                .setValueInputOption(USER_ENTERED)
                .setFields("*");
        return repeatCellRequest(
                5,
                "updateRange(%s,%s)".formatted(spreadSheetId, range),
                command::execute
        );
    }

    public BatchUpdateValuesResponse updateRanges(List<List<List<Object>>> rows, String... ranges) {
        var groupOfTables = transformList(rows);
        if (groupOfTables.size() != ranges.length) {
            throw new IllegalArgumentException(
                    "The number of cell groups (%d) must match the number of ranges given (%d)".formatted(
                            groupOfTables.size(), ranges.length
                    )
            );
        }
        var updateList = new ArrayList<ValueRange>();
        for (int i = 0; i < ranges.length; i++) {
            updateList.add(new ValueRange().setRange(ranges[i]).setValues(groupOfTables.get(i)));
        }
        var body = new BatchUpdateValuesRequest().setValueInputOption(USER_ENTERED).setData(updateList);
        var inputValues = getSheetsService().spreadsheets().values();
        var update = repeatCellRequest(
                4,
                "batchUpdate(%s,%s)".formatted(spreadSheetId, body),
                () -> inputValues.batchUpdate(spreadSheetId, body)
        );
        return repeatCellRequest(
                5,
                "updateRanges(%s,%s)".formatted(rows, Arrays.toString(ranges)),
                update::execute
        );
    }

    private static final long MAX_REPLACEMENT_BATCH_BYTES = 2_000_000;
    private static final int REPLACEMENT_READ_TIMEOUT_MILLIS = 240_000;
    private static final long STOP_CHECK_INTERVAL_MILLIS = 250;

    /**
     * Replace all cell values from a starting cell through the end of a tab's grid. Cells above
     * {@code startRow} and to the left of {@code startColumn} are untouched. Only cell values are
     * cleared or written; existing formatting is kept, apart from the requested date columns.
     * Strings supplied in {@link CellData#getUserEnteredValue()} are written literally, including
     * strings beginning with {@code =}. Large value-only uploads are staged in a temporary hidden
     * tab and copied to the destination once, after all upload batches succeed. Actual formula
     * values use direct writes to preserve their formulas. If the final copy cannot be confirmed,
     * the helper is retained and its identity is logged for recovery.
     *
     * @param tabName name of the destination tab
     * @param startRow first row to replace, numbered from 1
     * @param startColumn first column to replace, numbered from 1
     * @param rows replacement data, one list of cells per row
     * @param dateColumnFormats date number formats keyed by absolute, 1-based column number
     */
    public void replaceCellValuesFrom(
            String tabName,
            int startRow,
            int startColumn,
            List<List<CellData>> rows,
            Map<Integer, String> dateColumnFormats
    ) {
        requireNonNull(tabName);
        requireNonNull(rows);
        requireNonNull(dateColumnFormats);
        if (startRow < 1 || startColumn < 1) {
            throw new IllegalArgumentException("Sheet row and column numbers must start at 1");
        }
        if (rows.stream().anyMatch(Objects::isNull)) {
            throw new IllegalArgumentException("Sheet rows must not be null");
        }

        int width = rows.stream().mapToInt(List::size).max().orElse(0);
        for (var entry : dateColumnFormats.entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null || entry.getValue().isBlank()) {
                throw new IllegalArgumentException("Date columns and format patterns must be present");
            }
            if (!rows.isEmpty() && (entry.getKey() < startColumn || entry.getKey() >= (long) startColumn + width)) {
                throw new IllegalArgumentException("Date column is outside the replacement data: " + entry.getKey());
            }
        }

        var sheets = getSheetsService();
        var spreadsheet = repeatCellRequest(
                5,
                "get grid for %s!%s".formatted(spreadSheetName, tabName),
                () -> sheets.spreadsheets().get(spreadSheetId)
                        .setFields("sheets(properties(sheetId,title,gridProperties(rowCount,columnCount)))")
                        .execute()
        );
        var target = spreadsheet.getSheets().stream()
                .filter(sheet -> tabName.equals(sheet.getProperties().getTitle()))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Sheet tab not found: " + tabName));
        var properties = target.getProperties();
        int sheetId = properties.getSheetId();
        int existingRows = requireNonNull(properties.getGridProperties().getRowCount());
        int existingColumns = requireNonNull(properties.getGridProperties().getColumnCount());
        int neededRows = Math.max(startRow, Math.addExact(startRow - 1, rows.size()));
        int neededColumns = Math.max(startColumn, Math.addExact(startColumn - 1, width));
        int gridRows = Math.max(existingRows, neededRows);
        int gridColumns = Math.max(existingColumns, neededColumns);

        var growth = new ArrayList<Request>();
        if (gridRows > existingRows || gridColumns > existingColumns) {
            // Absolute sizes make a retry safe if the first response was lost after Google applied it.
            growth.add(new Request().setUpdateSheetProperties(new UpdateSheetPropertiesRequest()
                    .setProperties(new SheetProperties().setSheetId(sheetId)
                            .setGridProperties(new GridProperties()
                                    .setRowCount(gridRows).setColumnCount(gridColumns)))
                    .setFields("gridProperties.rowCount,gridProperties.columnCount")));
        }

        if (width == 0 || estimatedPayloadBytes(rows) <= MAX_REPLACEMENT_BATCH_BYTES) {
            var requests = new ArrayList<>(growth);
            requests.add(clearValues(sheetId, startRow - 1, null, startColumn - 1, null));
            if (!rows.isEmpty() && width > 0) {
                requests.add(writeValues(sheetId, startRow - 1, startColumn - 1, rows, 0, rows.size(), width));
                requests.addAll(dateFormats(sheetId, startRow - 1, rows.size(), dateColumnFormats));
            }
            updateSpreadsheet(sheets, tabName, requests);
            return;
        }

        boolean containsFormulas = rows.stream().flatMap(List::stream).filter(Objects::nonNull)
                .map(CellData::getUserEnteredValue).filter(Objects::nonNull)
                .anyMatch(value -> value.getFormulaValue() != null);
        if (!containsFormulas) {
            replaceThroughHelper(sheets, spreadsheet, tabName, sheetId, startRow, startColumn,
                    rows, width, dateColumnFormats, growth);
            return;
        }

        // Large exports are written in bounded requests. Clear the old tail and extra columns only
        // after all replacement rows have been accepted. Formula inputs must stay on this direct
        // path: evaluating them in a helper and using PASTE_VALUES would change their meaning.
        GoogleApiCancellation.check();
        GoogleApiCancellation.runWithoutCheckpoint(() -> {
            if (!growth.isEmpty()) {
                updateSpreadsheet(sheets, tabName, growth);
            }
            int from = 0;
            while (from < rows.size()) {
                int to = from;
                long batchSize = 0;
                while (to < rows.size() && (to == from || batchSize + estimatedRowBytes(rows.get(to)) <= MAX_REPLACEMENT_BATCH_BYTES)) {
                    batchSize += estimatedRowBytes(rows.get(to));
                    to++;
                }
                pause(ThreadLocalRandom.current().nextLong(100_000, 150_001));
                logger.log(INFO, "Writing %d rows from %d to %d in sheet %s".formatted(to - from, from, to, sheetId));
                updateSpreadsheet(sheets, tabName, List.of(
                        writeValues(sheetId, startRow - 1 + from, startColumn - 1, rows, from, to, width)
                ));
                from = to;
            }

            var finish = new ArrayList<Request>();
            int firstTailRow = startRow - 1 + rows.size();
            if (firstTailRow < gridRows) {
                finish.add(clearValues(sheetId, firstTailRow, null, startColumn - 1, null));
            }
            int firstExtraColumn = startColumn - 1 + width;
            if (!rows.isEmpty() && firstExtraColumn < gridColumns) {
                finish.add(clearValues(sheetId, startRow - 1, firstTailRow, firstExtraColumn, null));
            }
            finish.addAll(dateFormats(sheetId, startRow - 1, rows.size(), dateColumnFormats));
            if (!finish.isEmpty()) {
                updateSpreadsheet(sheets, tabName, finish);
            }
        });
    }

    private void updateSpreadsheet(Sheets sheets, String tabName, List<Request> requests) {
        repeatCellRequest(
                5,
                "replace cell values in %s!%s".formatted(spreadSheetName, tabName),
                () -> executeReplacement(sheets, requests)
        );
    }

    private BatchUpdateSpreadsheetResponse executeReplacement(Sheets sheets, List<Request> requests) throws IOException {
        var command = sheets.spreadsheets().batchUpdate(spreadSheetId,
                new BatchUpdateSpreadsheetRequest().setRequests(requests));
        // Override only these requests; unrelated Sheets calls retain their existing timeout.
        var httpRequest = command.buildHttpRequest();
        httpRequest.setReadTimeout(REPLACEMENT_READ_TIMEOUT_MILLIS);
        var response = httpRequest.execute();
        try {
            return response.parseAs(BatchUpdateSpreadsheetResponse.class);
        } finally {
            response.disconnect();
        }
    }

    private void replaceThroughHelper(
            Sheets sheets, Spreadsheet spreadsheet, String tabName, int sheetId, int startRow, int startColumn,
            List<List<CellData>> rows, int width, Map<Integer, String> dateColumnFormats, List<Request> growth
    ) {
        var usedIds = spreadsheet.getSheets().stream().map(sheet -> sheet.getProperties().getSheetId())
                .collect(Collectors.toSet());
        int helperId;
        do {
            helperId = ThreadLocalRandom.current().nextInt(1, Integer.MAX_VALUE);
        } while (usedIds.contains(helperId));
        var helper = new SheetProperties().setSheetId(helperId)
                .setTitle("__supplierDB_upload_" + UUID.randomUUID()).setHidden(true)
                .setGridProperties(new GridProperties().setRowCount(rows.size()).setColumnCount(width));

        boolean copyStarted = false;
        boolean copyConfirmed = false;
        try {
            createHelper(sheets, helper);
            int from = 0;
            while (from < rows.size()) {
                int to = from;
                long batchSize = 0;
                while (to < rows.size()
                        && (to == from || batchSize + estimatedRowBytes(rows.get(to)) <= MAX_REPLACEMENT_BATCH_BYTES)) {
                    batchSize += estimatedRowBytes(rows.get(to));
                    to++;
                }
                pause(1_000);
                logger.log(INFO, "Uploading rows %d through %d of %d to helper %s (%d) for %s!%s"
                        .formatted(from + 1, to, rows.size(), helper.getTitle(), helperId, spreadSheetName, tabName));
                updateSpreadsheet(sheets, helper.getTitle(), List.of(
                        writeValues(helperId, from, 0, rows, from, to, width)
                ));
                from = to;
            }

            var requests = new ArrayList<>(growth);
            requests.add(clearValues(sheetId, startRow - 1, null, startColumn - 1, null));
            requests.add(new Request().setCopyPaste(new CopyPasteRequest()
                    .setSource(new GridRange().setSheetId(helperId)
                            .setStartRowIndex(0).setEndRowIndex(rows.size())
                            .setStartColumnIndex(0).setEndColumnIndex(width))
                    .setDestination(new GridRange().setSheetId(sheetId)
                            .setStartRowIndex(startRow - 1).setEndRowIndex(startRow - 1 + rows.size())
                            .setStartColumnIndex(startColumn - 1).setEndColumnIndex(startColumn - 1 + width))
                    .setPasteType("PASTE_VALUES").setPasteOrientation("NORMAL")));
            requests.addAll(dateFormats(sheetId, startRow - 1, rows.size(), dateColumnFormats));
            pause(1_000);
            GoogleApiCancellation.check();
            copyStarted = true;
            long started = System.nanoTime();
            logger.log(INFO, "Copying all %d staged rows to %s!%s in one batch"
                    .formatted(rows.size(), spreadSheetName, tabName));
            GoogleApiCancellation.runWithoutCheckpoint(() -> updateSpreadsheet(sheets, tabName, requests));
            copyConfirmed = true;
            logger.log(INFO, "Copied %d rows to %s!%s in %d ms"
                    .formatted(rows.size(), spreadSheetName, tabName, (System.nanoTime() - started) / 1_000_000));
        } finally {
            if (!copyStarted || copyConfirmed) {
                GoogleApiCancellation.runWithoutCheckpoint(() -> cleanupHelper(sheets, helper));
            } else {
                logger.log(WARNING, "Copy to %s!%s could not be confirmed. Retaining hidden helper %s (%d) in %s"
                        .formatted(spreadSheetName, tabName, helper.getTitle(), helperId, spreadSheetId));
            }
        }
    }

    private void createHelper(Sheets sheets, SheetProperties helper) {
        try {
            repeatCellRequest(5, "create helper " + helper.getTitle(), () -> {
                if (helperExists(sheets, helper)) {
                    return null;
                }
                try {
                    executeReplacement(sheets, List.of(new Request().setAddSheet(new AddSheetRequest()
                            .setProperties(helper))));
                } catch (IOException failure) {
                    // The response can be lost even though creation succeeded. Reuse only this
                    // invocation's exact ID/title, including when a retry gets a duplicate-ID 400.
                    try {
                        if (helperExists(sheets, helper)) {
                            return null;
                        }
                    } catch (IOException reconciliationFailure) {
                        failure.addSuppressed(reconciliationFailure);
                    }
                    throw failure;
                }
                return null;
            });
        } finally {
            sheetMetaData = null;
        }
    }

    private boolean helperExists(Sheets sheets, SheetProperties helper) throws IOException {
        var spreadsheet = sheets.spreadsheets().get(spreadSheetId)
                .setFields("sheets(properties(sheetId,title))").execute();
        for (var sheet : spreadsheet.getSheets()) {
            var properties = sheet.getProperties();
            if (helper.getSheetId().equals(properties.getSheetId())
                    || helper.getTitle().equals(properties.getTitle())) {
                if (!helper.getSheetId().equals(properties.getSheetId())
                        || !helper.getTitle().equals(properties.getTitle())) {
                    throw new IllegalStateException("Helper sheet identity conflict: " + helper.getTitle());
                }
                return true;
            }
        }
        return false;
    }

    private void cleanupHelper(Sheets sheets, SheetProperties helper) {
        try {
            pause(1_000);
            repeatCellRequest(5, "delete helper " + helper.getTitle(), () -> {
                if (!helperExists(sheets, helper)) {
                    return null;
                }
                try {
                    executeReplacement(sheets, List.of(new Request().setDeleteSheet(new DeleteSheetRequest()
                            .setSheetId(helper.getSheetId()))));
                } catch (IOException failure) {
                    try {
                        if (!helperExists(sheets, helper)) {
                            return null;
                        }
                    } catch (IOException reconciliationFailure) {
                        failure.addSuppressed(reconciliationFailure);
                    }
                    throw failure;
                }
                return null;
            });
        } catch (RuntimeException failure) {
            logger.log(WARNING, "Could not clean up hidden helper %s (%d) in %s; it may need manual removal"
                    .formatted(helper.getTitle(), helper.getSheetId(), spreadSheetId), failure);
        } finally {
            sheetMetaData = null;
        }
    }

    private void pause(long millis) {
        try {
            var checkpoint = GoogleApiCancellation.currentCheckpoint();
            if (checkpoint == null) {
                sleeper.sleep(millis);
                return;
            }
            while (millis > 0) {
                checkpoint.run();
                var interval = Math.min(millis, STOP_CHECK_INTERVAL_MILLIS);
                sleeper.sleep(interval);
                millis -= interval;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Interrupted while waiting to access Google Sheets", e);
        }
    }

    static Request clearValues(
            int sheetId, int startRowIndex, Integer endRowIndex, int startColumnIndex, Integer endColumnIndex
    ) {
        var range = new GridRange().setSheetId(sheetId)
                .setStartRowIndex(startRowIndex).setEndRowIndex(endRowIndex)
                .setStartColumnIndex(startColumnIndex).setEndColumnIndex(endColumnIndex);
        return new Request().setRepeatCell(new RepeatCellRequest()
                .setRange(range).setCell(new CellData()).setFields("userEnteredValue"));
    }

    static Request writeValues(
            int sheetId, int startRowIndex, int startColumnIndex,
            List<List<CellData>> rows, int from, int to, int width
    ) {
        var data = new ArrayList<RowData>(to - from);
        for (int rowIndex = from; rowIndex < to; rowIndex++) {
            var values = new ArrayList<CellData>(width);
            var source = rows.get(rowIndex);
            for (int column = 0; column < width; column++) {
                var cell = column < source.size() ? source.get(column) : null;
                values.add(cell == null ? new CellData() : new CellData().setUserEnteredValue(cell.getUserEnteredValue()));
            }
            data.add(new RowData().setValues(values));
        }
        return new Request().setUpdateCells(new UpdateCellsRequest()
                .setStart(new GridCoordinate().setSheetId(sheetId)
                        .setRowIndex(startRowIndex).setColumnIndex(startColumnIndex))
                .setRows(data).setFields("userEnteredValue"));
    }

    static List<Request> dateFormats(
            int sheetId, int startRowIndex, int numberOfRows, Map<Integer, String> dateColumnFormats
    ) {
        if (numberOfRows == 0) {
            return List.of();
        }
        var requests = new ArrayList<Request>();
        for (var entry : new TreeMap<>(dateColumnFormats).entrySet()) {
            var range = new GridRange().setSheetId(sheetId)
                    .setStartRowIndex(startRowIndex).setEndRowIndex(startRowIndex + numberOfRows)
                    .setStartColumnIndex(entry.getKey() - 1).setEndColumnIndex(entry.getKey());
            var format = new CellFormat().setNumberFormat(new NumberFormat()
                    .setType(entry.getValue().contains("h") ? "DATE_TIME" : "DATE").setPattern(entry.getValue()));
            requests.add(new Request().setRepeatCell(new RepeatCellRequest()
                    .setRange(range).setCell(new CellData().setUserEnteredFormat(format))
                    .setFields("userEnteredFormat.numberFormat")));
        }
        return requests;
    }

    private static long estimatedPayloadBytes(List<List<CellData>> rows) {
        return rows.stream().mapToLong(SheetsAPI::estimatedRowBytes).sum();
    }

    private static long estimatedRowBytes(List<CellData> row) {
        long bytes = 80;
        for (var cell : row) {
            bytes += 100;
            if (cell != null && cell.getUserEnteredValue() != null
                    && cell.getUserEnteredValue().getStringValue() != null) {
                // Four bytes per character also covers UTF-8 and JSON escaping conservatively.
                bytes += 4L * cell.getUserEnteredValue().getStringValue().length();
            }
        }
        return bytes;
    }

    /**
     * Updates part of a sheet column.
     *
     * @param sheetName        the name of the sheet.
     * @param columnIdentifier the name of the column.
     * @param startRow         the first row to modify.
     * @param columnData       the data. Null values are stored as empty strings.
     */
    public void updateSheetColumnFromRow(String sheetName, String columnIdentifier, Integer startRow, List<?> columnData) {
        var values = columnData.stream().skip(startRow - 1).map(it -> {
            var o = it != null ? (Object) it : (Object) "";
            return List.of(o);
        }).toList();
        updateRange(
                "'%s'!%s%d:%s%d".formatted(sheetName, columnIdentifier, startRow, columnIdentifier, startRow + columnData.size() - 1),
                values
        );
    }

    public BatchUpdateSpreadsheetResponse formatDate(String spreadSheetId, int startColumn, int endColumn, int startRow, int endRow) {
        // Create the number format object
        NumberFormat numberFormat = new NumberFormat()
                .setType("DATE_TIME")
                .setPattern("dd/MM/yyyy hh:mm:ss");

        // Create the cell format object
        CellFormat cellFormat = new CellFormat()
                .setNumberFormat(numberFormat);

        var range = new GridRange()
                .setSheetId(getSheetId(spreadSheetId))
                .setStartColumnIndex(startColumn)
                .setEndColumnIndex(endColumn)
                .setStartRowIndex(startRow)
                .setEndRowIndex(endRow);
        // Create a repeat cell request
        RepeatCellRequest repeatCellRequest = new RepeatCellRequest()
                .setCell(new CellData().setUserEnteredFormat(cellFormat))
                .setRange(range)
                .setFields("userEnteredFormat.numberFormat");

        // Create a request to update the spreadsheet
        Request request = new Request().setRepeatCell(repeatCellRequest);
        var updateList = new ArrayList<Request>();
        updateList.add(request);

        var body = new BatchUpdateSpreadsheetRequest()
                .setRequests(updateList);

        // Execute the request
        var spreadsheets = getSheetsService().spreadsheets();
        var batchUpdate = repeatCellRequest(
                4,
                "batchUpdate(%s,%s)".formatted(spreadSheetId, body),
                () -> spreadsheets.batchUpdate(spreadSheetId, body)
        );
        return repeatCellRequest(
                5,
                "formatDate(%s,%d,%d,%d,%d)".formatted(spreadSheetId, startColumn, endColumn, startRow, endRow),
                batchUpdate::execute
        );
    }

    public BatchUpdateSpreadsheetResponse formatPercentage(String tabName, int startColumn, int endColumn, int startRow, int endRow) {
        // Create the number format object
        NumberFormat numberFormat = new NumberFormat()
                .setType("PERCENT")
                .setPattern("0.00%");

        // Create the cell format object
        CellFormat cellFormat = new CellFormat()
                .setNumberFormat(numberFormat);

        var range = new GridRange()
                .setSheetId(getSheetId(tabName))
                .setStartColumnIndex(startColumn)
                .setEndColumnIndex(endColumn)
                .setStartRowIndex(startRow)
                .setEndRowIndex(endRow);

        // Create a repeat cell request
        RepeatCellRequest repeatCellRequest = new RepeatCellRequest()
                .setCell(new CellData().setUserEnteredFormat(cellFormat))
                .setRange(range)
                .setFields("userEnteredFormat.numberFormat");

        // Create a request to update the spreadsheet
        Request request = new Request().setRepeatCell(repeatCellRequest);
        var updateList = new ArrayList<Request>();
        updateList.add(request);

        var body = new BatchUpdateSpreadsheetRequest()
                .setRequests(updateList);

        // Execute the request
        var spreadsheets = getSheetsService().spreadsheets();
        var batchUpdate = repeatCellRequest(
                4,
                "batchUpdate(%s,%s)".formatted(tabName, body),
                () -> spreadsheets.batchUpdate(spreadSheetId, body)
        );
        return repeatCellRequest(
                5,
                "formatPercentage(%s,%d,%d,%d,%d)".formatted(tabName, startColumn, endColumn, startRow, endRow),
                batchUpdate::execute
        );
    }

    public BatchUpdateSpreadsheetResponse formatAsCheckboxes(String spreadSheetId, int startColumn, int endColumn, int startRow, int endRow) {
        // Create a data validation rule
        DataValidationRule rule = new DataValidationRule()
                .setCondition(new BooleanCondition()
                        .setType("BOOLEAN"));

        // Create a cell style with the data validation rule
        var cellStyle = new CellData().setDataValidation(rule);

        var range = new GridRange()
                .setSheetId(getSheetId(spreadSheetId))
                .setStartColumnIndex(startColumn)
                .setEndColumnIndex(endColumn)
                .setStartRowIndex(startRow)
                .setEndRowIndex(endRow);
        // Create a repeat cell request
        RepeatCellRequest repeatCellRequest = new RepeatCellRequest()
                .setCell(cellStyle)
                .setRange(range)
                .setFields("*");

        // Create a request to update the spreadsheet
        Request request = new Request()
                .setRepeatCell(repeatCellRequest);

        var updateList = new ArrayList<Request>();
        updateList.add(request);
        var body = new BatchUpdateSpreadsheetRequest().setRequests(updateList);
        try {
            var batchUpdate = getSheetsService().spreadsheets().batchUpdate(spreadSheetId, body);
            return repeatCellRequest(
                    4,
                    "formatAsCheckboxes(%s,%d,%d,%d,%d)".formatted(spreadSheetId, startColumn, endColumn, startRow, endRow),
                    batchUpdate::execute
            );
        } catch (IOException cause) {
            throw new RuntimeException("Issue in updateRanges for the sheet %s".formatted(spreadSheetName), cause);
        }
    }

    @FunctionalInterface
    public interface Caller<T> {

        /**
         * Performs the call.
         *
         * @return a result
         * @throws IOException if an I/O error occurs.
         */
        T execute() throws IOException;
    }

    private <T> T repeatCellRequest(int maxRepetition, String callerDescription, Caller<T> caller) {
        var retryCount = maxRepetition;
        var retryDelay = 5_000;
        T result = null;
        while (retryCount > 0) {
            GoogleApiCancellation.check();
            try {
                var t0 = System.currentTimeMillis();
                result = caller.execute();
                var t1 = System.currentTimeMillis();
                if (t1 - t0 > 5_000) {
                    logger.log(WARNING, "Slow call to %s. Time: %d ms".formatted(callerDescription, t1 - t0));
                }
                retryCount = 0;
            } catch (IOException e) {
                if (e instanceof GoogleJsonResponseException g) {
                    if (g.getStatusCode() == 400) {
                        throw new RuntimeException("Bad request. %s on sheet %s".formatted(g.getDetails().getMessage(), spreadSheetName), e);
                    }
                }
                retryCount--;
                if (retryCount == 0) {
                    throw new RuntimeException("Issue in %s".formatted(callerDescription), e);
                }
                logger.log(WARNING, "IOException. Retrying after %d s. Retry count %d".formatted(retryDelay / 1000, retryCount));
                pause(retryDelay);
                retryDelay *= 2;
            }
        }
        return result;
    }

    public static List<List<List<Object>>> transformList(List<List<List<Object>>> inputList) {
        List<List<List<Object>>> outputList = new ArrayList<>();
        var firstRow = inputList.getFirst();
        var groupCount = firstRow.size();
        for (int groupNumber = 0; groupNumber < groupCount; groupNumber++) {
            var groupToFilter = groupNumber;
            outputList.add(inputList.stream()
                    .map(rowGroups -> rowGroups.get(groupToFilter))
                    .collect(Collectors.toList()));
        }
        return outputList;
    }

    private static void checkRectangle(int firstRow, int lastRow, int firstColumn, int lastColumn) {
        if (firstRow < 1 || firstColumn < 1 || lastRow < firstRow || lastColumn < firstColumn
                || (long) (lastRow - firstRow + 1) * (lastColumn - firstColumn + 1) > 50_000) {
            throw new IllegalArgumentException("A positive rectangle of at most 50,000 cells is required");
        }
    }

    /**
     * Reads formulas and literals as entered, without asking Sheets to calculate formulas.
     * Coordinates are one-based and inclusive. Missing cells in the requested rectangle are null.
     */
    public List<List<ExtendedValue>> getUserEnteredCells(String sheetName, int firstRow, int lastRow,
                                                         int firstColumn, int lastColumn) {
        checkRectangle(firstRow, lastRow, firstColumn, lastColumn);
        String range = "'" + sheetName.replace("'", "''") + "'!"
                + toColumnName(firstColumn) + firstRow + ":" + toColumnName(lastColumn) + lastRow;
        var response = repeatCellRequest(5, "read entered values " + range, () -> getSheetsService()
                .spreadsheets().get(spreadSheetId).setRanges(List.of(range))
                .setFields("sheets(data(startRow,startColumn,rowData(values(userEnteredValue))))").execute());
        var sheets = response.getSheets();
        if (sheets == null || sheets.size() != 1 || sheets.getFirst().getData() == null
                || sheets.getFirst().getData().size() != 1) {
            throw new IllegalStateException("Missing grid data for " + range);
        }
        var grid = sheets.getFirst().getData().getFirst();
        int height = lastRow - firstRow + 1;
        int width = lastColumn - firstColumn + 1;
        int rowOffset = Objects.requireNonNullElse(grid.getStartRow(), 0) - (firstRow - 1);
        int columnOffset = Objects.requireNonNullElse(grid.getStartColumn(), 0) - (firstColumn - 1);
        List<RowData> rows = Objects.requireNonNullElse(grid.getRowData(), List.of());
        if (rowOffset < 0 || columnOffset < 0 || rowOffset >= height || columnOffset >= width
                || rows.size() > height - rowOffset) {
            throw new IllegalStateException("Unexpected grid coordinates for " + range);
        }
        var result = new ArrayList<List<ExtendedValue>>(height);
        for (int i = 0; i < height; i++) {
            result.add(new ArrayList<>(Collections.nCopies(width, null)));
        }
        for (int i = 0; i < rows.size(); i++) {
            var cells = rows.get(i).getValues();
            if (cells == null) continue;
            if (cells.size() > width - columnOffset) throw new IllegalStateException("Extra cells returned for " + range);
            for (int j = 0; j < cells.size(); j++) {
                result.get(rowOffset + i).set(columnOffset + j, cells.get(j).getUserEnteredValue());
            }
        }
        return result;
    }

    /** Reads evaluated PNKs and tab names. A socket timeout allows the caller to use its formula fallback. */
    public List<List<Object>> getEmployeeTabSettings() throws SocketTimeoutException {
        try {
            return readEmployeeColumns("Setari", "C:C", "E:E", 0, true);
        } catch (UncheckedIOException e) {
            if (e.getCause() instanceof SocketTimeoutException timeout) throw timeout;
            throw e;
        }
    }

    /** Reads both catalog fields in one request, preserving the row numbers used in the employee workbook. */
    public List<List<Object>> getEmployeeTabCatalog(String sheetName) {
        return readEmployeeColumns(sheetName, "C4:C400", "BH4:BH400", 397, false);
    }

    private List<List<Object>> readEmployeeColumns(String sheetName, String left, String right,
                                                   int fixedRows, boolean fallBackOnTimeout) {
        String prefix = "'" + sheetName.replace("'", "''") + "'!";
        var response = repeatCellRequest(5, "read employee columns " + sheetName, () -> {
            try {
                return getSheetsService().spreadsheets().values().batchGet(spreadSheetId)
                        .setRanges(List.of(prefix + left, prefix + right))
                        .setMajorDimension(COLUMNS).setValueRenderOption(UNFORMATTED_VALUE).execute();
            } catch (IOException error) {
                if (fallBackOnTimeout) {
                    for (Throwable cause = error; cause != null; cause = cause.getCause()) {
                        if (cause instanceof SocketTimeoutException timeout) throw new UncheckedIOException(timeout);
                    }
                }
                throw error;
            }
        });
        var ranges = response.getValueRanges();
        if (ranges == null || ranges.size() != 2) throw new IllegalStateException("Incomplete column pair for " + sheetName);
        var labels = employeeColumn(ranges.get(0), sheetName, left);
        var values = employeeColumn(ranges.get(1), sheetName, right);
        int size = Math.max(labels.size(), values.size());
        if (fixedRows != 0 && size > fixedRows) throw new IllegalStateException("Extra rows returned for " + sheetName);
        var rows = new ArrayList<List<Object>>();
        for (int i = 0; i < (fixedRows == 0 ? size : fixedRows); i++) {
            rows.add(Arrays.asList(i < labels.size() ? labels.get(i) : null, i < values.size() ? values.get(i) : null));
        }
        return rows;
    }

    private static List<Object> employeeColumn(ValueRange result, String sheetName, String requested) {
        String a1 = result.getRange();
        if (a1 == null || !COLUMNS.equals(result.getMajorDimension())) {
            throw new IllegalStateException("Missing column metadata for " + sheetName + "!" + requested);
        }
        int delimiter = a1.lastIndexOf('!');
        String worksheet = delimiter >= 0 ? a1.substring(0, delimiter) : "";
        String cells = a1.substring(delimiter + 1);
        String column = requested.substring(0, requested.indexOf(':'));
        boolean wholeColumn = requested.equals(column + ":" + column);
        if ((!worksheet.equals(sheetName) && !worksheet.equals("'" + sheetName.replace("'", "''") + "'"))
                || !(cells.equals(requested) || wholeColumn && cells.matches(column + "1:" + column + "[1-9][0-9]*"))) {
            throw new IllegalStateException("Unexpected range returned for " + sheetName + "!" + requested);
        }
        var columns = result.getValues();
        if (columns == null || columns.isEmpty()) return List.of();
        if (columns.size() != 1 || columns.getFirst() == null) {
            throw new IllegalStateException("Expected one column for " + sheetName + "!" + requested);
        }
        return columns.getFirst();
    }

    /**
     * Read multiple columns from a sheet.
     *
     * @param sheetName name of the sheet.
     * @param columns   columns to read.
     * @return list of rows.
     */
    public List<List<Object>> getMultipleColumns(String sheetName, String... columns) {
        var ranges = Arrays.stream(columns).map(c -> "%1$s!%2$s:%2$s".formatted(sheetName, c)).toList();
        var inputValues = getSheetsService().spreadsheets().values();
        var batchGet = repeatCellRequest(
                4,
                "batchGet(%s,%s)".formatted(spreadSheetId, String.join(",", columns)),
                () -> inputValues.batchGet(spreadSheetId)
        );
        var command = batchGet.setRanges(ranges).setMajorDimension(COLUMNS).setValueRenderOption(UNFORMATTED_VALUE);
        BatchGetValuesResponse response = repeatCellRequest(
                5,
                "getMultipleColumns(%s,%s)".formatted(spreadSheetId, String.join(",", columns)),
                command::execute
        );
        var result = response.getValueRanges();
        var rows = new ArrayList<List<Object>>();
        if (result != null && result.size() == columns.length) {
            var columnData = result.stream().map(SheetsAPI::columnValues).toList();
            var maxRow = columnData.stream().mapToInt(List::size).max().orElse(0);
            for (int rowNumber = 0; rowNumber < maxRow; rowNumber++) {
                var row = new ArrayList<>(columns.length);
                for (var column : columnData) {
                    row.add(rowNumber < column.size() ? column.get(rowNumber) : 0);
                }
                rows.add(row);
            }
        }
        return rows;
    }

    /**
     * Converts from a Java type to cell data.
     *
     * @param value plain Java value
     * @return wrapped data
     */
    public static CellData toCellData(Object value) {
        if (value instanceof Number n) {
            return new CellData().setUserEnteredValue(new ExtendedValue().setNumberValue(n.doubleValue()));
        } else if (value instanceof Boolean b) {
            return new CellData().setUserEnteredValue(new ExtendedValue().setBoolValue(b));
        } else {
            return new CellData().setUserEnteredValue(new ExtendedValue().setStringValue(value.toString()));
        }
    }

    @Override
    public String toString() {
        return "SheetsAPI{" + "appName='" + appName + '\'' + ", spreadSheetName='" + spreadSheetName + '\'' + ", spreadSheetId='" + spreadSheetId + '\'' + '}';
    }

    @Override
    public final boolean equals(Object o) {
        if (!(o instanceof SheetsAPI sheetsAPI)) return false;
        return appName.equals(sheetsAPI.appName) && Objects.equals(spreadSheetId, sheetsAPI.spreadSheetId) && spreadSheetName.equals(sheetsAPI.spreadSheetName);
    }

    @Override
    public int hashCode() {
        int result = appName.hashCode();
        result = 31 * result + Objects.hashCode(spreadSheetId);
        result = 31 * result + spreadSheetName.hashCode();
        return result;
    }

    private Sheets getSheetsService() {
        if (service != null) {
            return service;
        }
        try {
            final NetHttpTransport httpTransport = GoogleNetHttpTransport.newTrustedTransport();
            var initializer = setHttpTimeout(new HttpCredentialsAdapter(getCredentials(httpTransport)));
            return sheetsService(appName, httpTransport, initializer);
        } catch (GeneralSecurityException | IOException e) {
            throw new RuntimeException("Couldn't set up sheets service", e);
        }
    }

    private static Sheets sheetsService(String appName, HttpTransport transport, HttpRequestInitializer initializer) {
        return new Sheets.Builder(transport, jsonFactory, initializer).setApplicationName(appName).build();
    }

    private static HttpRequestInitializer setHttpTimeout(final HttpRequestInitializer requestInitializer) {
        return httpRequest -> {
            requestInitializer.initialize(httpRequest);
            httpRequest.setConnectTimeout(10_000);
            httpRequest.setReadTimeout(100_000);
        };
    }
}
