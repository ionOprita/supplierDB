package ro.sellfluence.app;

import com.google.api.services.sheets.v4.model.ExtendedValue;
import ro.sellfluence.apphelper.BackgroundJob.TaskStoppedException;
import ro.sellfluence.db.EmagMirrorDB;
import ro.sellfluence.db.ProductTable.EmployeeSheetTabUpdate;
import ro.sellfluence.db.ProductTable.ProductInfo;
import ro.sellfluence.googleapi.SheetsAPI;
import ro.sellfluence.support.Logs;

import java.net.SocketTimeoutException;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.logging.Logger;
import java.util.stream.Collectors;

import static java.util.logging.Level.INFO;
import static java.util.logging.Level.WARNING;
import static ro.sellfluence.apphelper.Defaults.defaultGoogleApp;
import static ro.sellfluence.apphelper.Defaults.mainSpreadsheet;
import static ro.sellfluence.googleapi.SheetsAPI.getSpreadSheetByName;

/**
 * Updates only the product table's employee-sheet tab mappings from the individual employee spreadsheets.
 */
public class UpdateProductEmployeeSheetTabsFromSheets {

    private static final Logger logger = Logs.getConsoleLogger("updateProductEmployeeSheetTabsWarnings", WARNING);
    private static final Logger infos = Logs.getConsoleAndFileLogger(
            "updateProductEmployeeSheetTabsInfos",
            INFO,
            10,
            1_000_000
    );
    private static final String settingsSheetName = "Setari";

    /**
     * Reads every referenced employee spreadsheet once. Each successfully read spreadsheet is stored independently,
     * so a timeout does not prevent healthy spreadsheets from making progress.
     */
    public static void updateEmployeeSheetTabs(EmagMirrorDB mirrorDB) throws SQLException {
        updateEmployeeSheetTabs(mirrorDB, () -> {});
    }

    public static void updateEmployeeSheetTabs(EmagMirrorDB mirrorDB, Runnable stopCheckpoint) throws SQLException {
        stopCheckpoint.run();
        updateEmployeeSheetTabs(mirrorDB.readProducts(), name -> getSpreadSheetByName(defaultGoogleApp, name),
                mirrorDB::updateProductEmployeeSheetTabs, stopCheckpoint);
    }

    @FunctionalInterface
    interface TabWriter {
        int update(List<EmployeeSheetTabUpdate> updates) throws SQLException;
    }

    static void updateEmployeeSheetTabs(List<ProductInfo> products, Function<String, SheetsAPI> workbookByName,
                                        TabWriter writer) {
        updateEmployeeSheetTabs(products, workbookByName, writer, () -> {});
    }

    private static void updateEmployeeSheetTabs(List<ProductInfo> products, Function<String, SheetsAPI> workbookByName,
                                                TabWriter writer, Runnable stopCheckpoint) {
        stopCheckpoint.run();
        var catalog = new TabCatalog(workbookByName, stopCheckpoint);
        var productsByEmployeeSheet = products.stream()
                .filter(product -> hasText(product.productCode()))
                .filter(product -> hasText(product.pnk()))
                .filter(product -> hasText(product.employeeSheetName()))
                .collect(Collectors.groupingBy(
                        ProductInfo::employeeSheetName,
                        LinkedHashMap::new,
                        Collectors.toList()
                ));

        var attemptedGroups = productsByEmployeeSheet.size();
        var unresolvedProducts = products.stream()
                .filter(product -> hasText(product.productCode()))
                .filter(product -> !hasText(product.pnk()) || !hasText(product.employeeSheetName()))
                .map(product -> tabUpdate(product, null))
                .toList();
        if (!unresolvedProducts.isEmpty()) {
            attemptedGroups++;
        }
        var updatedRows = 0;
        var failures = new ArrayList<Exception>();
        var failedEmployeeSheets = 0;
        stopCheckpoint.run();
        try {
            updatedRows += writer.update(unresolvedProducts);
        } catch (TaskStoppedException e) {
            throw e;
        } catch (Exception e) {
            failures.add(new RuntimeException("Products without a complete employee sheet mapping failed.", e));
            logger.log(WARNING, "Could not clear employee sheet tabs for products without a complete sheet mapping.", e);
        }

        for (var entry : productsByEmployeeSheet.entrySet()) {
            stopCheckpoint.run();
            var employeeSheetName = entry.getKey();
            try {
                var spreadSheet = workbookByName.apply(employeeSheetName);
                stopCheckpoint.run();
                if (spreadSheet == null) {
                    throw new RuntimeException("Spreadsheet %s not found.".formatted(employeeSheetName));
                }
                infos.log(INFO, () -> "Read from %s %s columns C and E."
                        .formatted(spreadSheet.getSpreadSheetName(), settingsSheetName));
                var mappings = readMappings(spreadSheet, entry.getValue(), catalog);
                stopCheckpoint.run();
                var sheetUpdates = tabUpdatesFor(entry.getValue(), mappings);
                for (var update : sheetUpdates) {
                    if (update.tabName() == null) {
                        logger.log(WARNING, "No employee sheet tab mapping found for PNK %s in spreadsheet %s."
                                .formatted(update.pnk(), employeeSheetName));
                    }
                }
                stopCheckpoint.run();
                updatedRows += writer.update(sheetUpdates);
            } catch (TaskStoppedException e) {
                throw e;
            } catch (Exception e) {
                failedEmployeeSheets++;
                failures.add(new RuntimeException("Employee spreadsheet %s failed."
                        .formatted(employeeSheetName), e));
                logger.log(WARNING, "Could not update employee sheet tabs from spreadsheet %s."
                        .formatted(employeeSheetName), e);
            }
        }

        var finalUpdatedRows = updatedRows;
        var finalAttemptedGroups = attemptedGroups;
        var successfulEmployeeSheets = productsByEmployeeSheet.size() - failedEmployeeSheets;
        infos.log(INFO, () -> "Updated employee_sheet_tab for %d products from %d employee spreadsheets."
                .formatted(finalUpdatedRows, successfulEmployeeSheets));
        if (!failures.isEmpty()) {
            var failure = new RuntimeException("Could not update employee sheet tabs for %d of %d groups."
                    .formatted(failures.size(), finalAttemptedGroups));
            failures.forEach(failure::addSuppressed);
            throw failure;
        }
    }

    private static Map<String, String> readMappings(SheetsAPI workbook, List<ProductInfo> products,
                                                    TabCatalog catalog) {
        try {
            return mappingsFrom(workbook.getEmployeeTabSettings());
        } catch (SocketTimeoutException timeout) {
            infos.info(() -> "Timed out reading calculated Setari values in " + workbook.getSpreadSheetName()
                    + ". Checking the settings template against the product catalog.");
            try {
                var mappings = catalog.resolveSettings(workbook, products);
                infos.info(() -> "Verified " + mappings.size() + " settings entries for "
                        + workbook.getSpreadSheetName() + " using the product catalog.");
                return mappings;
            } catch (TaskStoppedException stopped) {
                throw stopped;
            } catch (RuntimeException failure) {
                failure.addSuppressed(timeout);
                throw failure;
            }
        }
    }

    /** One catalog snapshot per run, loaded only when calculated settings time out. */
    private static final class TabCatalog {
        private final Function<String, SheetsAPI> workbookByName;
        private final Runnable stopCheckpoint;
        private SheetsAPI source;
        private List<List<Object>> rows;

        private TabCatalog(Function<String, SheetsAPI> workbookByName, Runnable stopCheckpoint) {
            this.workbookByName = workbookByName;
            this.stopCheckpoint = stopCheckpoint;
        }

        Map<String, String> resolveSettings(SheetsAPI workbook, List<ProductInfo> products) {
            stopCheckpoint.run();
            var grids = workbook.getSheetGrids();
            var settings = grids.stream().filter(grid -> settingsSheetName.equals(grid.title())).findFirst()
                    .orElseThrow(() -> new IllegalStateException("Missing Setari tab."));
            if (settings.rows() < 3 || settings.columns() < 5) {
                throw new IllegalStateException("Missing Setari settings columns or data rows.");
            }
            if (source == null) {
                stopCheckpoint.run();
                source = Objects.requireNonNull(workbookByName.apply(mainSpreadsheet), "Missing product catalog.");
            }
            var mirror = grids.stream().filter(grid -> EmployeeTabSettingsTemplate.CATALOG_TAB.equals(grid.title()))
                    .findFirst().orElseThrow(() -> new IllegalStateException("Missing product catalog mirror tab."));
            if (mirror.rows() < 400 || mirror.columns() < 29) {
                throw new IllegalStateException("The product catalog mirror is smaller than the template import.");
            }
            stopCheckpoint.run();
            var rawMirror = workbook.getUserEnteredCells(mirror.title(), 1, 400, 1, 29);
            EmployeeTabSettingsTemplate.verifyImport(rawMirror, source.getSpreadSheetId());

            var settingsRows = new ArrayList<List<ExtendedValue>>();
            for (int first = 3; first <= settings.rows(); first += 1000) {
                stopCheckpoint.run();
                settingsRows.addAll(workbook.getUserEnteredCells(settingsSheetName, first,
                        Math.min(first + 999, settings.rows()), 2, 5));
            }
            if (rows == null) {
                stopCheckpoint.run();
                rows = source.getEmployeeTabCatalog(EmployeeTabSettingsTemplate.CATALOG_TAB);
            }
            var tabRowCounts = grids.stream().filter(grid -> grid.columns() > 0)
                    .collect(Collectors.toMap(SheetsAPI.SheetGrid::title, SheetsAPI.SheetGrid::rows));
            var assignedPnks = products.stream().map(ProductInfo::pnk).collect(Collectors.toSet());
            return EmployeeTabSettingsTemplate.mappings(settingsRows, tabRowCounts, rows, assignedPnks);
        }
    }

    static Map<String, String> mappingsFrom(List<List<Object>> rows) {
        Objects.requireNonNull(rows);
        var mappings = new LinkedHashMap<String, String>();
        for (var row : rows.stream().skip(2).toList()) {
            if (row == null || row.size() < 2
                    || !(row.get(0) instanceof String pnk) || !hasText(pnk)
                    || !(row.get(1) instanceof String tabName) || !hasText(tabName)) {
                continue;
            }
            var oldTabName = mappings.put(pnk, tabName);
            if (oldTabName != null && !oldTabName.equals(tabName)) {
                logger.log(WARNING, "Replaced duplicate employee sheet mapping for PNK %s: from %s to %s."
                        .formatted(pnk, oldTabName, tabName));
            }
        }
        return mappings;
    }

    static List<EmployeeSheetTabUpdate> tabUpdatesFor(List<ProductInfo> products, Map<String, String> mappings) {
        Objects.requireNonNull(products);
        Objects.requireNonNull(mappings);
        return products.stream()
                .filter(Objects::nonNull)
                .filter(product -> hasText(product.productCode()))
                .map(product -> tabUpdate(
                        product,
                        hasText(product.pnk()) ? mappings.get(product.pnk()) : null
                ))
                .toList();
    }

    private static EmployeeSheetTabUpdate tabUpdate(ProductInfo product, String tabName) {
        return new EmployeeSheetTabUpdate(
                product.productCode(),
                product.pnk(),
                product.employeeSheetName(),
                tabName
        );
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
}
