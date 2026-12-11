package ro.sellfluence.api;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;
import java.util.Set;

/** Validates partial edits in the units entered on the Simulation form. A null clears an assumption. */
public final class ProfitCalculatorSimulation {
    private static final Set<String> AMOUNTS = Set.of("salePrice", "purchaseUsd", "freightUsd", "transitDays",
            "depletionDays", "fbeProcessing", "fbeReturn", "fbeWithdrawal", "fbeStorage", "warehousePreparation",
            "packing", "courier", "geniusFee", "googleAds", "socialAds", "reviews", "eee", "battery", "packaging",
            "sms", "monthlyAccounting", "monthlyEmployees", "monthlyMiscellaneous", "monthlyInterest");
    private static final Set<String> PERCENTAGES = Set.of("commissionRate", "dutyRate", "importVatRate", "capitalRate",
            "inflationRate", "returnRate", "refusalRate", "replacementRate", "geniusShare", "emagAdsRate", "vatRate",
            "turnoverVatRate", "incomeTaxRate", "profitTaxRate", "dividendTaxRate");
    private static final Set<String> POSITIVE = Set.of("exchangeRate", "daysPerMonth");
    private static final Set<String> UNITS = Set.of("monthlyUnits", "groupMonthlyUnits");
    private static final Map<String, Set<String>> CHOICES = Map.of(
            "transportMethod", Set.of("AIR", "SEA", "RAIL", "TRUCK"),
            "fulfillment", Set.of("eMAG", "Minulescu"),
            "vatPayer", Set.of("Da", "Nu"),
            "regime", Set.of("Venit", "Profit"));

    private ProfitCalculatorSimulation() {}

    public static String parseChanges(ObjectMapper mapper, String body) {
        if (body == null || body.length() > 16_384) throw invalidPayload();
        final JsonNode root;
        try {
            root = mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(body);
        } catch (RuntimeException error) {
            throw invalidPayload();
        }
        if (root == null || !root.isObject() || root.isEmpty()) throw invalidPayload();
        for (var entry : root.properties()) {
            if (!valid(entry.getKey(), entry.getValue())) throw invalidPayload();
        }
        return mapper.writeValueAsString(root);
    }

    private static boolean valid(String field, JsonNode value) {
        var choices = CHOICES.get(field);
        if (choices != null) return value.isNull() || (value.isTextual() && choices.contains(value.asString()));
        if (value.isNull()) {
            return AMOUNTS.contains(field) || PERCENTAGES.contains(field) || POSITIVE.contains(field) || UNITS.contains(field);
        }
        if (!value.isNumber()) return false;
        double number = value.asDouble();
        if (!Double.isFinite(number) || number < 0) return false;
        if (PERCENTAGES.contains(field)) return number <= 100;
        if (POSITIVE.contains(field)) return number > 0;
        if (UNITS.contains(field)) return value.isIntegralNumber() && number < 9_007_199_254_740_992d;
        return AMOUNTS.contains(field);
    }

    private static IllegalArgumentException invalidPayload() {
        return new IllegalArgumentException("Invalid Simulation inputs.");
    }
}
