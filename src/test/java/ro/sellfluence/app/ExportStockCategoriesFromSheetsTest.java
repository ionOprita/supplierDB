package ro.sellfluence.app;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ro.sellfluence.db.StockCategoryReport;
import ro.sellfluence.db.StockCategoryReport.Source;
import ro.sellfluence.db.StockCategoryReport.TransportSettings;
import ro.sellfluence.googleapi.StockCategorySheetReader.Capture;
import ro.sellfluence.googleapi.StockCategorySheetReader.Tab;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ExportStockCategoriesFromSheetsTest {
    @TempDir Path temp;

    @Test
    void validatesBeforeReplacingAndBindsExistingOutputToItsWorkbook() throws Exception {
        var output = temp.resolve("categories.json");
        var shares = Map.of("2027-01", new BigDecimal("0.123456789"));
        var transport = new TransportSettings(3, 6, 12, 42, 90);
        var source = new Source(null, "2022-01", "2030-12", 5, new BigDecimal("0.5"), Map.of(), List.of(), shares, transport);
        var tab = new Tab(123, "Trimmers", 8, source);
        ExportStockCategoriesFromSheets.save(output, new Capture("S", "original", List.of(tab)));
        var good = Files.readString(output);
        var saved = ImportStockCategoriesFromSnapshot.readSnapshot(output).categories().getFirst();
        assertEquals("Trimmers", saved.title());
        assertEquals(shares, StockCategoryReport.parseSource(saved.sourceJson()).sheetMarketShare());
        assertEquals(transport, StockCategoryReport.parseSource(saved.sourceJson()).transportSettings());
        assertThrows(IllegalArgumentException.class, () ->
                ExportStockCategoriesFromSheets.save(output, new Capture("S", "original", List.of(tab, tab))));
        assertThrows(IllegalArgumentException.class, () ->
                ExportStockCategoriesFromSheets.save(output, new Capture("S", "different", List.of(tab))));
        assertEquals(good, Files.readString(output));
        try (var files = Files.list(temp)) { assertEquals(1, files.count()); }
    }
}
