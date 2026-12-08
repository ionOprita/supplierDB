package ro.sellfluence.app;

import org.junit.jupiter.api.Test;
import ro.sellfluence.apphelper.EmployeeSheetData;
import ro.sellfluence.db.ProductTable.ProductInfo;
import ro.sellfluence.googleapi.EmployeeTransferWorkbook;
import ro.sellfluence.googleapi.GoogleApiCancellation;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class UpdateEmployeeSheetsFromDBTest {
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 7);
    private static final LocalDate LAST_DATE = LocalDate.of(2026, 10, 27);
    private static final String PUZZLE = "DYFDVT2BM";

    @Test
    void sharesOneIdReadPerTabAndKeepsOrdersAssignedToDifferentTabs() throws Exception {
        var book = new EmployeeTransferWorkbook("Feedback");
        var shared = book.addTab("Seller's feedback");
        shared.orderIds.add("already present");
        shared.productKeys.add("P1");
        shared.orderIds.add("legacy");
        shared.productKeys.add("other PNK");
        var second = book.addTab("Puzzle");
        book.statistics.add(List.of("P1", BigDecimal.valueOf(LAST_DATE.toEpochDay() + 25569)));
        var products = List.of(product("P1", "Feedback", "Seller's feedback"),
                product("P2", "Feedback", "Seller's feedback"), product(PUZZLE, "Feedback", "Puzzle"));
        var resolverCalls = new AtomicInteger();
        UpdateEmployeeSheetsFromDB.transfer(products, name -> {
            assertEquals("Feedback", name);
            resolverCalls.incrementAndGet();
            return book;
        }, (pnk, start, end) -> {
            assertEquals(("P1".equals(pnk) ? LAST_DATE : TODAY.minusMonths(1)).atStartOfDay(), start);
            assertEquals(TODAY.minusDays(6).atStartOfDay(), end);
            return switch (pnk) {
                case "P1" -> List.of(order(pnk, "already present", 10), order(pnk, "new", 11));
                case "P2" -> List.of(order(pnk, "another", 12));
                case PUZZLE -> List.of(order(pnk, "already present", 13));
                default -> throw new AssertionError(pnk);
            };
        }, TODAY);

        assertEquals(1, resolverCalls.get());
        assertEquals(1, book.statisticsReads);
        assertEquals(1, shared.orderIdReads);
        assertEquals(1, second.orderIdReads);
        assertEquals(List.of("new", "another"), ids(shared));
        assertEquals(List.of("already present"), ids(second));
    }

    @Test
    void startsAtRowFiveWithSparseHeadersAndSkipsIneligibleOrders() {
        var book = new EmployeeTransferWorkbook("Feedback");
        var tab = book.addTab("Puzzle");
        tab.orderIds.clear();
        tab.orderIds.add("Employee report");
        var sameLine = order(PUZZLE, "eligible", 20);
        var eligibleAndExcluded = List.of(sameLine, sameLine,
                order(PUZZLE, "zero", 20, 0, null), order(PUZZLE, "excluded city", 20, 1, "Brasov"));
        UpdateEmployeeSheetsFromDB.transfer(List.of(product(PUZZLE, "Feedback", "Puzzle")), _ -> book,
                (_, _, _) -> eligibleAndExcluded, TODAY);

        assertEquals(List.of("Employee report", "", "", "", "eligible"), tab.orderIds);
    }

    @Test
    void anAlreadyPresentOrderCannotAuthorizeAMismatchedProductForAppend() {
        var book = new EmployeeTransferWorkbook("Feedback");
        var tab = book.addTab("Shared");
        tab.orderIds.add("old order");
        tab.productKeys.add("P1");
        var products = List.of(product("P1", "Feedback", "Shared"), product("P2", "Feedback", "Shared"));
        assertThrows(IllegalStateException.class, () -> UpdateEmployeeSheetsFromDB.transfer(products,
                _ -> book, (pnk, _, _) -> List.of(order(pnk, pnk.equals("P1") ? "old order" : "new order", 7)), TODAY));
        assertTrue(tab.appended.isEmpty());
    }

    @Test
    void reportsFailuresAfterHealthyTabsAndWorkbooksHaveBeenWritten() {
        var brokenBook = new EmployeeTransferWorkbook("Unavailable statistics");
        brokenBook.failStatistics = true;
        var book = new EmployeeTransferWorkbook("Feedback");
        var brokenA = book.addTab("Cannot read IDs");
        brokenA.failedColumn = "A";
        var blank = book.addTab("No headers");
        blank.orderIds.clear();
        blank.orderIds.add(" ");
        var brokenG = book.addTab("Cannot validate PNK");
        brokenG.failedColumn = "G";
        var disjoint = book.addTab("Wrong destination");
        disjoint.productKeys.add("unrelated");
        var brokenWrite = book.addTab("Cannot write");
        brokenWrite.failWriteAttempt = 1;
        var healthy = book.addTab("Healthy");
        var otherBook = new EmployeeTransferWorkbook("Other");
        var other = otherBook.addTab("Healthy");
        var books = Map.of("Unavailable statistics", brokenBook, "Feedback", book, "Other", otherBook);
        var products = List.of(
                product("P1", "Missing workbook", "Tab"), product("P2", "Unavailable statistics", "Tab"),
                product("P3", "Feedback", "Cannot read IDs"), product("P4", "Feedback", "No headers"),
                product("P5", "Feedback", "Cannot validate PNK"), product("P6", "Feedback", "Wrong destination"),
                product("P7", "Feedback", "Cannot write"), product("P8", "Feedback", "Healthy"),
                product("P9", "Other", "Healthy"), product("P10", "Feedback", "DB error"));

        var failure = assertThrows(RuntimeException.class, () -> UpdateEmployeeSheetsFromDB.transfer(
                products, books::get, (pnk, _, _) -> {
                    if ("P10".equals(pnk)) throw new SQLException("private test detail", "08006");
                    return List.of(order(pnk, "order for " + pnk, 20));
                }, TODAY));
        String report = failure.getMessage();
        for (String location : List.of("Missing workbook", "Unavailable statistics", "Cannot read IDs",
                "No headers", "Cannot validate PNK", "Wrong destination", "Cannot write", "DB error")) {
            assertTrue(report.contains(location), report);
        }
        assertTrue(report.lines().anyMatch(line -> line.contains("Feedback / Cannot read IDs")
                && line.contains("read column A") && line.contains("SocketTimeoutException")), report);
        assertTrue(report.contains("SQLState 08006"), report);
        assertFalse(report.contains("private test detail"));
        for (var tab : List.of(brokenA, blank, brokenG, disjoint, brokenWrite)) assertTrue(tab.appended.isEmpty());
        assertEquals(List.of("order for P8"), ids(healthy));
        assertEquals(List.of("order for P9"), ids(other));
    }

    @Test
    void resumesAfterFailedChunkKeepingBothPuzzleMatLinesTogether() throws Exception {
        var book = new EmployeeTransferWorkbook("Feedback");
        var tab = book.addTab("Puzzle");
        tab.failWriteAttempt = 2;
        var products = List.of(product(PUZZLE, "Feedback", "Puzzle"));
        var orders = new ArrayList<EmployeeSheetData>();
        for (int i = 0; i < 49; i++) orders.add(order(PUZZLE, "order-" + i, i));
        orders.add(order(PUZZLE, "two prices", 50));
        orders.add(order(PUZZLE, "two prices", 51));
        orders.add(order(PUZZLE, "last", 52));
        Collections.reverse(orders);
        UpdateEmployeeSheetsFromDB.OrderReader readOrders = (_, _, _) -> orders;

        assertThrows(RuntimeException.class, () -> UpdateEmployeeSheetsFromDB.transfer(products, _ -> book, readOrders, TODAY));
        assertEquals(49, tab.appended.size());
        assertFalse(ids(tab).contains("two prices"));

        UpdateEmployeeSheetsFromDB.transfer(products, _ -> book, readOrders, TODAY);
        assertEquals(52, tab.appended.size());
        var puzzlePrices = tab.appended.stream().filter(row -> "two prices".equals(row.getFirst()))
                .map(row -> (String) row.get(2)).sorted().toList();
        assertEquals(List.of("50.00", "51.00"), puzzlePrices);
        assertEquals("last", ids(tab).getLast());
        int writes = tab.writeAttempts;
        UpdateEmployeeSheetsFromDB.transfer(products, _ -> book, readOrders, TODAY);
        assertEquals(writes, tab.writeAttempts);
        assertEquals(3, tab.orderIdReads);
    }

    @Test
    void stopsBetweenChunksAndResumesWithoutDuplicatingNumericOrderIds() {
        var book = new EmployeeTransferWorkbook("Feedback");
        var tab = book.addTab("Puzzle");
        tab.storeNumericOrderIds = true;
        var products = List.of(product(PUZZLE, "Feedback", "Puzzle"));
        var orders = IntStream.range(0, 51)
                .mapToObj(i -> order(PUZZLE, Integer.toString(100_000_000 + i), i)).toList();
        UpdateEmployeeSheetsFromDB.OrderReader readOrders = (_, _, _) -> orders;
        var stopped = new CancellationException("Stop requested after the first write");

        var failure = assertThrows(CancellationException.class, () -> transferUntilStopped(
                products, book, readOrders, () -> {
                    if (tab.writeAttempts == 1) throw stopped;
                }));

        assertSame(stopped, failure);
        assertEquals(50, tab.appended.size());

        UpdateEmployeeSheetsFromDB.transfer(products, _ -> book, readOrders, TODAY);

        assertEquals(orders.stream().map(EmployeeSheetData::orderId).toList(), ids(tab));
        assertEquals(2, tab.writeAttempts);
    }

    @Test
    void completesMixedPnkTabBeforeStoppingWhenRetryWouldRejectRemainingProducts() {
        var book = new EmployeeTransferWorkbook("Feedback");
        var tab = book.addTab("Shared");
        var laterTab = book.addTab("Later");
        var products = List.of(product("P1", "Feedback", "Shared"), product("P2", "Feedback", "Shared"),
                product("P3", "Feedback", "Later"));
        var firstOrders = IntStream.range(0, 50).mapToObj(i -> order("P1", "first " + i, i)).toList();
        UpdateEmployeeSheetsFromDB.OrderReader readOrders = (pnk, _, _) -> switch (pnk) {
            case "P1" -> firstOrders;
            case "P2" -> List.of(order("P2", "second", 51));
            default -> List.of(order("P3", "later", 52));
        };
        var stopped = new CancellationException("Stop requested after the first write");

        var failure = assertThrows(CancellationException.class, () -> transferUntilStopped(
                products, book, readOrders, () -> {
                    if (tab.writeAttempts > 0) throw stopped;
                }));

        assertSame(stopped, failure);
        assertEquals(51, tab.appended.size());
        assertEquals("second", ids(tab).getLast());
        assertTrue(laterTab.appended.isEmpty());

        UpdateEmployeeSheetsFromDB.transfer(products, _ -> book, readOrders, TODAY);

        assertEquals(2, tab.writeAttempts);
        assertEquals(List.of("later"), ids(laterTab));
    }

    private static void transferUntilStopped(List<ProductInfo> products, EmployeeTransferWorkbook book,
                                              UpdateEmployeeSheetsFromDB.OrderReader orders, Runnable checkpoint) {
        GoogleApiCancellation.callWithCheckpoint(checkpoint, () -> {
            UpdateEmployeeSheetsFromDB.transfer(products, _ -> book, orders, TODAY, checkpoint);
            return null;
        });
    }

    private static ProductInfo product(String pnk, String book, String tab) {
        return new ProductInfo(pnk, "SKU-" + pnk, pnk, null, true, false, null, null, book, tab);
    }

    private static EmployeeSheetData order(String pnk, String id, int price) {
        return order(pnk, id, price, 1, null);
    }

    private static EmployeeSheetData order(String pnk, String id, int price, int quantity, String city) {
        return new EmployeeSheetData(id, "vendor", quantity, BigDecimal.valueOf(price), false,
                TODAY.minusDays(15).atStartOfDay().plusMinutes(price), "product", pnk,
                null, null, null, null, null, city, null, null, null, "locker", false);
    }

    private static List<String> ids(EmployeeTransferWorkbook.Tab tab) {
        return tab.appended.stream().map(row -> (String) row.getFirst()).toList();
    }
}
