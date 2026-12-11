package ro.sellfluence.api;

import org.junit.jupiter.api.Test;
import ro.sellfluence.db.ProfitCalculatorFbeTariffTable.Tariff;
import ro.sellfluence.db.ProfitCalculatorSettingsTable.CategorySettings;
import ro.sellfluence.db.ProfitCalculatorStockTable.Lot;
import ro.sellfluence.db.ProfitCalculatorStockTable.ProductStock;
import ro.sellfluence.db.ProfitCalculatorTable.CategoryData;
import ro.sellfluence.db.ProfitCalculatorTable.CategoryProduct;
import ro.sellfluence.db.ProfitCalculatorTable.OverrideChange;
import ro.sellfluence.db.ProfitCalculatorTable.Overrides;
import ro.sellfluence.db.ProfitCalculatorTable.ReturnRates;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ProfitCalculatorCategoryTest {
    @Test
    void ordersActiveProductsBeforeRetractedProductsAndPreservesNaturalOrderWithinBothGroups() {
        var products = List.of(
                new CategoryProduct("ten", "S. 10 - Trimmer", "TEN", false),
                new CategoryProduct("two-b", "S. 2 - Trimmer", "TWO-B", true),
                new CategoryProduct("two-a", "S. 2 - Trimmer", "TWO-A", false),
                new CategoryProduct("two-c", "S. 2 - Trimmer", "TWO-C", false),
                new CategoryProduct("custom", "Custom product", "CUSTOM", false),
                new CategoryProduct("unknown-prefix", "A. 1 - Other product", null, false),
                new CategoryProduct("overflow", "S. 9999999999999999 - Unusual product", null, false),
                new CategoryProduct("retracted-ten", "S. 10 - Trimmer", "RETRACTED-TEN", true),
                new CategoryProduct("retracted-two", "S. 2 - Trimmer", "RETRACTED-TWO", true),
                new CategoryProduct("retracted-custom", "Custom product", "RETRACTED-CUSTOM", true)
        );

        var response = ProfitCalculatorCategory.create("S", "Trimmers", products);

        var expectedOrder = List.of("two-a", "two-c", "ten", "unknown-prefix", "custom", "overflow",
                "retracted-two", "two-b", "retracted-ten", "retracted-custom");
        assertEquals(expectedOrder,
                response.products().stream().map(ProfitCalculatorCategory.Product::productCode).toList());
        assertTrue(response.products().subList(0, 6).stream().noneMatch(ProfitCalculatorCategory.Product::retracted));
        assertTrue(response.products().subList(6, 10).stream().allMatch(ProfitCalculatorCategory.Product::retracted));
        var preview = ProfitCalculatorCategory.preview("S", "Trimmers", products,
                List.of(new OverrideChange("ten", 0, Map.of("salePriceRon", "123.45"))));
        assertEquals(expectedOrder,
                preview.products().stream().map(ProfitCalculatorCategory.Product::productCode).toList());
    }

    @Test
    void preservesMissingMetadataAndReturnsOnlyProductFields() {
        var response = ProfitCalculatorCategory.create("S", "Trimmers", List.of(
                new CategoryProduct("missing-name", null, null, true),
                new CategoryProduct("blank-name", "", "", false)
        ));

        assertEquals("S", response.vendorGroup());
        assertEquals("Trimmers", response.category());
        assertEquals("", response.products().getFirst().name());
        assertNull(response.products().getLast().name());
        assertNull(response.products().getLast().pnk());
        var mapper = new ObjectMapper();
        var json = mapper.readTree(mapper.writeValueAsString(response));
        assertEquals(4, json.size());
        assertTrue(json.get("previousMonthExposureRon").isNull());
        assertEquals(11, json.get("products").get(0).size());
        assertTrue(json.get("products").get(0).get("emagSalePriceRon").isNull());
        assertTrue(json.get("products").get(0).get("incomeProfitTax").isNull());
        assertTrue(json.get("products").get(0).get("vatPayer").isNull());
    }

    @Test
    void returnsDatabaseReferenceValuesWithoutLosingZeroFalseOrMissingValues() {
        var zero = new CategoryProduct("zero", "S. 1 - Zero", "ZERO", false,
                BigDecimal.ZERO, "Venit", false);
        var reference = new CategoryProduct("reference", "S. 2 - Reference", "REFERENCE", false,
                new BigDecimal("169.99"), "Profit", true);
        var missing = new CategoryProduct("missing", "S. 3 - Missing", "MISSING", false);

        var response = ProfitCalculatorCategory.create("S", "Trimmers", List.of(missing, reference, zero));

        assertEquals(List.of("zero", "reference", "missing"), response.products().stream()
                .map(ProfitCalculatorCategory.Product::productCode).toList());
        var mapper = new ObjectMapper();
        var json = mapper.readTree(mapper.writeValueAsString(response));
        assertEquals(0, json.get("products").get(0).get("emagSalePriceRon").asInt());
        assertEquals("Venit", json.get("products").get(0).get("incomeProfitTax").asString());
        assertFalse(json.get("products").get(0).get("vatPayer").asBoolean());
        assertTrue(json.get("products").get(1).get("vatPayer").asBoolean());
        assertTrue(json.get("products").get(2).get("vatPayer").isNull());
    }

    @Test
    void blanksAllReferenceValuesForRetractedProductsAndMissingOrBlankPnks() {
        var inputs = List.of(
                new CategoryProduct("retracted", "S. 1 - Retracted", "PNK1", true,
                        new BigDecimal("169.99"), "Profit", true),
                new CategoryProduct("null-pnk", "S. 2 - Null PNK", null, false,
                        BigDecimal.ZERO, "Venit", false),
                new CategoryProduct("empty-pnk", "S. 3 - Empty PNK", "", false,
                        new BigDecimal("179.99"), "Profit", true),
                new CategoryProduct("blank-pnk", "S. 4 - Blank PNK", " \t\u2003", false,
                        new BigDecimal("189.99"), "Profit", true)
        );

        var response = ProfitCalculatorCategory.create("S", "Trimmers", inputs);

        assertEquals(inputs.size(), response.products().size());
        for (var original : inputs) {
            var product = response.products().stream()
                    .filter(candidate -> candidate.productCode().equals(original.productCode()))
                    .findFirst().orElseThrow();
            assertEquals(original.productCode(), product.productCode());
            assertEquals(original.name(), product.name());
            assertEquals(original.pnk(), product.pnk());
            assertEquals(original.retracted(), product.retracted());
            assertNull(product.emagSalePriceRon());
            assertNull(product.incomeProfitTax());
            assertNull(product.vatPayer());
        }
    }

    @Test
    void returnsAnEmptyCategoryWithoutInventingProducts() {
        var response = ProfitCalculatorCategory.create("J", "Empty category", List.of());
        assertEquals("J", response.vendorGroup());
        assertEquals("Empty category", response.category());
        assertTrue(response.products().isEmpty());
    }

    @Test
    void evaluatesPriceCommissionAndUsdConversionsWithoutIntermediateRounding() {
        var overrides = new Overrides(new BigDecimal("123.456"), new BigDecimal("0.14"),
                new BigDecimal("2.555"), new BigDecimal("0.125"), new BigDecimal("4.56789"), "eMAG");
        var source = new CategoryProduct("code", "S. 1 - Product", "PNK", false,
                new BigDecimal("169.99"), "Profit", false, "Selling company", overrides, 4);

        var product = ProfitCalculatorCategory.create("S", "Trimmers", List.of(source)).products().getFirst();

        assertEquals("Selling company", product.companyName());
        assertEquals(overrides, product.overrides());
        assertEquals(4, product.overrideRevision());
        assertEquals(new BigDecimal("169.99"), product.emagSalePriceRon(), "Reference price is unchanged");
        assertEquals(new BigDecimal("123.456"), product.calculated().effectiveSalePriceRon());
        assertEquals(new BigDecimal("0.14"), product.calculated().effectiveCommissionRate());
        assertEquals(new BigDecimal("17.28384"), product.calculated().commissionCostRon());
        assertEquals(new BigDecimal("11.67095895"), product.calculated().purchaseCostRon());
        assertEquals(new BigDecimal("0.57098625"), product.calculated().transportCostRon());
    }

    @Test
    void leavesUnknownCostsBlankAndPreservesZeroOverrides() {
        var source = new CategoryProduct("code", "S. 1 - Product", "PNK", false,
                new BigDecimal("169.99"), "Profit", true, "Company",
                new Overrides(BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, new BigDecimal("2"), null, null), 1);
        var product = ProfitCalculatorCategory.create("S", "Trimmers", List.of(source)).products().getFirst();
        assertEquals(BigDecimal.ZERO, product.calculated().effectiveSalePriceRon());
        assertEquals(BigDecimal.ZERO, product.calculated().effectiveCommissionRate());
        assertEquals(BigDecimal.ZERO, product.calculated().commissionCostRon());
        assertNull(product.calculated().purchaseCostRon(), "A zero USD amount still requires a known exchange rate");
        assertNull(product.calculated().transportCostRon());

        var fallback = ProfitCalculatorCategory.create("S", "Trimmers", List.of(new CategoryProduct(
                "fallback", "S. 2 - Product", "PNK", false, new BigDecimal("199.99"), "Profit", true)))
                .products().getFirst();
        assertEquals(new BigDecimal("199.99"), fallback.calculated().effectiveSalePriceRon());
        assertNull(fallback.calculated().effectiveCommissionRate());
        assertNull(fallback.calculated().commissionCostRon());
    }

    @Test
    void usesEachProductsStoredCommissionFractionWithoutIntermediateRounding() {
        var first = new CategoryProduct("first", "S. 1 - Product", "PNK1", false,
                new BigDecimal("169.99"), "Profit", true, "Company", Overrides.empty(), 0,
                new BigDecimal("0.14"), 12L);
        var second = new CategoryProduct("second", "S. 2 - Product", "PNK2", false,
                new BigDecimal("123.456"), "Profit", true, "Company", Overrides.empty(), 0,
                new BigDecimal("0.1425"), 4L);
        var products = ProfitCalculatorCategory.create("S", "Trimmers", List.of(second, first)).products();

        assertEquals(new BigDecimal("0.14"), products.getFirst().calculated().effectiveCommissionRate());
        assertEquals(new BigDecimal("23.7986"), products.getFirst().calculated().commissionCostRon());
        assertEquals(12L, products.getFirst().calculated().previousMonthGrossUnits());
        assertEquals(new BigDecimal("0.1425"), products.getLast().calculated().effectiveCommissionRate());
        assertEquals(new BigDecimal("17.5924800"), products.getLast().calculated().commissionCostRon());
        assertEquals(4L, products.getLast().calculated().previousMonthGrossUnits());
    }

    @Test
    void exposesReturnAndRefusalRatesAsNullableFractionsDuringLoadsAndPreviews() {
        var data = new CategoryData(List.of(
                new CategoryProduct("rated", "S. 1 - Rated", "RATED", false),
                new CategoryProduct("missing", "S. 2 - Missing", null, false),
                new CategoryProduct("retracted", "S. 3 - Retracted", "RETRACTED", true)),
                List.of(), Map.of("RATED", new ReturnRates(0.0, null),
                        "RETRACTED", new ReturnRates(0.3, 0.1)));

        var response = ProfitCalculatorCategory.create("S", "Trimmers", data);
        var preview = ProfitCalculatorCategory.preview("S", "Trimmers", data,
                List.of(new OverrideChange("rated", 0, Map.of("salePriceRon", "120"))));

        assertEquals(0.0, preview.products().getFirst().calculated().returnRate());
        assertNull(preview.products().getFirst().calculated().refusalRate());
        assertEquals(new BigDecimal("120"), preview.products().getFirst().calculated().effectiveSalePriceRon());
        for (var product : response.products().subList(1, 3)) {
            assertNull(product.calculated().returnRate());
            assertNull(product.calculated().refusalRate());
        }
        var mapper = new ObjectMapper();
        var rates = mapper.valueToTree(response.products().getFirst().calculated());
        assertTrue(rates.get("returnRate").isNumber());
        assertEquals(0.0, rates.get("returnRate").asDouble());
        assertTrue(rates.get("refusalRate").isNull());
    }

    @Test
    void returnsFbeReferenceFeesAndPreservesMeasurementsDuringOverridePreviews() {
        var saved = new Overrides(null, null, null, null, null, "Minulescu");
        var source = measuredProduct("code", "PNK", false, saved,
                new BigDecimal("100"), new BigDecimal("2500"));
        var tariffs = List.of(fbeTariff(new BigDecimal("3.5")));
        var response = ProfitCalculatorCategory.create("S", "Trimmers", List.of(source), tariffs);
        var original = response.products().getFirst();
        assertEquals(new BigDecimal("4.0"), original.calculated().fbeProcessingCostRon());
        assertEquals(new BigDecimal("2.1"), original.calculated().fbeReturnCostRon());
        assertEquals(new BigDecimal("4"), original.calculated().fbeWithdrawalCostRon());
        assertEquals(new BigDecimal("4"), original.calculated().fbeDisposalCostRon());

        var preview = ProfitCalculatorCategory.preview("S", "Trimmers", List.of(source), List.of(
                new OverrideChange("code", 3, Map.of("salePriceRon", "123.45", "fulfillmentSource", "eMAG"))),
                tariffs).products().getFirst();
        assertEquals(original.calculated().fbeProcessingCostRon(), preview.calculated().fbeProcessingCostRon());
        assertEquals(original.calculated().fbeReturnCostRon(), preview.calculated().fbeReturnCostRon());
        assertEquals(original.calculated().fbeWithdrawalCostRon(), preview.calculated().fbeWithdrawalCostRon());
        assertEquals(original.calculated().fbeDisposalCostRon(), preview.calculated().fbeDisposalCostRon());
        assertEquals(new BigDecimal("123.45"), preview.calculated().effectiveSalePriceRon());
        assertEquals(7L, preview.calculated().previousMonthGrossUnits());
        assertEquals(saved, source.overrides(), "Preview does not change the source");

        var mapper = new ObjectMapper();
        var json = mapper.readTree(mapper.writeValueAsString(response)).get("products").get(0).get("calculated");
        for (var field : List.of("fbeProcessingCostRon", "fbeReturnCostRon", "fbeWithdrawalCostRon", "fbeDisposalCostRon")) {
            assertTrue(json.get(field).isNumber(), field);
        }
    }

    @Test
    void usesGroupWarehouseAndVatSettingsForRefusalAndFulfillmentCosts() {
        var source = measuredProduct("code", "PNK", false,
                new Overrides(null, null, null, null, null, "Minulescu"),
                new BigDecimal("100"), new BigDecimal("2500"));
        var settings = new CategorySettings(new BigDecimal("0.21"), new BigDecimal("2.001"),
                null, null, null, null, null);
        var data = new CategoryData(List.of(source), List.of(fbeTariff(new BigDecimal("3.5"))),
                Map.of("PNK", new ReturnRates(0.1, 0.12345678)), settings);

        var original = ProfitCalculatorCategory.create("S", "Trimmers", data).products().getFirst().calculated();
        assertEquals(new BigDecimal("2.001"), original.warehousePreparationCostRon());
        assertEquals(new BigDecimal("2.001"), original.parcelPreparationCostRon());
        assertEquals(new BigDecimal("0.59753081520"), original.refusalCostRon());
        assertNull(original.defectiveProductCostRon());

        var preview = ProfitCalculatorCategory.preview("S", "Trimmers", data, List.of(
                new OverrideChange("code", 3, Map.of("fulfillmentSource", "eMAG"))))
                .products().getFirst().calculated();
        assertEquals(new BigDecimal("4.840"), preview.parcelPreparationCostRon());
        assertEquals(original.warehousePreparationCostRon(), preview.warehousePreparationCostRon());
        assertEquals(original.refusalCostRon(), preview.refusalCostRon());

        var cleared = new LinkedHashMap<String, String>();
        cleared.put("fulfillmentSource", null);
        var clearedPreview = ProfitCalculatorCategory.preview("S", "Trimmers", data, List.of(
                new OverrideChange("code", 3, cleared))).products().getFirst().calculated();
        assertNull(clearedPreview.parcelPreparationCostRon());
        assertEquals(original.refusalCostRon(), clearedPreview.refusalCostRon());
    }

    @Test
    void usesTheVerifiedReplacementRateAndWarehouseSpecificCostsInLoadsAndPreviews() {
        var source = measuredProduct("code", "PNK", false,
                new Overrides(null, null, null, null, null, "Minulescu"),
                new BigDecimal("100"), new BigDecimal("2500"));
        var rate = new BigDecimal("0.1");
        var settings = replacementSettings(new BigDecimal("0.21"), new BigDecimal("1.25"),
                new BigDecimal("13.37"), BigDecimal.ZERO);
        var data = new CategoryData(List.of(source), List.of(fbeTariff(new BigDecimal("3.5"))),
                Map.of(), settings, Map.of("PNK", rate));
        var original = ProfitCalculatorCategory.create("S", "Trimmers", data).products().getFirst().calculated();
        assertEquals(rate, original.replacementRate());
        assertEquals(new BigDecimal("3.38679"), original.replacementCostRon());
        assertEquals(BigDecimal.ZERO, original.inflationCostRon());

        var preview = ProfitCalculatorCategory.preview("S", "Trimmers", data, List.of(
                new OverrideChange("code", 3, Map.of("fulfillmentSource", "eMAG"))))
                .products().getFirst().calculated();
        assertEquals(rate, preview.replacementRate());
        assertEquals(new BigDecimal("3.87079"), preview.replacementCostRon());
        assertEquals(BigDecimal.ZERO, preview.inflationCostRon());

        var cleared = new LinkedHashMap<String, String>();
        cleared.put("fulfillmentSource", null);
        var clearedPreview = ProfitCalculatorCategory.preview("S", "Trimmers", data, List.of(
                new OverrideChange("code", 3, cleared))).products().getFirst().calculated();
        assertEquals(rate, clearedPreview.replacementRate());
        assertNull(clearedPreview.replacementCostRon());
    }

    @Test
    void distinguishesExplicitZerosForReplacementsAndInflationFromUnknownOrIneligibleValues() {
        var inputs = List.of(
                new CategoryProduct("zero", "Product 1", "ZERO", false),
                new CategoryProduct("unknown", "Product 2", "UNKNOWN", false),
                new CategoryProduct("retracted", "Product 3", "RETRACTED", true),
                new CategoryProduct("no-pnk", "Product 4", " ", false));
        var replacementRates = Map.of("ZERO", BigDecimal.ZERO, "RETRACTED", BigDecimal.ZERO, " ", BigDecimal.ZERO);
        var settings = replacementSettings(null, null, null, BigDecimal.ZERO);
        var data = new CategoryData(inputs, List.of(), Map.of(), settings, replacementRates);
        for (var item : ProfitCalculatorCategory.create("S", "Trimmers", data).products()) {
            var values = item.calculated();
            var expectedReplacement = item.productCode().equals("zero") ? BigDecimal.ZERO : null;
            assertEquals(expectedReplacement, values.replacementRate(), item.productCode());
            assertEquals(expectedReplacement, values.replacementCostRon(), item.productCode());
            var expectedInflation = item.retracted() || item.pnk().isBlank() ? null : BigDecimal.ZERO;
            assertEquals(expectedInflation, values.inflationCostRon(), item.productCode());
        }

        var eMag = measuredProduct("emag", "EMAG", false, new Overrides(null, null, null, null, null, "eMAG"),
                null, null);
        var warehouse = measuredProduct("warehouse", "WAREHOUSE", false,
                new Overrides(null, null, null, null, null, "Minulescu"), null, null);
        var rate = new BigDecimal("0.01");
        var withMissingInputs = new CategoryData(List.of(eMag, warehouse), List.of(), Map.of(),
                replacementSettings(BigDecimal.ZERO, null, BigDecimal.ONE, new BigDecimal("0.015")),
                Map.of("EMAG", rate, "WAREHOUSE", rate));
        for (var item : ProfitCalculatorCategory.create("S", "Trimmers", withMissingInputs).products()) {
            assertEquals(rate, item.calculated().replacementRate(), item.productCode());
            assertNull(item.calculated().replacementCostRon(), item.productCode());
            assertNull(item.calculated().inflationCostRon(), item.productCode());
        }
    }

    private static CategorySettings replacementSettings(BigDecimal vat, BigDecimal packing,
                                                         BigDecimal courier, BigDecimal inflation) {
        return new CategorySettings(vat, null, null, null, null, null, null,
                null, null, courier, null, packing, inflation);
    }

    @Test
    void appliesDateCalculGeniusAndOverheadPerUnitToEligibleProductsDuringLoadsAndPreviews() {
        var inputs = List.of(
                new CategoryProduct("eligible", "S. 1 - Eligible", "PNK", false, null, "Profit", false),
                new CategoryProduct("no-pnk", "S. 2 - No PNK", " \t", false),
                new CategoryProduct("retracted", "S. 3 - Retracted", "RETRACTED", true));
        var settings = new CategorySettings(new BigDecimal("0.21"), null, new BigDecimal("0.35"),
                new BigDecimal("8"), new BigDecimal("1.234567"), new BigDecimal("24.56789"),
                new BigDecimal("2.345678"));
        var data = new CategoryData(inputs, List.of(), Map.of(), settings);

        var response = ProfitCalculatorCategory.create("S", "Trimmers", data);
        var preview = ProfitCalculatorCategory.preview("S", "Trimmers", data, List.of(
                new OverrideChange("eligible", 0, Map.of("salePriceRon", "120", "fulfillmentSource", "eMAG"))));

        for (var result : List.of(response, preview)) {
            var eligible = result.products().getFirst().calculated();
            assertEquals(new BigDecimal("3.3880"), eligible.geniusCostRon());
            assertEquals(new BigDecimal("1.234567"), eligible.accountingCostPerUnitRon());
            assertEquals(new BigDecimal("24.56789"), eligible.employeeCostPerUnitRon());
            assertEquals(new BigDecimal("2.83827038"), eligible.miscellaneousCostPerUnitRon());
            for (var ineligible : result.products().subList(1, 3)) {
                assertNull(ineligible.calculated().geniusCostRon());
                assertNull(ineligible.calculated().accountingCostPerUnitRon());
                assertNull(ineligible.calculated().employeeCostPerUnitRon());
                assertNull(ineligible.calculated().miscellaneousCostPerUnitRon());
            }
        }
    }

    @Test
    void requiresVatForGeniusAndMiscellaneousCostsAndPreservesKnownZeroOverhead() {
        var product = new CategoryProduct("eligible", "S. 1 - Eligible", "PNK", false);
        var missingVat = new CategorySettings(null, null, BigDecimal.ZERO, BigDecimal.ONE, BigDecimal.ZERO,
                BigDecimal.ONE, BigDecimal.ZERO);
        var zeroVat = new CategorySettings(BigDecimal.ZERO, null, BigDecimal.ZERO, BigDecimal.ONE, null,
                BigDecimal.ZERO, BigDecimal.ZERO);
        var unknown = ProfitCalculatorCategory.create("S", "Trimmers", new CategoryData(List.of(product),
                List.of(), Map.of(), missingVat)).products().getFirst().calculated();
        var zero = ProfitCalculatorCategory.create("S", "Trimmers", new CategoryData(List.of(product),
                List.of(), Map.of(), zeroVat)).products().getFirst().calculated();

        assertNull(unknown.geniusCostRon());
        assertEquals(BigDecimal.ZERO, unknown.accountingCostPerUnitRon());
        assertEquals(BigDecimal.ONE, unknown.employeeCostPerUnitRon());
        assertNull(unknown.miscellaneousCostPerUnitRon());
        assertEquals(BigDecimal.ZERO, zero.geniusCostRon());
        assertNull(zero.accountingCostPerUnitRon());
        assertEquals(BigDecimal.ZERO, zero.employeeCostPerUnitRon());
        assertEquals(BigDecimal.ZERO, zero.miscellaneousCostPerUnitRon());
    }

    @Test
    void distinguishesZeroFinancingAndTurnoverTaxFromUnknownInputs() {
        var price = new BigDecimal("121");
        var inputs = List.of(
                new CategoryProduct("venit", "S. 1", "VENIT", false, price, " venit ", false),
                new CategoryProduct("missing-price", "S. 2", "NOPRICE", false, null, "Venit", true),
                new CategoryProduct("profit", "S. 3", "PROFIT", false, null, "Profit", true),
                new CategoryProduct("unknown-regime", "S. 4", "UNKNOWN", false, price, "other", false),
                new CategoryProduct("no-pnk", "S. 5", " ", false, price, "Venit", true),
                new CategoryProduct("retracted", "S. 6", "RETRACTED", true, price, "Venit", false));
        var data = new CategoryData(inputs, List.of(), Map.of(),
                taxAndFinancingSettings(new BigDecimal("0.00"), new BigDecimal("0.21"), new BigDecimal("13"),
                        new BigDecimal("0.03")));
        var products = ProfitCalculatorCategory.create("S", "Trimmers", data).products();
        var expectedTax = Map.of("venit", new BigDecimal("3.39"), "profit", BigDecimal.ZERO);
        for (var product : products) {
            var values = product.calculated();
            assertEquals(expectedTax.get(product.productCode()), values.turnoverTaxCostRon(), product.productCode());
            var expectedFinancing = product.retracted() || product.pnk().isBlank() ? null : BigDecimal.ZERO;
            assertEquals(expectedFinancing, values.transitFinancingCostRon(), product.productCode());
            assertEquals(expectedFinancing, values.postDeliveryFinancingCostRon(), product.productCode());
        }

        var preview = ProfitCalculatorCategory.preview("S", "Trimmers", data, List.of(
                new OverrideChange("venit", 0, Map.of("salePriceRon", "0"))));
        assertEquals(new BigDecimal("0.39"), preview.products().getFirst().calculated().turnoverTaxCostRon());
    }

    @Test
    void keepsFinancingAndVenitTaxBlankUntilTheirRequiredValuesAreAvailable() {
        var product = new CategoryProduct("venit", "S. 1", "VENIT", false, BigDecimal.TEN, "Venit", true);
        var positiveRate = new BigDecimal("0.04");
        for (var settings : List.of(
                taxAndFinancingSettings(null, null, BigDecimal.ZERO, BigDecimal.ZERO),
                taxAndFinancingSettings(positiveRate, BigDecimal.ZERO, null, BigDecimal.ZERO),
                taxAndFinancingSettings(positiveRate.negate(), BigDecimal.ZERO, BigDecimal.ZERO, null))) {
            var data = new CategoryData(List.of(product), List.of(), Map.of(), settings);
            var values = ProfitCalculatorCategory.create("S", "Trimmers", data).products().getFirst().calculated();
            assertNull(values.transitFinancingCostRon());
            assertNull(values.postDeliveryFinancingCostRon());
            assertNull(values.turnoverTaxCostRon());
        }
    }

    private static CategorySettings taxAndFinancingSettings(BigDecimal capital, BigDecimal sharedVat,
                                                             BigDecimal courier, BigDecimal incomeTax) {
        return new CategorySettings(new BigDecimal("0.09"), null, null, null, null, null, null,
                capital, sharedVat, courier, incomeTax);
    }

    @Test
    void valuesExposureAndCompoundingFromEstimatedLotCostsAndKeepsTheLotDuringPreviews() {
        var current = stockLot("AIR", new BigDecimal("4"));
        var data = stockCategory(current, List.of(stockProduct("selling", 7L), stockProduct("no-sales", 0L)));
        var response = ProfitCalculatorCategory.create("S", "Trimmers", data);
        var calculated = response.products().get(1).calculated();
        assertEquals(current.id(), calculated.stock().current().id());
        assertEquals(new BigDecimal("30"), calculated.exposurePerUnitRon());
        assertEquals(new BigDecimal("210"), calculated.previousMonthExposureRon());
        assertEquals(new BigDecimal("210"), response.previousMonthExposureRon());
        assertEquals(2.4, calculated.transitFinancingCostRon().doubleValue(), 1e-12);
        assertEquals(3, calculated.postDeliveryFinancingCostRon().doubleValue(), 1e-12);
        assertEquals(0.4824, calculated.inflationCostRon().doubleValue(), 1e-12);

        var preview = ProfitCalculatorCategory.preview("S", "Trimmers", data, List.of(
                new OverrideChange("selling", 0, Map.of("purchasePriceUsd", "0", "usdRonRate", "4.5"))));
        var revised = preview.products().get(1).calculated();
        assertEquals(current.id(), revised.stock().current().id());
        assertEquals(new BigDecimal("4"), revised.transportCostRon());
        assertEquals(new BigDecimal("5"), revised.importVatCostRon());
        assertEquals(new BigDecimal("1"), revised.customsDutyCostRon());
        assertEquals(0, new BigDecimal("70").compareTo(preview.previousMonthExposureRon()));

        var partial = ProfitCalculatorCategory.preview("S", "Trimmers", data, List.of(
                new OverrideChange("selling", 0, Map.of("purchasePriceUsd", "3"))));
        assertNull(partial.products().get(1).calculated().purchaseCostRon());
        assertNull(partial.previousMonthExposureRon());
        var rateOnly = ProfitCalculatorCategory.preview("S", "Trimmers", data, List.of(
                new OverrideChange("selling", 0, Map.of("usdRonRate", "4.5"))));
        assertEquals(response.previousMonthExposureRon(), rateOnly.previousMonthExposureRon());
    }

    @Test
    void nonAirTransitUsesPurchaseOnlyAndSummaryRequiresKnownSalesAndExposure() {
        var data = stockCategory(stockLot("SEA", null), List.of(stockProduct("selling", 7L)));
        var response = ProfitCalculatorCategory.create("S", "Trimmers", data);
        var calculated = response.products().getFirst().calculated();
        assertNull(response.previousMonthExposureRon());
        assertNull(calculated.postDeliveryFinancingCostRon());
        assertEquals(2, calculated.transitFinancingCostRon().doubleValue(), 1e-12);
        assertEquals(0.402, calculated.inflationCostRon().doubleValue(), 1e-12);

        var unknownUnits = stockCategory(stockLot("AIR", BigDecimal.ONE), List.of(stockProduct("selling", null)));
        assertNull(ProfitCalculatorCategory.create("S", "Trimmers", unknownUnits).previousMonthExposureRon());
    }

    private static CategoryProduct stockProduct(String code, Long units) {
        return new CategoryProduct(code, code, code, false, null, null, null, null, null, 0, null, units);
    }

    private static Lot stockLot(String method, BigDecimal freight) {
        return new Lot(UUID.randomUUID(), "72A", method, LocalDate.of(2026, 11, 1), new BigDecimal("30"),
                new BigDecimal("200"), new BigDecimal("20"), freight, new BigDecimal("5"), BigDecimal.ONE);
    }

    private static CategoryData stockCategory(Lot lot, List<CategoryProduct> products) {
        var thirty = new BigDecimal("30");
        var stock = new ProductStock(null, lot, null, thirty, thirty, thirty, BigDecimal.TEN, null);
        var settings = new CategorySettings(null, null, null, null, null, null, null,
                new BigDecimal("0.10"), null, null, null, null, new BigDecimal("0.01"), thirty);
        return new CategoryData(products, List.of(), Map.of(), settings, Map.of(), Map.of("selling", stock));
    }

    @Test
    void distinguishesZeroRatesAndFeesFromUnavailableInputsAndIneligibleProducts() {
        var emag = new Overrides(null, null, null, null, null, "eMAG");
        var source = measuredProduct("code", "PNK", false, emag,
                new BigDecimal("100"), new BigDecimal("1000"));
        var tariffs = List.of(fbeTariff(new BigDecimal("3.5")));
        var missingVat = new CategoryData(List.of(source), tariffs, Map.of("PNK", new ReturnRates(null, 0.1)),
                new CategorySettings(null, BigDecimal.ZERO, null, null, null, null, null));
        var unknown = ProfitCalculatorCategory.create("S", "Trimmers", missingVat).products().getFirst().calculated();
        assertEquals(BigDecimal.ZERO, unknown.warehousePreparationCostRon());
        assertNull(unknown.refusalCostRon());
        assertNull(unknown.defectiveProductCostRon());
        assertNull(unknown.parcelPreparationCostRon());

        var zeroVat = new CategoryData(List.of(source), tariffs, Map.of("PNK", new ReturnRates(0.0, null)),
                new CategorySettings(BigDecimal.ZERO, null, null, null, null, null, null));
        var zero = ProfitCalculatorCategory.create("S", "Trimmers", zeroVat).products().getFirst().calculated();
        assertNull(zero.warehousePreparationCostRon());
        assertNull(zero.refusalCostRon());
        assertEquals(BigDecimal.ZERO, zero.defectiveProductCostRon());
        assertEquals(new BigDecimal("3.5"), zero.parcelPreparationCostRon());

        var inputs = List.of(
                measuredProduct("eligible", "ZERO", false, emag, null, null),
                measuredProduct("retracted", "RETRACTED", true, emag, null, null),
                measuredProduct("no-pnk", null, false, emag, null, null));
        var zeroRates = new ReturnRates(0.0, 0.0);
        var rates = Map.of("ZERO", zeroRates, "RETRACTED", zeroRates);
        var unavailable = new CategoryData(inputs, tariffs, rates);
        for (var product : ProfitCalculatorCategory.create("S", "Trimmers", unavailable).products()) {
            var result = product.calculated();
            var expectedRateCost = product.productCode().equals("eligible") ? BigDecimal.ZERO : null;
            assertEquals(expectedRateCost, result.refusalCostRon());
            assertEquals(expectedRateCost, result.defectiveProductCostRon());
            assertNull(result.parcelPreparationCostRon());
        }

        var configured = new CategoryData(inputs, tariffs, rates,
                new CategorySettings(null, BigDecimal.ONE, null, null, null, null, null));
        for (var product : ProfitCalculatorCategory.create("S", "Trimmers", configured).products()) {
            var expectedWarehouseCost = product.productCode().equals("eligible") ? BigDecimal.ONE : null;
            assertEquals(expectedWarehouseCost, product.calculated().warehousePreparationCostRon());
        }
    }

    @Test
    void usesTheProvidedCurrentTariffsWithoutCachingOrChangingOverrides() {
        var source = measuredProduct("code", "PNK", false, Overrides.empty(),
                new BigDecimal("100"), new BigDecimal("2500"));
        var old = ProfitCalculatorCategory.create("S", "Trimmers", List.of(source),
                List.of(fbeTariff(new BigDecimal("3.5")))).products().getFirst();
        var current = ProfitCalculatorCategory.create("S", "Trimmers", List.of(source),
                List.of(fbeTariff(new BigDecimal("8.123456789")))).products().getFirst();
        assertEquals(new BigDecimal("4.0"), old.calculated().fbeProcessingCostRon());
        assertEquals(new BigDecimal("8.623456789"), current.calculated().fbeProcessingCostRon());
        assertEquals(old.overrides(), current.overrides());
        assertEquals(old.overrideRevision(), current.overrideRevision());
    }

    @Test
    void keepsFbeReferenceFeesUnknownForMissingMeasurementsAndIneligibleProducts() {
        var tariffs = List.of(fbeTariff(new BigDecimal("3.5")));
        var inputs = List.of(
                measuredProduct("retracted", "PNK", true, Overrides.empty(), new BigDecimal("100"), new BigDecimal("2500")),
                measuredProduct("null-pnk", null, false, Overrides.empty(), new BigDecimal("100"), new BigDecimal("2500")),
                measuredProduct("blank-pnk", " \t", false, Overrides.empty(), new BigDecimal("100"), new BigDecimal("2500")),
                measuredProduct("missing-length", "PNK", false, Overrides.empty(), null, new BigDecimal("2500")),
                measuredProduct("missing-weight", "PNK", false, Overrides.empty(), new BigDecimal("100"), null));
        var response = ProfitCalculatorCategory.create("S", "Trimmers", inputs, tariffs);
        for (var product : response.products()) {
            assertNull(product.calculated().fbeProcessingCostRon());
            assertNull(product.calculated().fbeReturnCostRon());
            assertNull(product.calculated().fbeWithdrawalCostRon());
            assertNull(product.calculated().fbeDisposalCostRon());
        }
    }

    private static CategoryProduct measuredProduct(String code, String pnk, boolean retracted, Overrides overrides,
                                                    BigDecimal lengthMm, BigDecimal weightG) {
        return new CategoryProduct(code, "Product " + code, pnk, retracted, new BigDecimal("169.99"),
                "Profit", true, "Company", overrides, 3, new BigDecimal("0.18"), 7L,
                lengthMm, new BigDecimal("100"), new BigDecimal("10"), weightG);
    }

    private static Tariff fbeTariff(BigDecimal processingFee) {
        return new Tariff(1, "Packable Small", new BigDecimal("200"), new BigDecimal("150"),
                new BigDecimal("10"), new BigDecimal("520"), new BigDecimal("2"), processingFee,
                new BigDecimal("1.8"), new BigDecimal("2"), new BigDecimal("2"), new BigDecimal("5"),
                new BigDecimal("0.5"), new BigDecimal("0.3"), new BigDecimal("2"), new BigDecimal("2"), 1);
    }

    @Test
    void distinguishesZeroCommissionAndGrossUnitsFromMissingValues() {
        var zero = new CategoryProduct("zero", "S. 1 - Product", "PNK1", false,
                new BigDecimal("169.99"), "Profit", true, "Company", Overrides.empty(), 0,
                BigDecimal.ZERO, 0L);
        var missing = new CategoryProduct("missing", "S. 2 - Product", "PNK2", false,
                new BigDecimal("169.99"), "Profit", true, "Company", Overrides.empty(), 0,
                null, null);
        var noPrice = new CategoryProduct("no-price", "S. 3 - Product", "PNK3", false,
                null, "Profit", true, "Company", Overrides.empty(), 0, new BigDecimal("0.18"), 7L);
        var response = ProfitCalculatorCategory.create("S", "Trimmers", List.of(zero, missing, noPrice));

        assertEquals(BigDecimal.ZERO, response.products().getFirst().calculated().effectiveCommissionRate());
        assertEquals(new BigDecimal("0.00"), response.products().getFirst().calculated().commissionCostRon());
        assertNull(response.products().get(1).calculated().effectiveCommissionRate());
        assertNull(response.products().get(1).calculated().commissionCostRon());
        assertEquals(new BigDecimal("0.18"), response.products().getLast().calculated().effectiveCommissionRate());
        assertNull(response.products().getLast().calculated().commissionCostRon());

        var mapper = new ObjectMapper();
        var json = mapper.readTree(mapper.writeValueAsString(response)).get("products");
        assertTrue(json.get(0).get("calculated").get("previousMonthGrossUnits").isIntegralNumber());
        assertEquals(0L, json.get(0).get("calculated").get("previousMonthGrossUnits").asLong());
        assertTrue(json.get(1).get("calculated").get("previousMonthGrossUnits").isNull());
        assertEquals(7L, json.get(2).get("calculated").get("previousMonthGrossUnits").asLong());
    }

    @Test
    void clearingCommissionOverrideRestoresProductDefaultAndPreservesGrossUnitsInPreviews() {
        var saved = new Overrides(null, BigDecimal.ZERO, null, null, null, null);
        var source = new CategoryProduct("code", "Product", "PNK", false,
                new BigDecimal("169.99"), "Profit", true, "Company", saved, 2,
                new BigDecimal("0.18"), 42L);
        var original = ProfitCalculatorCategory.create("S", "Trimmers", List.of(source)).products().getFirst();
        assertEquals(BigDecimal.ZERO, original.calculated().effectiveCommissionRate(), "Zero is a real override");
        assertEquals(new BigDecimal("0.00"), original.calculated().commissionCostRon());

        var clear = new LinkedHashMap<String, String>();
        clear.put("commissionRate", null);
        var fallback = ProfitCalculatorCategory.preview("S", "Trimmers", List.of(source),
                List.of(new OverrideChange("code", 2, clear))).products().getFirst();
        assertEquals(new BigDecimal("0.18"), fallback.calculated().effectiveCommissionRate());
        assertEquals(new BigDecimal("30.5982"), fallback.calculated().commissionCostRon());
        assertEquals(42L, fallback.calculated().previousMonthGrossUnits());

        clear.put("salePriceRon", "200");
        var changedPrice = ProfitCalculatorCategory.preview("S", "Trimmers", List.of(source),
                List.of(new OverrideChange("code", 2, clear))).products().getFirst();
        assertEquals(new BigDecimal("36.00"), changedPrice.calculated().commissionCostRon());
        assertEquals(42L, changedPrice.calculated().previousMonthGrossUnits());
        assertEquals(saved, source.overrides(), "Previews leave saved overrides untouched");
        assertEquals(2, changedPrice.overrideRevision());
    }

    @Test
    void evaluatesIndependentlyKnownZerosWithoutPriceOrOtherCostInputs() {
        var overrides = new Overrides(null, null, null, null, null, "Minulescu");
        var originalRegime = " \tprOFit\u2003";
        var source = new CategoryProduct("code", "Product", "PNK", false,
                null, originalRegime, false, null, overrides, 3);
        var product = ProfitCalculatorCategory.create("S", "Trimmers", List.of(source)).products().getFirst();
        var calculated = product.calculated();

        assertEquals(BigDecimal.ZERO, calculated.googleAdsCostRon());
        assertEquals(BigDecimal.ZERO, calculated.socialMediaAdsCostRon());
        assertEquals(BigDecimal.ZERO, calculated.storageCostRon());
        assertEquals(BigDecimal.ZERO, calculated.turnoverTaxCostRon());
        assertEquals(BigDecimal.ZERO, calculated.vatCostRon());
        assertNull(calculated.profitTaxCostRon(), "Profit tax still needs its unimplemented profit inputs");
        assertNull(calculated.dividendTaxCostRon());
        assertNull(calculated.effectiveSalePriceRon());
        assertNull(calculated.purchaseCostRon());
        assertNull(calculated.transportCostRon());
        assertEquals(originalRegime, product.incomeProfitTax(), "Normalization only applies to the calculation");
    }

    @Test
    void evaluatesVenitTaxExemptionsWithoutInventingTheOtherTaxBranches() {
        var source = new CategoryProduct("code", "Product", "PNK", false,
                null, "\u2003vENIt\t", true, null,
                new Overrides(null, null, null, null, null, "eMAG"), 0);
        var calculated = ProfitCalculatorCategory.create("S", "Trimmers", List.of(source))
                .products().getFirst().calculated();

        assertEquals(BigDecimal.ZERO, calculated.googleAdsCostRon());
        assertEquals(BigDecimal.ZERO, calculated.socialMediaAdsCostRon());
        assertEquals(BigDecimal.ZERO, calculated.profitTaxCostRon());
        assertEquals(BigDecimal.ZERO, calculated.dividendTaxCostRon());
        assertNull(calculated.turnoverTaxCostRon());
        assertNull(calculated.vatCostRon());
        assertNull(calculated.storageCostRon(), "The eMAG storage tariff is not available");
    }

    @Test
    void keepsMissingAndUnrecognizedPredicatesUnknown() {
        for (var source : List.of(
                new CategoryProduct("null", "Product", "PNK", false),
                new CategoryProduct("blank", "Product", "PNK", false, null, " \t\u2003", null),
                new CategoryProduct("other", "Product", "PNK", false, null, "Other", null),
                new CategoryProduct("literal", "Product", "PNK", false, null, "<b>Profit</b>", null))) {
            var calculated = ProfitCalculatorCategory.create("S", "Trimmers", List.of(source))
                    .products().getFirst().calculated();
            assertEquals(BigDecimal.ZERO, calculated.googleAdsCostRon());
            assertEquals(BigDecimal.ZERO, calculated.socialMediaAdsCostRon());
            assertNull(calculated.storageCostRon(), "A missing fulfillment selection is not Minulescu");
            assertNull(calculated.turnoverTaxCostRon());
            assertNull(calculated.vatCostRon(), "Unknown VAT status must not be treated as false");
            assertNull(calculated.profitTaxCostRon());
            assertNull(calculated.dividendTaxCostRon());
        }
    }

    @Test
    void serializesKnownZeroCostsAsNumbersAndUnknownCostsAsNull() {
        var source = new CategoryProduct("code", "Product", "PNK", false,
                null, "Profit", false, null,
                new Overrides(null, null, null, null, null, "Minulescu"), 1);
        var response = ProfitCalculatorCategory.create("S", "Trimmers", List.of(source));
        var mapper = new ObjectMapper();
        var calculated = mapper.readTree(mapper.writeValueAsString(response))
                .get("products").get(0).get("calculated");

        for (var field : List.of("googleAdsCostRon", "socialMediaAdsCostRon", "storageCostRon",
                "turnoverTaxCostRon", "vatCostRon")) {
            assertTrue(calculated.get(field).isNumber(), field);
            assertEquals(0, calculated.get(field).asInt(), field);
        }
        assertTrue(calculated.get("profitTaxCostRon").isNull());
        assertTrue(calculated.get("dividendTaxCostRon").isNull());
    }

    @Test
    void previewsFulfillmentChangesAndClearingWithoutChangingSavedStorage() {
        var saved = new Overrides(null, null, null, null, null, "Minulescu");
        var source = new CategoryProduct("code", "Product", "PNK", false,
                null, "Profit", false, null, saved, 2);
        var changes = new LinkedHashMap<String, String>();
        changes.put("fulfillmentSource", "eMAG");
        var emag = ProfitCalculatorCategory.preview("S", "Trimmers", List.of(source),
                List.of(new OverrideChange("code", 2, changes))).products().getFirst();
        assertNull(emag.calculated().storageCostRon());
        assertEquals("eMAG", emag.overrides().fulfillmentSource());

        changes.put("fulfillmentSource", null);
        var cleared = ProfitCalculatorCategory.preview("S", "Trimmers", List.of(source),
                List.of(new OverrideChange("code", 2, changes))).products().getFirst();
        assertNull(cleared.calculated().storageCostRon());
        assertNull(cleared.overrides().fulfillmentSource());
        assertEquals(saved, source.overrides());
        assertEquals(BigDecimal.ZERO, ProfitCalculatorCategory.create("S", "Trimmers", List.of(source))
                .products().getFirst().calculated().storageCostRon());
        assertEquals(2, cleared.overrideRevision());

        var withoutSource = new CategoryProduct("code", "Product", "PNK", false);
        var minulescu = ProfitCalculatorCategory.preview("S", "Trimmers", List.of(withoutSource),
                List.of(new OverrideChange("code", 0, Map.of("fulfillmentSource", "Minulescu"))))
                .products().getFirst();
        assertEquals(BigDecimal.ZERO, minulescu.calculated().storageCostRon());
        assertNull(withoutSource.overrides().fulfillmentSource());
    }

    @Test
    void previewsOnlyCategoryProductsAndClearingOverridesRestoresTheReferencePrice() {
        var saved = new Overrides(new BigDecimal("149"), new BigDecimal("0.14"),
                new BigDecimal("5"), null, new BigDecimal("4"), "Minulescu");
        var source = new CategoryProduct("code", "S. 1 - Product", "PNK", false,
                new BigDecimal("169.99"), "Profit", true, "Company", saved, 2);
        var clear = new LinkedHashMap<String, String>();
        clear.put("salePriceRon", null);
        clear.put("commissionRate", null);

        var preview = ProfitCalculatorCategory.preview("S", "Trimmers", List.of(source),
                List.of(new OverrideChange("code", 2, clear))).products().getFirst();

        assertEquals(new BigDecimal("169.99"), preview.calculated().effectiveSalePriceRon());
        assertNull(preview.calculated().effectiveCommissionRate());
        assertNull(preview.calculated().commissionCostRon());
        assertEquals(new BigDecimal("20"), preview.calculated().purchaseCostRon());
        assertEquals(saved, source.overrides(), "Preview does not mutate saved values");
        assertEquals(2, preview.overrideRevision());
        assertThrows(IllegalArgumentException.class, () -> ProfitCalculatorCategory.preview("S", "Trimmers",
                List.of(source), List.of(new OverrideChange("foreign", 0, Map.of("salePriceRon", "1")))));
    }

    @Test
    void retainsEditableOverridesButSuppressesOutputsForIneligibleProducts() {
        var saved = new Overrides(new BigDecimal("149"), new BigDecimal("0.14"),
                new BigDecimal("5"), new BigDecimal("1"), new BigDecimal("4"), "Minulescu");
        for (var input : List.of(
                new CategoryProduct("retracted", "Name", "PNK", true,
                        new BigDecimal("169.99"), "Profit", false, "Company", saved, 7,
                        new BigDecimal("0.18"), 42L),
                new CategoryProduct("retracted-venit", "Name", "PNK", true,
                        new BigDecimal("169.99"), "Venit", false, "Company", saved, 7,
                        new BigDecimal("0.18"), 42L),
                new CategoryProduct("missing", "Name", " \t", false,
                        new BigDecimal("169.99"), "Profit", false, "Company", saved, 7,
                        new BigDecimal("0.18"), 42L),
                new CategoryProduct("null-pnk", "Name", null, false,
                        new BigDecimal("169.99"), "Venit", false, "Company", saved, 7,
                        new BigDecimal("0.18"), 42L))) {
            var result = ProfitCalculatorCategory.create("S", "Trimmers", List.of(input)).products().getFirst();
            assertEquals(saved, result.overrides());
            assertEquals(7, result.overrideRevision());
            assertNull(result.companyName());
            assertNull(result.emagSalePriceRon());
            assertNull(result.calculated().effectiveSalePriceRon());
            assertNull(result.calculated().effectiveCommissionRate());
            assertNull(result.calculated().commissionCostRon());
            assertNull(result.calculated().purchaseCostRon());
            assertNull(result.calculated().transportCostRon());
            assertNull(result.calculated().googleAdsCostRon());
            assertNull(result.calculated().socialMediaAdsCostRon());
            assertNull(result.calculated().storageCostRon());
            assertNull(result.calculated().turnoverTaxCostRon());
            assertNull(result.calculated().vatCostRon());
            assertNull(result.calculated().profitTaxCostRon());
            assertNull(result.calculated().dividendTaxCostRon());
            assertNull(result.calculated().previousMonthGrossUnits());
        }
    }

    @Test
    void serializesOverrideDecimalsAsExactStringsForEditingRoundTrips() {
        var exact = "9007199254740993.1234567890123456789";
        var tinyRate = "0.0000000000000000000001";
        var saved = new Overrides(new BigDecimal(exact), new BigDecimal("0.14"),
                null, null, new BigDecimal(tinyRate), null);
        var source = new CategoryProduct("code", "Product", "PNK", false,
                new BigDecimal("169.99"), "Profit", true, "Company", saved, 1);
        var response = ProfitCalculatorCategory.create("S", "Trimmers", List.of(source));
        var mapper = new ObjectMapper();
        var json = mapper.readTree(mapper.writeValueAsString(response));
        assertTrue(json.get("products").get(0).get("overrides").get("salePriceRon").isTextual());
        assertEquals(exact, json.get("products").get(0).get("overrides").get("salePriceRon").asString());
        assertEquals("0.14", json.get("products").get(0).get("overrides").get("commissionRate").asString());
        assertEquals(tinyRate, json.get("products").get(0).get("overrides").get("usdRonRate").asString());
    }
}
