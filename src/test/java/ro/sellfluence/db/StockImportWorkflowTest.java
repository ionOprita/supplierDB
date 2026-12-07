package ro.sellfluence.db;

import org.junit.jupiter.api.Test;
import ro.sellfluence.db.StockImport.Document;
import ro.sellfluence.db.StockImport.Line;
import ro.sellfluence.db.StockImport.MissingField;
import ro.sellfluence.db.StockImport.Workflow;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class StockImportWorkflowTest {
    private static final Line PRODUCT = new Line(null, "Mostră", null, BigDecimal.ONE, BigDecimal.TEN,
            null, null, null, BigDecimal.ZERO);

    static Document received(String reference) {
        return new Document(null, 0, Map.of("reference", reference, "sellingCompany", "Firm S",
                "orderDate", "2026-03-01", "status", "Livrat", "arrivalDate", "2026-03-05", "nir", "NIR-4",
                "purchaseRate", "5", "freightRon", "0", "vatRate", "0.21"), List.of(PRODUCT), null, null, null);
    }

    private static List<String> fields(Workflow workflow) {
        return workflow.missing().stream().map(MissingField::field).toList();
    }

    @Test
    void showsFieldsDueAtTheCurrentStageAndRequiresManualConfirmation() {
        var empty = StockImportCosts.calculate(new Document(null,0,null,null,null,null,null)).workflow();
        assertEquals("incomplete", empty.state());
        assertEquals(List.of("fields.reference", "fields.sellingCompany", "fields.orderDate", "fields.status", "lines"),
                fields(empty));
        var basic = new HashMap<>(received("R").fields());
        basic.remove("nir");
        basic.remove("arrivalDate");
        basic.put("status","In vama");
        assertEquals("in_progress", StockImportCosts.calculate(new Document(null,0,basic,List.of(PRODUCT),null,null,null))
                .workflow().state());
        basic.put("status","Livrat");
        var missing = StockImportCosts.calculate(new Document(null,0,basic,List.of(PRODUCT),null,null,null)).workflow();
        assertEquals(List.of("fields.arrivalDate", "fields.nir"), fields(missing));
        assertEquals("ready", StockImportCosts.calculate(received("R")).workflow().state());
    }

    @Test
    void addressesEachLineAndDistinguishesFormulaDefaultsFromExplicitZero() {
        var complete = received("R");
        var partial = new Line(null, " ", null, null, null, null, null, null, null);
        var inputs = new HashMap<>(complete.fields());
        var doc = new Document(null,0,inputs,List.of(PRODUCT, partial),null,null,null);
        assertTrue(fields(StockImportCosts.calculate(doc).workflow())
                .containsAll(List.of("lines[1].model", "lines[1].quantity", "lines[1].unitUsd")));
        inputs.put("costConvention", "sheet");
        inputs.remove("freightRon");
        var sheet = new Document(null,0,inputs,List.of(PRODUCT),null,null,null);
        assertNotNull(StockImportCosts.calculate(sheet).totals().get("totalRon"));
        assertEquals(List.of("totals.totalRon"), fields(StockImportCosts.calculate(sheet).workflow()));
        inputs.put("freightRon", "0");
        inputs.remove("purchaseRate");
        assertEquals(List.of("totals.totalRon"), fields(StockImportCosts.calculate(
                new Document(null,0,inputs,List.of(PRODUCT),null,null,null)).workflow()));
    }
}
