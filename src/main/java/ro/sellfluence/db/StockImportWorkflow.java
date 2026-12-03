package ro.sellfluence.db;

import ro.sellfluence.db.StockImport.Document;
import ro.sellfluence.db.StockImport.MissingField;
import ro.sellfluence.db.StockImport.Workflow;

import java.util.ArrayList;
import java.util.List;

/** Evaluates only the information due at the shipment's current stage. */
final class StockImportWorkflow {
    static final String READY = "ready";
    static final String FINALIZED = "finalized";

    private StockImportWorkflow() {}

    static Workflow assess(Document doc, String costIssue, String finalizedBy, String finalizedAt) {
        if (finalizedAt != null) return new Workflow(FINALIZED, List.of(), finalizedBy, finalizedAt);

        var missing = new ArrayList<MissingField>();
        require(doc, missing, "reference", "Lipsește referința importului.");
        require(doc, missing, "sellingCompany", "Lipsește firma vânzătoare.");
        require(doc, missing, "orderDate", "Lipsește data comenzii.");
        require(doc, missing, "status", "Lipsește starea transportului.");
        if (doc.lines().isEmpty()) missing.add(new MissingField("lines", "Adaugă cel puțin un produs."));
        for (int i = 0; i < doc.lines().size(); i++) {
            var line = doc.lines().get(i);
            String prefix = "lines[" + i + "].";
            if (blank(line.model()) && blank(line.pnk()) && blank(line.productCode()))
                missing.add(new MissingField(prefix + "model", "Completează modelul, PNK-ul sau codul produsului."));
            if (line.quantity() == null) missing.add(new MissingField(prefix + "quantity", "Lipsește cantitatea."));
            if (line.unitUsd() == null) missing.add(new MissingField(prefix + "unitUsd", "Lipsește prețul unitar."));
        }
        boolean delivered = "Livrat".equalsIgnoreCase(doc.fields().getOrDefault("status", "").strip());
        if (delivered) {
            require(doc, missing, "arrivalDate", "Lipsește data livrării.");
            require(doc, missing, "nir", "Lipsește numărul NIR.");
            if (costIssue != null) missing.add(new MissingField("totals.totalRon", costIssue));
        }
        String state = missing.isEmpty() ? (delivered ? READY : "in_progress") : "incomplete";
        return new Workflow(state, List.copyOf(missing), null, null);
    }

    private static void require(Document doc, List<MissingField> missing, String key, String message) {
        if (blank(doc.fields().get(key))) missing.add(new MissingField("fields." + key, message));
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }
}
