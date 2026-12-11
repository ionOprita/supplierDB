package ro.sellfluence.apphelper;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class MarketStatisticsParserTest {
    @Test
    void legacySeparatesObservedZeroFromEmptySumAndChecksRollups() {
        var rows = legacy();
        put(rows, 6, 10, "-\u2007\u2007"); // Accounting placeholder in older exports.
        var tab = MarketStatisticsParser.parse("Statistici RO", rows);
        assertEquals("RO", tab.country());
        assertEquals(List.of(new MarketStatisticsParser.Product("ABC", "Covor", "url", 6)), tab.products());
        assertEquals(List.of(
                new MarketStatisticsParser.Period("ABC", "MONTH", LocalDate.of(2022, 1, 1), 2, "H6"),
                new MarketStatisticsParser.Period("ABC", "MONTH", LocalDate.of(2022, 2, 1), 0, "I6"),
                new MarketStatisticsParser.Period(null, "MONTH", LocalDate.of(2022, 1, 1), 2, "H2"),
                new MarketStatisticsParser.Period(null, "MONTH", LocalDate.of(2022, 2, 1), 0, "I2")
        ), tab.periods());
        assertEquals(List.of("Rollup at K6 is 3; monthly units sum to 2"), tab.warnings());
        var covered = MarketStatisticsParser.parse("Statistici RO", rows, Set.of(YearMonth.of(2022, 3)));
        assertTrue(covered.periods().contains(new MarketStatisticsParser.Period(null, "MONTH",
                LocalDate.of(2022, 3, 1), 0, "J2")));
    }

    @Test
    void newerYearlyBlocksKeepProductMetricsSeparateFromMonthlyQuantities() {
        var rows = new ArrayList<List<Object>>();
        for (int i = 0; i < 7; i++) rows.add(new ArrayList<>());
        put(rows, 1, 1, 1);
        put(rows, 2, 2, "Hungary");
        put(rows, 3, 9, "Tot. sales / M.");
        put(rows, 6, 2, "Link"); put(rows, 6, 3, "Nume produs"); put(rows, 6, 4, "PNK");
        put(rows, 6, 5, "Pret"); put(rows, 6, 6, "Unit. / Order"); put(rows, 6, 7, "GMW / Month");
        put(rows, 7, 5, new BigDecimal("109.99")); put(rows, 7, 6, 0.93);
        put(rows, 7, 7, new BigDecimal("148.96375"));
        var names = List.of("Jan","Feb","Mar","Apr","May","Jun","Jul","Aug","Sep","Oct","Nov","Dec");
        for (int m = 0; m < 12; m++) {
            put(rows, 3, 10 + m, 1); put(rows, 5, 10 + m, names.get(m));
            put(rows, 6, 10 + m, 2025.0); put(rows, 7, 10 + m, 1);
        }
        for (int q = 0; q < 4; q++) {
            put(rows, 3, 22 + q, "Q" + (q + 1) + "/Tot.");
            put(rows, 4, 22 + q, 0.25);
            put(rows, 5, 22 + q, "Q" + (q + 1) + " Sales");
            put(rows, 6, 22 + q, 3); put(rows, 7, 22 + q, 3);
        }
        put(rows, 3, 26, "Total Sales"); put(rows, 6, 26, 12); put(rows, 7, 26, 11);
        put(rows, 3, 27, "Average Sales / M."); put(rows, 6, 27, 1.0); put(rows, 7, 27, 1.0);
        put(rows, 5, 28, "Jan"); put(rows, 6, 28, 2026); put(rows, 3, 28, 0);
        put(rows, 7, 3, "Generator"); put(rows, 7, 4, "ABC");
        var tab = MarketStatisticsParser.parse("Statistici HU", rows);
        assertEquals("HU", tab.country());
        assertEquals(new MarketStatisticsParser.Product("ABC", "Generator", "", 7,
                new BigDecimal("109.99"), new BigDecimal("0.93"), new BigDecimal("148.96375")),
                tab.products().getFirst());
        assertEquals(24, tab.periods().size());
        assertTrue(tab.periods().stream().allMatch(p -> p.start().getYear() == 2025 && p.grain().equals("MONTH")));
        assertEquals(List.of("Rollup at Z7 is 11; monthly units sum to 12"), tab.warnings());
    }

    @Test
    void matchesMetricHeadersByNameAndKeepsMissingValuesDistinctFromZero() {
        var rows = legacy();
        put(rows, 5, 4, "GMV\u00a0/ Month"); put(rows, 5, 5, "Preț");
        put(rows, 5, 6, "Unit. / Order");
        put(rows, 6, 4, 0); put(rows, 6, 5, "#REF!");
        var product = MarketStatisticsParser.parse("Statistici RO", rows).products().getFirst();
        assertEquals(BigDecimal.ZERO, product.monthlyGmv());
        assertNull(product.averagePrice());
        assertNull(product.unitsPerOrder());
    }

    @Test
    void deduplicatesAtPnkMonthAndRetainsUnambiguousValuesAndPublishedTotal() {
        var rows = legacy();
        rows.add(new ArrayList<>(Arrays.asList("url", "Covor", " abc ", null, null, null, null, 2, 3, 4)));
        put(rows, 2, 8, 7); put(rows, 2, 10, null);
        var tab = MarketStatisticsParser.parse("Statistici BG", rows);
        assertEquals(1, tab.products().size());
        assertEquals(1, tab.periods().stream().filter(p -> "ABC".equals(p.pnk()) && p.start().getMonthValue() == 1).count());
        assertTrue(tab.periods().contains(new MarketStatisticsParser.Period("ABC","MONTH",LocalDate.of(2022,3,1),4,"J7")));
        assertFalse(tab.periods().stream().anyMatch(p -> "ABC".equals(p.pnk()) && p.start().getMonthValue() == 2));
        assertTrue(tab.periods().contains(new MarketStatisticsParser.Period(null,"MONTH",LocalDate.of(2022,1,1),7,"H2")));
        assertFalse(tab.periods().stream().anyMatch(p -> p.pnk() == null && p.start().getMonthValue() == 3));
        assertTrue(tab.warnings().stream().anyMatch(w -> w.contains("Duplicate PNK ABC")));
        assertTrue(tab.warnings().stream().anyMatch(w -> w.contains("I6 and I7")));
        assertTrue(tab.warnings().stream().anyMatch(w -> w.contains("H2 reports 7")));
    }

    @Test
    void rejectsAmbiguousHeadersAndDoesNotConvertInvalidQuantitiesToZero() {
        assertTrue(MarketStatisticsParser.country("Statistici.1 RO").isEmpty());
        assertTrue(MarketStatisticsParser.country("Stats. pt. Stoc").isEmpty());
        var rows = legacy();
        put(rows, 6, 8, 1.2); put(rows, 6, 9, "0"); put(rows, 6, 10, "#REF!");
        var tab = MarketStatisticsParser.parse("Statistici RO", rows);
        assertFalse(tab.periods().stream().anyMatch(p -> "ABC".equals(p.pnk())));
        assertTrue(tab.warnings().containsAll(List.of("Invalid units at H6","Invalid units at I6","Invalid units at J6")));
        put(rows, 4, 9, "Jan");
        assertThrows(IllegalArgumentException.class, () -> MarketStatisticsParser.parse("Statistici RO", rows));
    }

    @Test
    void retainsSignedOrderQuantityAndReconcilesRollups() {
        var rows = legacy();
        put(rows, 6, 8, -1); put(rows, 2, 8, -1); put(rows, 6, 11, -1);
        var tab = MarketStatisticsParser.parse("Statistici RO", rows);
        assertTrue(tab.warnings().isEmpty());
        assertEquals(2, tab.periods().stream().filter(p -> p.start().getMonthValue() == 1 && p.units() == -1).count());
    }

    @Test
    void retainsIdentifiedProductsWithoutOptionalNamesOrLinks() {
        var rows = legacy();
        put(rows, 5, 1, null); put(rows, 5, 2, null);
        var tab = MarketStatisticsParser.parse("Statistici RO", rows);
        assertEquals(new MarketStatisticsParser.Product("ABC", "", "", 6), tab.products().getFirst());
        assertTrue(tab.periods().stream().anyMatch(p -> "ABC".equals(p.pnk()) && p.units() == 2));
    }

    private static ArrayList<List<Object>> legacy() {
        var rows = new ArrayList<List<Object>>();
        for (int i = 0; i < 6; i++) rows.add(new ArrayList<>());
        put(rows, 1, 2, "An"); put(rows, 2, 2, "Total vanzari/ luna"); put(rows, 3, 2, "Diferenta vanzari");
        put(rows, 4, 8, "Jan"); put(rows, 4, 9, "Feb"); put(rows, 4, 10, "Mar"); put(rows, 4, 11, "Q1 2022");
        put(rows, 5, 1, "Link"); put(rows, 5, 2, "Nume produs"); put(rows, 5, 3, "PNK");
        put(rows, 5, 8, 2022); put(rows, 5, 9, 2022); put(rows, 5, 10, "2022");
        put(rows, 2, 8, 2); put(rows, 2, 9, 0); put(rows, 2, 10, 0);
        put(rows, 6, 1, "url"); put(rows, 6, 2, "Covor"); put(rows, 6, 3, "ABC");
        put(rows, 6, 8, 2); put(rows, 6, 9, 0); put(rows, 6, 11, 3);
        return rows;
    }

    private static void put(List<List<Object>> rows, int row, int col, Object value) {
        var cells = rows.get(row - 1);
        while (cells.size() < col) cells.add(null);
        cells.set(col - 1, value);
    }
}
