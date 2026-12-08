package ro.sellfluence.app;

import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import ro.sellfluence.apphelper.Vendor;
import ro.sellfluence.db.EmagMirrorDB;
import ro.sellfluence.db.ProductTable.ProductInfo;
import ro.sellfluence.googleapi.SheetsAPI;
import ro.sellfluence.support.Arguments;
import ro.sellfluence.support.Logs;

import java.io.IOException;
import java.math.BigDecimal;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.logging.Logger;
import java.util.stream.Collectors;

import static java.util.logging.Level.INFO;
import static java.util.logging.Level.WARNING;
import static ro.sellfluence.apphelper.Defaults.databaseOptionName;
import static ro.sellfluence.apphelper.Defaults.defaultDatabase;
import static ro.sellfluence.apphelper.Defaults.defaultGoogleApp;
import static ro.sellfluence.sheetSupport.Conversions.isEMAGFbe;
import static ro.sellfluence.support.UsefulMethods.findColumnMatchingMonth;

/**
 * Read orders from our database mirror and put them in a sheet.
 */
@NullMarked
public class PopulateDateComenziFromDB {

    private static final Logger logger = Logs.getConsoleLogger("PopulateDateComenziFromDB", INFO);

    private final int year;

    public PopulateDateComenziFromDB(int year) {
        this.year = year;
    }

    public String spreadSheetName(String vendorGroup) {
        return vendorGroup + ". Date comenzi - " + this.year;
    }

    /**
     * Target sheet for the orders.
     */
    private static final String dateSheetName = "Date";

    /**
     * Target sheet for the GMVs.
     */
    private static final String gmvSheetName = "T. GMV/M.";

    public void updateSpreadsheets(EmagMirrorDB mirrorDB) throws SQLException {
        updateSpreadsheets(mirrorDB, () -> {});
    }

    public void updateSpreadsheets(EmagMirrorDB mirrorDB, Runnable checkpoint) throws SQLException {
        checkpoint.run();
        logger.log(INFO, "Read from the database.");
        var allOrderLines = mirrorDB.readForSheet(year);
        for (String vendorGroup : List.of("Z", "J", "S", "K")) {
            checkpoint.run();
            String spreadSheetName = spreadSheetName(vendorGroup);
            var sheet = SheetsAPI.getSpreadSheetByName(defaultGoogleApp, spreadSheetName);
            if (sheet == null) {
                throw new RuntimeException("Could not find the spreadsheet %s.".formatted(spreadSheetName));
            }
            logger.log(INFO, "--- Update GMVs --------------------------");
            updateGMVs(mirrorDB, sheet, vendorGroup, checkpoint);
            logger.log(INFO, "--- Update orders ------------------------");
            var rows = allOrderLines.stream().filter(row -> {
                checkpoint.run();
                List<Object> firstBlock = row.getFirst();
                Object o = firstBlock.get(5);
                if (o==null) {
                    logger.severe("Missing model in order %s for PNK %s date %s.".formatted(firstBlock.get(1), firstBlock.get(4), firstBlock.get(0)));
                }
                return o.toString().startsWith(vendorGroup);
            }).toList();
            updateOrders(rows, sheet, checkpoint);
        }
    }

    /**
     * Transfer the GMV values from the database to the spreadsheet.
     *
     * @param mirrorDB    source database.
     * @param sheet       target sheet.
     * @param vendorGroup letter identifying the vendors to include.
     * @throws SQLException if something goes wrong.
     */
    private void updateGMVs(EmagMirrorDB mirrorDB, SheetsAPI sheet, String vendorGroup, Runnable checkpoint)
            throws SQLException {
        var month = YearMonth.from(LocalDate.now());
        while (month.getYear() == year) {
            checkpoint.run();
            updateGMVForMonth(mirrorDB, sheet, month, vendorGroup, checkpoint);
            month = month.minusMonths(1);
        }
    }

    /**
     * Read for the specific month the data from the gmv table and update the spreadsheet.
     *
     * @param mirrorDB    database.
     * @param sheet       sheet to update.
     * @param month       month to transfer.
     * @param vendorGroup letter identifying the vendors to include.
     * @throws SQLException on database errors.
     */
    private static void updateGMVForMonth(EmagMirrorDB mirrorDB, SheetsAPI sheet, YearMonth month, String vendorGroup,
                                          Runnable checkpoint) throws SQLException {
        logger.log(INFO, "Transfer %s from the database to the sheet.".formatted(month));
        var gmvsByProduct = mirrorDB.readGMVByMonth(month);
        checkpoint.run();
        var products = mirrorDB.readProducts().stream()
                .filter(productInfo -> productInfo.name().startsWith(vendorGroup))
                .collect(Collectors.groupingBy(ProductInfo::name));
        checkpoint.run();
        var productsInSheet = sheet.getColumn(gmvSheetName, "B").stream().toList();
        checkpoint.run();
        var monthsInSheet = sheet.getRowAsDates(gmvSheetName, 2).stream().toList();
        var columnIdentifier = findColumnMatchingMonth(monthsInSheet, month);
        Integer startRow = null;
        var rowNumber = 0;
        var gmvColumn = new ArrayList<BigDecimal>();
        for (String productName : productsInSheet) {
            rowNumber++;
            var productInfos = products.get(productName);
            ProductInfo productInfo;
            if (productInfos != null && productInfos.size() > 1) {
                throw new RuntimeException("More than one product matches " + productName + ". I cannot properly associate it with either of " + productInfos);
            }
            if (productInfos == null || productInfos.isEmpty()) {
                logger.log(WARNING, "No entry found for the product " + productName + ". Until you update the table, no GMV is computed for this product.");
                gmvColumn.add(BigDecimal.ZERO);
            } else {
                productInfo = productInfos.getFirst();

                // Detect the first row with a valid product.
                if (startRow == null && productInfo != null) {
                    startRow = rowNumber;
                }
                var gmv = gmvsByProduct.remove(productName);
                var retracted = productInfo != null && productInfo.retracted();
                var continueToSell = productInfo != null && productInfo.continueToSell();
                if (continueToSell && retracted) {
                    logger.log(
                            WARNING,
                            "Product %s (%s) has both 'continue to sell' and 'retracted' set, which doesn't make sense. Dropping retracted."
                                    .formatted(productName, productInfo.pnk())
                    );
                    retracted = false;
                }
                if (gmv == null) {
                    if (!retracted) {
                        logger.log(continueToSell ? WARNING : INFO, "No GMV for the product %s and the month %s.".formatted(productName, month));
                    }
                }
                if (startRow != null) {
                    gmvColumn.add(gmv != null ? gmv : BigDecimal.ZERO);
                }
            }
        }
        if (startRow != null) {
            checkpoint.run();
            sheet.updateSheetColumnFromRow(gmvSheetName, columnIdentifier, startRow, gmvColumn);
        } else {
            logger.log(WARNING, "Could not add GMV because no products are found in the sheet.");
        }
        if (!gmvsByProduct.isEmpty()) {
            logger.log(WARNING, "Could not add products %s because lines for them are missing in the sheet.".formatted(gmvsByProduct.keySet()));
        }
    }

    /**
     * Transfer new orders from the database to the spreadsheet.
     *
     * @param rows  order rows.
     * @param sheet target sheet.
     */
    private void updateOrders(List<List<List<Object>>> rows, SheetsAPI sheet, Runnable checkpoint) {
        checkpoint.run();
        var spreadSheetId = sheet.getSpreadSheetId();
        logger.log(INFO, "Read from the spreadsheet.");
        List<List<Object>> sheetData = sheet.getMultipleColumns(dateSheetName, "A", "B", "E", "F", "X", "Y");
        logger.log(INFO, "Filter out the orders that are already in the spreadsheet.");
        rows = filterOutExisting(rows, sheetData);
        if (rows.isEmpty()) {
            logger.log(INFO, "No new orders were found.");
        } else {
            checkpoint.run();
            logger.log(INFO, "Adding %d new orders to the sheet.".formatted(rows.size()));
            var lastRowNumber = sheetData.size();
            var nextRow = lastRowNumber + 1;
            var lastRow = lastRowNumber + rows.size();
            logger.log(INFO, "Now fixing cell format");
            sheet.formatDate(spreadSheetId, 0, 1, lastRowNumber, lastRow);
            sheet.formatAsCheckboxes(spreadSheetId, 27, 31, lastRowNumber, lastRow);
            logger.log(INFO, "Now adding the rows");
            sheet.updateRanges(rows, "%s!A%d".formatted(dateSheetName, nextRow), "%s!Y%d".formatted(dateSheetName, nextRow), "%s!AB%d".formatted(dateSheetName, nextRow), "%s!AG%d".formatted(dateSheetName, nextRow));
        }
    }

    /**
     * Check with what we already have in the database and reduce the entries retrieved from the database to
     * a shorter list, which does not include orders already in the spreadsheet.
     *
     * @param groupedRowsFromDB input from the database.
     * @param sheetData         orders from the spreadsheet.
     * @return the reduced list without the orders already found in the spreadsheet.
     */
    static List<List<List<Object>>> filterOutExisting(List<List<List<Object>>> groupedRowsFromDB,
                                                        List<List<Object>> sheetData) {
        var writtenNames = new HashSet<OrderLine>();
        var writtenPnks = new HashSet<OrderLine>();
        sheetData.stream().skip(3).forEach(row -> {
            var orderId = cellText(row.get(1));
            var pnkCell = row.get(2);
            var pnk = cellText(pnkCell);
            // getMultipleColumns pads cells beyond the end of a column with numeric zero.
            if (!pnk.isBlank() && !(pnkCell instanceof Number && pnk.equals("0"))) {
                writtenPnks.add(new OrderLine(orderId, pnk));
            }
            writtenNames.add(new OrderLine(orderId, cellText(row.get(3))));
        });
        return groupedRowsFromDB.stream()
                .filter(groupedRow -> {
                    var cells = groupedRow.getFirst();
                    var orderId = cellText(cells.get(1));
                    var vendor = Vendor.fromSheet((String) groupedRow.get(1).get(0),
                            isEMAGFbe((String) groupedRow.get(1).get(1)));
                    var pnk = cellText(cells.get(4));
                    var productName = cellText(cells.get(5));
                    if (productName.isBlank()) {
                        throw new RuntimeException("Could not find the product name for order %s (%s)."
                                .formatted(orderId, vendor.name()));
                    }
                    // A previously exported line keeps its identity if the product is renamed.
                    return !writtenPnks.contains(new OrderLine(orderId, pnk))
                            && !writtenNames.contains(new OrderLine(orderId, productName));
                }).toList();
    }

    private static String cellText(@Nullable Object value) {
        return switch (value) {
            case null -> "";
            case Number number -> new BigDecimal(number.toString()).stripTrailingZeros().toPlainString();
            default -> value.toString();
        };
    }

    private record OrderLine(String orderId, String product) {
    }

    static void main(String[] args) throws SQLException, IOException {
        var arguments = new Arguments(args);
        var mirrorDB = EmagMirrorDB.getEmagMirrorDB(arguments.getOption(databaseOptionName, defaultDatabase));
        (new PopulateDateComenziFromDB(2026)).updateSpreadsheets(mirrorDB);
    }
}
