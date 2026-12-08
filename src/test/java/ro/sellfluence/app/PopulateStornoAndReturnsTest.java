package ro.sellfluence.app;

import org.junit.jupiter.api.Test;
import ro.sellfluence.db.ProductTable.ProductInfo;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

class PopulateStornoAndReturnsTest {
    @Test
    void alignsEachProductsMonthlyValuesWithItsIdentifiersInBothTabLayouts() {
        var vendor = UUID.randomUUID();
        var products = List.of(
                new ProductInfo("B", "code-b", "Product B", vendor, true, false,
                        "Category", null, null, null),
                new ProductInfo("A", "code-a", "Product A", vendor, false, true,
                        null, null, null, null)
        );
        var vendors = Map.of(vendor, "Vendor");

        var countRows = PopulateStornoAndReturns.monthlySheetRows(products, vendors, 6,
                List.of(Map.of("A", 4), Map.of("A", 5, "B", 2)), () -> {});
        assertEquals(List.of(
                List.of(1, "Product B", "Vendor", "B", "Category", false, "", 2),
                List.of(2, "Product A", "Vendor", "A", "", true, 4, 5)
        ), countRows);

        var percentRows = PopulateStornoAndReturns.monthlySheetRows(products, vendors, 5,
                List.of(Map.of("A", 0.123456789), Map.of("B", 0.5)), () -> {});
        assertEquals(List.of(
                List.of(1, "Product B", "Vendor", "B", "Category", "", 0.5),
                List.of(2, "Product A", "Vendor", "A", "", 0.123456789, "")
        ), percentRows);
    }
}
