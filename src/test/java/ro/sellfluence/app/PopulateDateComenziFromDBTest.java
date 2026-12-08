package ro.sellfluence.app;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static ro.sellfluence.sheetSupport.Conversions.booleanToFBE;

class PopulateDateComenziFromDBTest {
    @Test
    void retrySkipsWrittenOrderLinesAndKeepsASecondProductFromTheSameOrder() {
        var renamedProduct = orderLine("640000000000", "PNK-1", "Current product name");
        var legacyProduct = orderLine("3210", "PNK-LEGACY", "Legacy product");
        var secondProduct = orderLine("640000000000", "PNK-2", "Another product");
        var databaseRows = List.of(renamedProduct, legacyProduct, secondProduct);

        var workbookRows = new ArrayList<List<Object>>();
        workbookRows.addAll(List.of(List.of(), List.of(), List.of()));
        workbookRows.add(sheetLine(new BigDecimal("6.4E+11"), "PNK-1", "Old product name"));
        workbookRows.add(sheetLine(new BigDecimal("3210.000"), "", "Legacy product"));

        assertEquals(List.of(secondProduct), PopulateDateComenziFromDB.filterOutExisting(databaseRows, workbookRows));

        workbookRows.add(sheetLine(6.4E11, "PNK-2", "Another product"));

        assertEquals(List.of(), PopulateDateComenziFromDB.filterOutExisting(databaseRows, workbookRows));
    }

    private static List<List<Object>> orderLine(String orderId, String pnk, String productName) {
        return List.of(
                List.of("2026-12-01T10:00:00", orderId, "Finalizata", "SKU-" + pnk, pnk, productName),
                List.of("Sellfluence SRL", booleanToFBE(false)),
                List.of(false, false, false, false),
                List.of("")
        );
    }

    private static List<Object> sheetLine(Number orderId, String pnk, String productName) {
        return List.of("2026-12-01", orderId, pnk, productName, "", "Sellfluence SRL");
    }
}
