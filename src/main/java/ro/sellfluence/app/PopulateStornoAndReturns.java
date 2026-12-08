package ro.sellfluence.app;

import ro.sellfluence.db.EmagMirrorDB;
import ro.sellfluence.db.ProductTable;
import ro.sellfluence.googleapi.SheetsAPI;
import ro.sellfluence.support.Arguments;
import ro.sellfluence.support.Logs;
import ro.sellfluence.support.Statistics;

import java.io.IOException;
import java.math.BigDecimal;
import java.sql.SQLException;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Logger;

import static com.google.common.base.Strings.nullToEmpty;
import static java.util.logging.Level.INFO;
import static ro.sellfluence.apphelper.Defaults.databaseOptionName;
import static ro.sellfluence.apphelper.Defaults.defaultDatabase;
import static ro.sellfluence.apphelper.Defaults.defaultGoogleApp;
import static ro.sellfluence.db.ProductTable.ProductInfo.vendorGroupNumber;
import static ro.sellfluence.support.UsefulMethods.toColumnName;

public class PopulateStornoAndReturns {
    private static final Logger logger = Logs.getConsoleAndFileLogger("PopulateStornoAndReturns", INFO, 10, 1_000_000);
    private static final String spreadSheetName = "Cent. - Ret. Sto. Ref. Inl.";
    private static final String stornoSheetName = "(GLB) Sto./M.";
    private static final String returnsSheetName = "(GLB) Ret./M.";
    private static final String percentStornoSheetName = "(GLB) Prod. Sto./M. (%)";
    private static final String percentReturnSheetName = "(GLB) Prod. Ret./M. (%)";
    private static final String overviewsSheetName = "(GLB) Cent. Prod. (%)";
    private static final int hasProductRetrasColumns = 6;
    private static final int withoutProductRetras = 5;

    private static final int monthRow = 2;
    private static final int firstDataRow = 8;

    static void main(String[] args) throws SQLException, IOException {
        var arguments = new Arguments(args);
        var mirrorDB = EmagMirrorDB.getEmagMirrorDB(arguments.getOption(databaseOptionName, defaultDatabase));
        updateSpreadsheets(mirrorDB);
        updateOverviewSheet(mirrorDB);
    }

    public static void updateOverviewSheet(EmagMirrorDB mirrorDB) throws SQLException {
        var sheet = SheetsAPI.getSpreadSheetByName(defaultGoogleApp, spreadSheetName);
        if (sheet == null) {
            throw new RuntimeException("Could not find the spreadsheet %s.".formatted(spreadSheetName));
        }
        var vendors = mirrorDB.readVendorCompanies();
        var products = mirrorDB.readProducts().stream().filter(prod -> prod.pnk() != null && !prod.pnk().isBlank()).sorted(ProductTable.ProductInfo.nameComparator).toList();
        var replaceData = readReplacements(products, sheet);
        YearMonth month = YearMonth.now();
        var aggregateMonthsList = List.of(6, 12);
        var confidenceLevel = 0.95;
        var ordersByMonth = new HashMap<Integer, Map<String, Map<YearMonth, Integer>>>();
        for (var aggregateMonth : aggregateMonthsList) {
            var aggregateStart = month.minusMonths(aggregateMonth);
            ordersByMonth.put(aggregateMonth, mirrorDB.countOrdersByMonth(aggregateStart, month));
        }
        var returns = new HashMap<Integer, Map<String, Map<YearMonth, Integer>>>();
        for (var aggregateMonth : aggregateMonthsList) {
            var aggregateStart = month.minusMonths(aggregateMonth);
            returns.put(aggregateMonth, mirrorDB.countReturnByMonth(aggregateStart, month));
        }
        var storno = new HashMap<Integer, Map<String, Map<YearMonth, Integer>>>();
        for (var aggregateMonth : aggregateMonthsList) {
            var aggregateStart = month.minusMonths(aggregateMonth);
            storno.put(aggregateMonth, mirrorDB.countStornoByMonth(aggregateStart, month));
        }
        int lineCount = 0;
        var rows = new ArrayList<List<Object>>();
        var stornoCountByVendorGroup = new int[vendorGroupNumber];
        var returnsCountByVendorGroup = new int[vendorGroupNumber];
        var orderCountByVendorGroup = new int[vendorGroupNumber];
        var totalOrders = 0;
        var totalStorno = 0;
        var totalReturns = 0;
        for (var product : products) {
            var i = 0;
            Statistics.Estimate returnsRate;
            Statistics.Estimate stornoRate;
            Statistics.Estimate refusedRate;
            boolean overflow;
            do {
                var aggregateMonth = aggregateMonthsList.get(i);
                var aggregateStart = month.minusMonths(aggregateMonth);
                var ordersLastNMonths = Statistics.sumOver(aggregateStart, month, ordersByMonth.get(aggregateMonth).get(product.pnk()));
                var returnsLastNMonths = Statistics.sumOver(aggregateStart, month, returns.get(aggregateMonth).get(product.pnk()));
                var stornoLastNMonths = Statistics.sumOver(aggregateStart, month, storno.get(aggregateMonth).get(product.pnk()));
                var refusedLastNMonths = stornoLastNMonths - returnsLastNMonths;
                var vendorGroup = product.vendorGroup();
                totalOrders += ordersLastNMonths;
                totalStorno += stornoLastNMonths;
                totalReturns += returnsLastNMonths;
                orderCountByVendorGroup[vendorGroup] = orderCountByVendorGroup[vendorGroup] + ordersLastNMonths;
                stornoCountByVendorGroup[vendorGroup] = stornoCountByVendorGroup[vendorGroup] + stornoLastNMonths;
                returnsCountByVendorGroup[vendorGroup] = returnsCountByVendorGroup[vendorGroup] + returnsLastNMonths;
                returnsRate = Statistics.estimateRateOrNull(returnsLastNMonths, ordersLastNMonths, confidenceLevel);
                stornoRate = Statistics.estimateRateOrNull(stornoLastNMonths, ordersLastNMonths, confidenceLevel);
                refusedRate = Statistics.estimateRateOrNull(refusedLastNMonths, ordersLastNMonths, confidenceLevel);
                var stornoOverflow = stornoRate != null && stornoRate.rate() > 0.25;
                var returnOverflow = returnsRate != null && returnsRate.rate() > 0.25;
                var refusedOverflow = refusedRate != null && refusedRate.rate() > 0.25;
                overflow = stornoOverflow || returnOverflow || refusedOverflow;
                i++;
            } while (i < aggregateMonthsList.size() && overflow);
            var swappedRate = replaceData.getOrDefault(product, null);
            lineCount++;
            var row = List.<Object>of(
                    lineCount,
                    product.name(),
                    nullToEmpty(vendors.get(product.vendor())),
                    nullToEmpty(product.pnk()),
                    nullToEmpty(product.category()),
                    product.retracted(),
                    toBigDecimalOrEmptyString(stornoRate),
                    toBigDecimalOrEmptyString(returnsRate),
                    toBigDecimalOrEmptyString(refusedRate),
                    swappedRate != null ? swappedRate : ""
            );
            rows.add(row);
        }

        int lastRow = firstDataRow + rows.size() - 1;
        sheet.updateRange("'%s'!%s%d:%s%d".formatted(overviewsSheetName, "A", firstDataRow, "J", lastRow), rows);
        var headerRows = new ArrayList<List<Object>>();
        for (var i = 0; i < orderCountByVendorGroup.length; i++) {
            var orders = (double) orderCountByVendorGroup[i];
            var stornoRate = stornoCountByVendorGroup[i] / orders;
            var returnsRate = returnsCountByVendorGroup[i] / orders;
            var refusedRate = (stornoCountByVendorGroup[i] - returnsCountByVendorGroup[i]) / orders;
            var row = List.<Object>of(
                    BigDecimal.valueOf(stornoRate),
                    BigDecimal.valueOf(returnsRate),
                    BigDecimal.valueOf(refusedRate)
            );
            headerRows.add(row);
        }
        var row = List.<Object>of(
                BigDecimal.valueOf((double) totalStorno / totalOrders),
                BigDecimal.valueOf((double) totalReturns / totalOrders),
                BigDecimal.valueOf((double) (totalStorno - totalReturns) / totalOrders)
        );
        headerRows.add(row);
        var firstHeaderRow = 3;
        sheet.updateRange("'%s'!%s%d:%s%d".formatted(overviewsSheetName, "G", firstHeaderRow, "I", firstHeaderRow + orderCountByVendorGroup.length), headerRows);
        sheet.formatPercentage(overviewsSheetName, 6, 10, 2, lastRow + 1);
    }

    private static Map<ProductTable.ProductInfo, BigDecimal> readReplacements(List<ProductTable.ProductInfo> products, SheetsAPI sheet) {
        var rows = sheet.getMultipleColumns(overviewsSheetName, "A", "B", "D", "J");
        Map<ProductTable.ProductInfo, BigDecimal> result = new HashMap<>();
        for (var row : rows) {
            var pnk = row.get(2).toString();
            if (pnk.isBlank()) {
                continue;
            }
            Object col3 = row.get(3);
            BigDecimal replacementRate;
            if (col3 instanceof BigDecimal) {
                replacementRate = (BigDecimal) col3;
            } else {
                continue;
            }
            var product = products.stream().filter(it -> it.pnk().equals(pnk)).findFirst();
            if (product.isEmpty()) {
                continue;
            }
            result.put(product.get(), replacementRate);
        }
        return result;
    }

    private static Double parseDouble(String s) {
        if (s == null || s.isBlank()) {
            return null;
        }
        var t = s.replace("%", "").replace(",", ".").trim();
        return Double.parseDouble(t);
    }

    private static Object toBigDecimalOrEmptyString(Statistics.Estimate estimate) {
        if (estimate == null) {
            return "";
        }
        return BigDecimal.valueOf(estimate.rate());
    }

    public static void updateSpreadsheets(EmagMirrorDB mirrorDB) throws SQLException {
        updateSpreadsheets(mirrorDB, () -> {});
    }

    public static void updateSpreadsheets(EmagMirrorDB mirrorDB, Runnable checkpoint) throws SQLException {
        checkpoint.run();
        var sheet = SheetsAPI.getSpreadSheetByName(defaultGoogleApp, spreadSheetName);
        if (sheet == null) {
            throw new RuntimeException("Could not find the spreadsheet %s.".formatted(spreadSheetName));
        }
        logger.log(INFO, "Updating spreadsheet %s with name %s".formatted(sheet.getSpreadSheetId(), sheet.getSpreadSheetName()));
        checkpoint.run();
        var vendors = mirrorDB.readVendorCompanies();
        checkpoint.run();
        var products = mirrorDB.readProducts().stream().sorted(ProductTable.ProductInfo.nameComparator).toList();
        var lastMonth = YearMonth.now();
        var stornoCounts = new ArrayList<Map<String, Integer>>();
        var returnCounts = new ArrayList<Map<String, Integer>>();
        var stornoRates = new ArrayList<Map<String, Double>>();
        var returnRates = new ArrayList<Map<String, Double>>();
        for (var month = YearMonth.of(2024, 1); !month.isAfter(lastMonth); month = month.plusMonths(1)) {
            checkpoint.run();
            Map<String, Integer> orderByPNK = mirrorDB.countOrdersByMonth(month);
            checkpoint.run();
            Map<String, Integer> stornoByPNK = mirrorDB.countStornoByMonth(month);
            checkpoint.run();
            Map<String, Integer> returnByPNK = mirrorDB.countReturnByMonth(month);
            stornoCounts.add(stornoByPNK);
            returnCounts.add(returnByPNK);
            stornoRates.add(computePercent(stornoByPNK, orderByPNK));
            returnRates.add(computePercent(returnByPNK, orderByPNK));
        }
        updateMonthlySheet(sheet, stornoSheetName, products, vendors, hasProductRetrasColumns, stornoCounts, checkpoint);
        updateMonthlySheet(sheet, returnsSheetName, products, vendors, withoutProductRetras, returnCounts, checkpoint);
        updateMonthlySheet(sheet, percentStornoSheetName, products, vendors, withoutProductRetras, stornoRates, checkpoint);
        updateMonthlySheet(sheet, percentReturnSheetName, products, vendors, withoutProductRetras, returnRates, checkpoint);
    }

    private static Map<String, Double> computePercent(Map<String, Integer> partByPNK, Map<String, Integer> totalByPNK) {
        var result = new HashMap<String, Double>();
        for (var entry : totalByPNK.entrySet()) {
            var pnk = entry.getKey();
            var total = entry.getValue();
            var part = (double) partByPNK.getOrDefault(pnk, 0);
            result.put(pnk, total == 0 ? 0.0 : part / total);
        }
        return result;
    }

    private static void updateMonthlySheet(SheetsAPI sheet, String sheetName, List<ProductTable.ProductInfo> products,
                                           Map<UUID, String> vendors, int productColumns,
                                           List<? extends Map<String, ?>> monthlyValues, Runnable checkpoint) {
        var rows = monthlySheetRows(products, vendors, productColumns, monthlyValues, checkpoint);
        var lastColumn = toColumnName(productColumns + monthlyValues.size());
        var lastRow = firstDataRow + rows.size() - 1;
        checkpoint.run();
        logger.log(INFO, "Updating monthly report on tab %s".formatted(sheetName));
        // Update identifiers and statistics together so a product reorder cannot mislabel old values.
        sheet.updateRange("'%s'!A%d:%s%d".formatted(sheetName, firstDataRow, lastColumn, lastRow), rows);
    }

    static List<List<Object>> monthlySheetRows(List<ProductTable.ProductInfo> products, Map<UUID, String> vendors,
                                               int productColumns, List<? extends Map<String, ?>> monthlyValues,
                                               Runnable checkpoint) {
        int lineCount = 0;
        var rows = new ArrayList<List<Object>>(products.size());
        for (var product : products) {
            checkpoint.run();
            lineCount++;
            List<Object> row = new ArrayList<>(productColumns + monthlyValues.size());
            row.add(lineCount);
            row.add(product.name());
            row.add(nullToEmpty(vendors.get(product.vendor())));
            row.add(nullToEmpty(product.pnk()));
            row.add(nullToEmpty(product.category()));
            if (productColumns > 5) {
                row.add(product.retracted());
            }
            for (var values : monthlyValues) {
                var value = values.get(product.pnk());
                row.add(value != null ? value : "");
            }
            rows.add(row);
        }
        return rows;
    }
}
