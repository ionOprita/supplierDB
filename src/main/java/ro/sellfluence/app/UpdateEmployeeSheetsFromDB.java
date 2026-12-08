package ro.sellfluence.app;

import com.google.api.client.http.HttpResponseException;
import ro.sellfluence.apphelper.EmployeeSheetData;
import ro.sellfluence.db.EmagMirrorDB;
import ro.sellfluence.db.ProductTable.ProductInfo;
import ro.sellfluence.googleapi.GoogleApiCancellation;
import ro.sellfluence.googleapi.SheetsAPI;
import ro.sellfluence.support.Arguments;
import ro.sellfluence.support.Logs;
import ro.sellfluence.support.UsefulMethods;

import java.io.IOException;
import java.math.BigDecimal;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.function.Function;
import java.util.logging.Logger;
import java.util.stream.Collectors;

import static java.util.Comparator.comparing;
import static java.util.logging.Level.INFO;
import static java.util.logging.Level.WARNING;
import static ro.sellfluence.apphelper.Defaults.databaseOptionName;
import static ro.sellfluence.apphelper.Defaults.defaultDatabase;
import static ro.sellfluence.apphelper.Defaults.defaultGoogleApp;
import static ro.sellfluence.googleapi.SheetsAPI.getSpreadSheetByName;

/**
 * Update the employee sheets with new orders for them to call users for feedback.
 */
public class UpdateEmployeeSheetsFromDB {

    private static final Logger logger = Logs.getConsoleAndFileLogger("UpdateEmployeeSheetsWarnings", WARNING, 10, 1_000_000);
    private static final Logger progressLogger = Logs.getConsoleAndFileLogger("UpdateEmployeeSheetsProgress", INFO, 10, 1_000_000);

    private static final String statisticSheetName = "Statistici/luna";

    private static final Set<String> suburbsToExclude = Set.of();

    private static final Set<String> citiesToExclude = Set.of("Brasov", "Braşov", "Sectorul 1", "Sectorul 2", "Sectorul 3", "Sectorul 4", "Sectorul 5", "Sectorul 6",
            "Iasi", "Popesti-Leordeni", "Popeşti-Leordeni", "Cluj-Napoca");

    static void main(String[] args) throws SQLException, IOException {
        var arguments = new Arguments(args);
        var mirrorDB = EmagMirrorDB.getEmagMirrorDB(arguments.getOption(databaseOptionName, defaultDatabase));
        updateSheets(mirrorDB);
    }

    public static void updateSheets(EmagMirrorDB mirrorDB) {
        updateSheets(mirrorDB, () -> {});
    }

    public static void updateSheets(EmagMirrorDB mirrorDB, Runnable checkpoint) {
        try {
            var updateSheets = new UpdateEmployeeSheetsFromDB();
            updateSheets.transferFromDBToSheet(mirrorDB, checkpoint);
        } catch (SQLException e) {
            throw new RuntimeException(e);
        }
    }

    @FunctionalInterface
    interface OrderReader {
        List<EmployeeSheetData> read(String pnk, LocalDateTime start, LocalDateTime end) throws SQLException;
    }

    public void transferFromDBToSheet(EmagMirrorDB mirrorDB) throws SQLException {
        transferFromDBToSheet(mirrorDB, () -> {});
    }

    private void transferFromDBToSheet(EmagMirrorDB mirrorDB, Runnable checkpoint) throws SQLException {
        checkpoint.run();
        transfer(mirrorDB.readProducts(), name -> getSpreadSheetByName(defaultGoogleApp, name),
                mirrorDB::readOrderData, LocalDate.now(), checkpoint);
    }

    static void transfer(List<ProductInfo> products, Function<String, SheetsAPI> workbookByName,
                         OrderReader orders, LocalDate today) {
        transfer(products, workbookByName, orders, today, () -> {});
    }

    static void transfer(List<ProductInfo> products, Function<String, SheetsAPI> workbookByName,
                         OrderReader orders, LocalDate today, Runnable checkpoint) {
        var productsByPnk = new LinkedHashMap<String, ProductInfo>();
        for (var product : products) {
            if (product.retracted() || !hasText(product.productCode()) || !hasText(product.pnk())) {
                continue;
            }
            if (productsByPnk.put(product.pnk(), product) != null) {
                logger.warning("Duplicate product mapping for PNK " + product.pnk());
            }
        }

        var destinations = new LinkedHashMap<String, Map<String, List<String>>>();
        for (var product : productsByPnk.values()) {
            if (!hasText(product.employeeSheetName()) || !hasText(product.employeeSheetTab())) {
                logger.warning("Missing employee workbook or tab for PNK " + product.pnk());
                continue;
            }
            destinations.computeIfAbsent(product.employeeSheetName(), _ -> new LinkedHashMap<>())
                    .computeIfAbsent(product.employeeSheetTab(), _ -> new ArrayList<>()).add(product.pnk());
        }

        var failures = new ArrayList<String>();
        for (var workbook : destinations.entrySet()) {
            checkpoint.run();
            var name = workbook.getKey();
            SheetsAPI sheet;
            Map<String, LocalDate> dates;
            String operation = "resolve workbook";
            try {
                sheet = workbookByName.apply(name);
                if (sheet == null) {
                    failures.add(name + " — workbook not found");
                    continue;
                }
                operation = "read " + statisticSheetName;
                checkpoint.run();
                dates = datesByProductForSheet(sheet);
            } catch (CancellationException stopped) {
                throw stopped;
            } catch (RuntimeException e) {
                failures.add(failure(name, operation, e));
                continue;
            }
            for (var tab : workbook.getValue().entrySet()) {
                checkpoint.run();
                transferTab(name, sheet, tab.getKey(), tab.getValue(), dates, orders, today, failures, checkpoint);
            }
        }
        if (!failures.isEmpty()) {
            throw new IllegalStateException("Employee sheet transfer failures (%d):\n%s"
                    .formatted(failures.size(), String.join("\n", failures)));
        }
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private static Map<String, LocalDate> datesByProductForSheet(SheetsAPI sheet) {
        var dates = new HashMap<String, LocalDate>();
        for (var row : sheet.getMultipleColumns(statisticSheetName, "C", "E").stream().skip(7).toList()) {
            if (row.size() >= 2 && row.getFirst() instanceof String pnk && !pnk.isEmpty()
                    && row.get(1) instanceof BigDecimal date) {
                dates.put(pnk, UsefulMethods.sheetToLocalDate(date));
            }
        }
        return dates;
    }

    private static void transferTab(String workbook, SheetsAPI sheet, String tab, List<String> pnks,
                                    Map<String, LocalDate> dates, OrderReader orders, LocalDate today,
                                    List<String> failures, Runnable checkpoint) {
        String destination = workbook + " / " + tab;
        String operation = "read orders";
        List<List<List<Object>>> chunks;
        int nextRow;
        boolean finishTabBeforeStopping;
        try {
            var candidates = new LinkedHashSet<EmployeeSheetData>();
            var end = today.minusDays(6).atStartOfDay();
            for (var pnk : pnks) {
                checkpoint.run();
                var start = dates.getOrDefault(pnk, today.minusMonths(1)).atStartOfDay();
                for (var line : orders.read(pnk, start, end)) {
                    if (line.quantity() > 0
                            && (line.shippingSuburb() == null || !suburbsToExclude.contains(line.shippingSuburb()))
                            && (line.shippingCity() == null || !citiesToExclude.contains(line.shippingCity()))) {
                        candidates.add(line);
                    }
                }
            }
            if (candidates.isEmpty()) {
                return;
            }

            operation = "read column A";
            checkpoint.run();
            var orderIds = sheet.getUnformattedColumn(tab, "A").stream()
                    .map(UpdateEmployeeSheetsFromDB::orderIdText).toList();
            if (orderIds.stream().noneMatch(UpdateEmployeeSheetsFromDB::hasText)) {
                failures.add(destination + " — column A has no header or order IDs");
                return;
            }
            var existing = new HashSet<>(orderIds);
            var missing = candidates.stream().filter(line -> !existing.contains(line.orderId()))
                    .sorted(comparing(EmployeeSheetData::orderDate).thenComparing(EmployeeSheetData::orderId)
                            .thenComparing(EmployeeSheetData::partNumberKey))
                    .toList();
            if (missing.isEmpty()) {
                return;
            }

            operation = "read column G";
            checkpoint.run();
            var existingPnks = sheet.getColumn(tab, "G").stream().skip(3)
                    .filter(UpdateEmployeeSheetsFromDB::hasText).collect(Collectors.toSet());
            var candidatePnks = missing.stream().map(EmployeeSheetData::partNumberKey).collect(Collectors.toSet());
            if (!existingPnks.isEmpty() && Collections.disjoint(existingPnks, candidatePnks)) {
                failures.add(destination + " — column G does not match expected PNKs " + candidatePnks);
                return;
            }
            if (existingPnks.size() > 1) {
                logger.warning("Multiple existing PNKs in " + destination);
            }

            nextRow = Math.max(5, orderIds.size() + 1);
            operation = "prepare order rows";
            chunks = orderChunks(missing);
            // A retry validates the remaining PNKs against the rows already on the tab.
            finishTabBeforeStopping = candidatePnks.size() > 1 && !existingPnks.containsAll(candidatePnks);
        } catch (CancellationException stopped) {
            throw stopped;
        } catch (SQLException | RuntimeException e) {
            failures.add(failure(destination, operation, e));
            return;
        }

        if (finishTabBeforeStopping) {
            checkpoint.run();
            GoogleApiCancellation.runWithoutCheckpoint(() ->
                    writeOrderChunks(sheet, tab, nextRow, chunks, destination, failures, () -> {}));
        } else {
            writeOrderChunks(sheet, tab, nextRow, chunks, destination, failures, checkpoint);
        }
        checkpoint.run();
    }

    private static void writeOrderChunks(SheetsAPI sheet, String tab, int nextRow, List<List<List<Object>>> chunks,
                                         String destination, List<String> failures, Runnable checkpoint) {
        int added = 0;
        for (var chunk : chunks) {
            checkpoint.run();
            var range = "'%s'!A%d:N%d".formatted(tab.replace("'", "''"), nextRow, nextRow + chunk.size() - 1);
            try {
                sheet.updateRange(range, chunk);
            } catch (CancellationException stopped) {
                throw stopped;
            } catch (RuntimeException error) {
                failures.add(failure(destination, "write " + range, error));
                return;
            }
            nextRow += chunk.size();
            added += chunk.size();
        }
        progressLogger.log(INFO, "Added %d rows to %s.".formatted(added, destination));
    }

    private static String orderIdText(Object value) {
        if (value instanceof Number number) {
            return new BigDecimal(number.toString()).stripTrailingZeros().toPlainString();
        }
        return value instanceof String text ? text : "";
    }

    private static String failure(String destination, String operation, Exception error) {
        // Google and database exceptions can include the submitted values, including customer details.
        if (Thread.currentThread().isInterrupted()) {
            throw new IllegalStateException("Employee sheet transfer interrupted during " + operation + " at " + destination);
        }
        String detail = error.getClass().getSimpleName();
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            detail = cause.getClass().getSimpleName();
            if (cause instanceof HttpResponseException http) {
                detail += ", HTTP " + http.getStatusCode();
                break;
            }
            if (cause instanceof SQLException sql && sql.getSQLState() != null
                    && sql.getSQLState().matches("[A-Z0-9]{5}")) {
                detail += ", SQLState " + sql.getSQLState();
                break;
            }
        }
        return "%s — %s failed (%s)".formatted(destination, operation, detail);
    }

    /**
     * Format of date as used in the spreadsheet.
     */
    private static final DateTimeFormatter dateFormat = DateTimeFormatter.ofPattern("dd/MM/yyyy");

    /**
     * Create a row of data suitable to be inserted into the sheet out of the collected data.
     *
     * @param data collected data for the order and product.
     * @return row that needs to be inserted in the sheet.
     */
    private static List<Object> mapEmagToRow(EmployeeSheetData data) {
        var row = new ArrayList<>();
        row.add(data.orderId());
        row.add(data.quantity());
        row.add(String.format(Locale.US, "%.2f", data.price()));
        row.add(data.isCompany() ? "Yes" : "No");
        row.add(data.orderDate().format(dateFormat));
        row.add(data.productName());
        row.add(data.partNumberKey());
        row.add(data.billingName());
        row.add(data.billingPhone());
        row.add(data.userName());
        row.add(data.clientName());
        row.add(data.clientPhone());
        row.add(data.deliveryAddress());
        row.add(data.deliveryMode());
        return row;
    }

    private static final int chunkSize = 50;

    private static List<List<List<Object>>> orderChunks(List<EmployeeSheetData> missing) {
        // Column A identifies an entire order on retry. Commit every line of that order in one request.
        var byOrder = missing.stream().collect(Collectors.groupingBy(EmployeeSheetData::orderId,
                LinkedHashMap::new, Collectors.toList()));
        var chunks = new ArrayList<List<List<Object>>>();
        var chunk = new ArrayList<List<Object>>();
        for (var lines : byOrder.values()) {
            if (!chunk.isEmpty() && chunk.size() + lines.size() > chunkSize) {
                chunks.add(chunk);
                chunk = new ArrayList<>();
            }
            for (var line : lines) {
                chunk.add(mapEmagToRow(line));
            }
        }
        if (!chunk.isEmpty()) {
            chunks.add(chunk);
        }
        return chunks;
    }
}
