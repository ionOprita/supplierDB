package ro.sellfluence.api;

import org.junit.jupiter.api.Test;
import ro.sellfluence.db.ProfitCalculatorFbeTariffTable.Tariff;
import ro.sellfluence.db.ProfitCalculatorSettingsTable.CategorySettings;
import ro.sellfluence.db.ProfitCalculatorStockTable.Lot;
import ro.sellfluence.db.ProfitCalculatorStockTable.ProductStock;
import ro.sellfluence.db.ProfitCalculatorTable.CategoryData;
import ro.sellfluence.db.ProfitCalculatorTable.CategoryProduct;
import ro.sellfluence.db.ProfitCalculatorTable.ReturnRates;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
        assertEquals(9, json.get("products").get(0).size());
        assertFalse(json.get("products").get(0).has("overrides"));
        assertFalse(json.get("products").get(0).has("overrideRevision"));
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
    void leavesImportCostsBlankWhenThereIsNoCurrentLot() {
        var source = new CategoryProduct("code", "S. 1 - Product", "PNK", false,
                new BigDecimal("169.99"), "Profit", true, "Company", new BigDecimal("0.14"), 1L);
        var product = ProfitCalculatorCategory.create("S", "Trimmers", List.of(source)).products().getFirst();

        assertEquals("Company", product.companyName());
        assertEquals(new BigDecimal("169.99"), product.calculated().effectiveSalePriceRon());
        assertEquals(new BigDecimal("0.14"), product.calculated().effectiveCommissionRate());
        assertNull(product.calculated().purchaseCostRon());
        assertNull(product.calculated().transportCostRon());
        assertNull(product.calculated().importVatCostRon());
        assertNull(product.calculated().customsDutyCostRon());
        assertNull(product.calculated().exposurePerUnitRon());
    }

    @Test
    void usesEachProductsStoredCommissionFractionWithoutIntermediateRounding() {
        var first = new CategoryProduct("first", "S. 1 - Product", "PNK1", false,
                new BigDecimal("169.99"), "Profit", true, "Company",
                new BigDecimal("0.14"), 12L);
        var second = new CategoryProduct("second", "S. 2 - Product", "PNK2", false,
                new BigDecimal("123.456"), "Profit", true, "Company",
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
    void exposesReturnAndRefusalRatesAsNullableFractions() {
        var data = new CategoryData(List.of(
                new CategoryProduct("rated", "S. 1 - Rated", "RATED", false),
                new CategoryProduct("missing", "S. 2 - Missing", null, false),
                new CategoryProduct("retracted", "S. 3 - Retracted", "RETRACTED", true)),
                List.of(), Map.of("RATED", new ReturnRates(0.0, null),
                        "RETRACTED", new ReturnRates(0.3, 0.1)));

        var response = ProfitCalculatorCategory.create("S", "Trimmers", data);
        assertEquals(0.0, response.products().getFirst().calculated().returnRate());
        assertNull(response.products().getFirst().calculated().refusalRate());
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
    void returnsFbeReferenceFeesFromTheProductMeasurements() {
        var source = measuredProduct("code", "PNK", false,
                new BigDecimal("100"), new BigDecimal("2500"));
        var tariffs = List.of(fbeTariff(new BigDecimal("3.5")));
        var response = ProfitCalculatorCategory.create("S", "Trimmers", List.of(source), tariffs);
        var original = response.products().getFirst();
        assertEquals(new BigDecimal("4.0"), original.calculated().fbeProcessingCostRon());
        assertEquals(new BigDecimal("2.1"), original.calculated().fbeReturnCostRon());
        assertEquals(new BigDecimal("4"), original.calculated().fbeWithdrawalCostRon());
        assertEquals(new BigDecimal("4"), original.calculated().fbeDisposalCostRon());

        var mapper = new ObjectMapper();
        var json = mapper.readTree(mapper.writeValueAsString(response)).get("products").get(0).get("calculated");
        for (var field : List.of("fbeProcessingCostRon", "fbeReturnCostRon", "fbeWithdrawalCostRon", "fbeDisposalCostRon")) {
            assertTrue(json.get(field).isNumber(), field);
        }
    }

    @Test
    void calculatesWarehouseReferenceAndRefusalCostsWhileFulfillmentIsUnknown() {
        var source = measuredProduct("code", "PNK", false, new BigDecimal("100"), new BigDecimal("2500"));
        var settings = new CategorySettings(new BigDecimal("0.21"), new BigDecimal("2.001"),
                null, null, null, null, null);
        var data = new CategoryData(List.of(source), List.of(fbeTariff(new BigDecimal("3.5"))),
                Map.of("PNK", new ReturnRates(0.1, 0.12345678)), settings);

        var calculated = ProfitCalculatorCategory.create("S", "Trimmers", data).products().getFirst().calculated();
        assertEquals(new BigDecimal("2.001"), calculated.warehousePreparationCostRon());
        assertEquals(new BigDecimal("0.59753081520"), calculated.refusalCostRon());
        assertNull(calculated.defectiveProductCostRon());
        assertNull(calculated.parcelPreparationCostRon());
        assertNull(calculated.storageCostRon());
    }

    @Test
    void keepsReplacementCostBlankForAPositiveRateWhileFulfillmentIsUnknown() {
        var source = measuredProduct("code", "PNK", false, new BigDecimal("100"), new BigDecimal("2500"));
        var rate = new BigDecimal("0.1");
        var settings = replacementSettings(new BigDecimal("0.21"), new BigDecimal("1.25"),
                new BigDecimal("13.37"), new BigDecimal("0.015"));
        var data = new CategoryData(List.of(source), List.of(fbeTariff(new BigDecimal("3.5"))),
                Map.of(), settings, Map.of("PNK", rate));

        var calculated = ProfitCalculatorCategory.create("S", "Trimmers", data).products().getFirst().calculated();
        assertEquals(rate, calculated.replacementRate());
        assertEquals(new BigDecimal("4"), calculated.fbeWithdrawalCostRon());
        assertNull(calculated.replacementCostRon());
        assertNull(calculated.inflationCostRon());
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
    }

    private static CategorySettings replacementSettings(BigDecimal vat, BigDecimal packing,
                                                         BigDecimal courier, BigDecimal inflation) {
        return new CategorySettings(vat, null, null, null, null, null, null,
                null, null, courier, null, packing, inflation);
    }

    @Test
    void appliesDateCalculGeniusAndOverheadPerUnitToEligibleProducts() {
        var inputs = List.of(
                new CategoryProduct("eligible", "S. 1 - Eligible", "PNK", false, null, "Profit", false),
                new CategoryProduct("no-pnk", "S. 2 - No PNK", " \t", false),
                new CategoryProduct("retracted", "S. 3 - Retracted", "RETRACTED", true));
        var settings = new CategorySettings(new BigDecimal("0.21"), null, new BigDecimal("0.35"),
                new BigDecimal("8"), new BigDecimal("1.234567"), new BigDecimal("24.56789"),
                new BigDecimal("2.345678"));
        var data = new CategoryData(inputs, List.of(), Map.of(), settings);

        var response = ProfitCalculatorCategory.create("S", "Trimmers", data);
        var eligible = response.products().getFirst().calculated();
        assertEquals(new BigDecimal("3.3880"), eligible.geniusCostRon());
        assertEquals(new BigDecimal("1.234567"), eligible.accountingCostPerUnitRon());
        assertEquals(new BigDecimal("24.56789"), eligible.employeeCostPerUnitRon());
        assertEquals(new BigDecimal("2.83827038"), eligible.miscellaneousCostPerUnitRon());
        for (var ineligible : response.products().subList(1, 3)) {
            assertNull(ineligible.calculated().geniusCostRon());
            assertNull(ineligible.calculated().accountingCostPerUnitRon());
            assertNull(ineligible.calculated().employeeCostPerUnitRon());
            assertNull(ineligible.calculated().miscellaneousCostPerUnitRon());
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
                new CategoryProduct("zero-price", "S. 7", "ZEROPRICE", false, BigDecimal.ZERO, "Venit", true),
                new CategoryProduct("profit", "S. 3", "PROFIT", false, null, "Profit", true),
                new CategoryProduct("unknown-regime", "S. 4", "UNKNOWN", false, price, "other", false),
                new CategoryProduct("no-pnk", "S. 5", " ", false, price, "Venit", true),
                new CategoryProduct("retracted", "S. 6", "RETRACTED", true, price, "Venit", false));
        var data = new CategoryData(inputs, List.of(), Map.of(),
                taxAndFinancingSettings(new BigDecimal("0.00"), new BigDecimal("0.21"), new BigDecimal("13"),
                        new BigDecimal("0.03")));
        var products = ProfitCalculatorCategory.create("S", "Trimmers", data).products();
        var expectedTax = Map.of("venit", new BigDecimal("3.39"), "profit", BigDecimal.ZERO,
                "zero-price", new BigDecimal("0.39"));
        for (var product : products) {
            var values = product.calculated();
            assertEquals(expectedTax.get(product.productCode()), values.turnoverTaxCostRon(), product.productCode());
            var expectedFinancing = product.retracted() || product.pnk().isBlank() ? null : BigDecimal.ZERO;
            assertEquals(expectedFinancing, values.transitFinancingCostRon(), product.productCode());
            assertEquals(expectedFinancing, values.postDeliveryFinancingCostRon(), product.productCode());
        }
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
    void valuesExposureAndCompoundingFromTheCurrentLotCosts() {
        var current = stockLot("AIR", new BigDecimal("4"));
        var data = stockCategory(current, List.of(stockProduct("selling", 7L), stockProduct("no-sales", 0L)));
        var response = ProfitCalculatorCategory.create("S", "Trimmers", data);
        var calculated = response.products().get(1).calculated();
        assertEquals(current.id(), calculated.stock().current().id());
        assertEquals(new BigDecimal("20"), calculated.purchaseCostRon());
        assertEquals(new BigDecimal("4"), calculated.transportCostRon());
        assertEquals(new BigDecimal("5"), calculated.importVatCostRon());
        assertEquals(BigDecimal.ONE, calculated.customsDutyCostRon());
        assertEquals(new BigDecimal("30"), calculated.exposurePerUnitRon());
        assertEquals(new BigDecimal("210"), calculated.previousMonthExposureRon());
        assertEquals(new BigDecimal("210"), response.previousMonthExposureRon());
        var financingFactor = Math.pow(1.10, 30 / (365.0 / 12)) - 1;
        var inflationFactor = Math.pow(1.01, 60 / (365.0 / 12)) - 1;
        assertEquals(24 * financingFactor, calculated.transitFinancingCostRon().doubleValue(), 1e-12);
        assertEquals(30 * financingFactor, calculated.postDeliveryFinancingCostRon().doubleValue(), 1e-12);
        assertEquals(24 * inflationFactor, calculated.inflationCostRon().doubleValue(), 1e-12);
    }

    @Test
    void nonAirTransitUsesPurchaseOnlyAndSummaryRequiresKnownSalesAndExposure() {
        var data = stockCategory(stockLot("SEA", null), List.of(stockProduct("selling", 7L)));
        var response = ProfitCalculatorCategory.create("S", "Trimmers", data);
        var calculated = response.products().getFirst().calculated();
        assertNull(response.previousMonthExposureRon());
        assertNull(calculated.transportCostRon());
        assertNull(calculated.postDeliveryFinancingCostRon());
        assertEquals(20 * (Math.pow(1.10, 30 / (365.0 / 12)) - 1),
                calculated.transitFinancingCostRon().doubleValue(), 1e-12);
        assertEquals(20 * (Math.pow(1.01, 60 / (365.0 / 12)) - 1),
                calculated.inflationCostRon().doubleValue(), 1e-12);

        var unknownUnits = stockCategory(stockLot("AIR", BigDecimal.ONE), List.of(stockProduct("selling", null)));
        assertNull(ProfitCalculatorCategory.create("S", "Trimmers", unknownUnits).previousMonthExposureRon());
    }

    private static CategoryProduct stockProduct(String code, Long units) {
        return new CategoryProduct(code, code, code, false, null, null, null, null, null, units);
    }

    private static Lot stockLot(String method, BigDecimal freight) {
        return new Lot(UUID.randomUUID(), "72A", method, LocalDate.of(2026, 11, 1), new BigDecimal("30"),
                new BigDecimal("200"), new BigDecimal("20"), freight, new BigDecimal("5"), BigDecimal.ONE);
    }

    private static CategoryData stockCategory(Lot lot, List<CategoryProduct> products) {
        var thirty = new BigDecimal("30");
        var stock = new ProductStock(null, lot, null, thirty, thirty, thirty, BigDecimal.TEN, null);
        var settings = new CategorySettings(null, null, null, null, null, null, null,
                new BigDecimal("0.10"), null, null, null, null, new BigDecimal("0.01"));
        return new CategoryData(products, List.of(), Map.of(), settings, Map.of(), Map.of("selling", stock));
    }

    @Test
    void distinguishesZeroRatesAndFeesFromUnavailableInputsAndIneligibleProducts() {
        var source = measuredProduct("code", "PNK", false,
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
        assertNull(zero.parcelPreparationCostRon());

        var inputs = List.of(
                measuredProduct("eligible", "ZERO", false, null, null),
                measuredProduct("retracted", "RETRACTED", true, null, null),
                measuredProduct("no-pnk", null, false, null, null));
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
    void usesTheProvidedCurrentTariffsWithoutCaching() {
        var source = measuredProduct("code", "PNK", false,
                new BigDecimal("100"), new BigDecimal("2500"));
        var old = ProfitCalculatorCategory.create("S", "Trimmers", List.of(source),
                List.of(fbeTariff(new BigDecimal("3.5")))).products().getFirst();
        var current = ProfitCalculatorCategory.create("S", "Trimmers", List.of(source),
                List.of(fbeTariff(new BigDecimal("8.123456789")))).products().getFirst();
        assertEquals(new BigDecimal("4.0"), old.calculated().fbeProcessingCostRon());
        assertEquals(new BigDecimal("8.623456789"), current.calculated().fbeProcessingCostRon());
    }

    @Test
    void keepsFbeReferenceFeesUnknownForMissingMeasurementsAndIneligibleProducts() {
        var tariffs = List.of(fbeTariff(new BigDecimal("3.5")));
        var inputs = List.of(
                measuredProduct("retracted", "PNK", true, new BigDecimal("100"), new BigDecimal("2500")),
                measuredProduct("null-pnk", null, false, new BigDecimal("100"), new BigDecimal("2500")),
                measuredProduct("blank-pnk", " \t", false, new BigDecimal("100"), new BigDecimal("2500")),
                measuredProduct("missing-length", "PNK", false, null, new BigDecimal("2500")),
                measuredProduct("missing-weight", "PNK", false, new BigDecimal("100"), null));
        var response = ProfitCalculatorCategory.create("S", "Trimmers", inputs, tariffs);
        for (var product : response.products()) {
            assertNull(product.calculated().fbeProcessingCostRon());
            assertNull(product.calculated().fbeReturnCostRon());
            assertNull(product.calculated().fbeWithdrawalCostRon());
            assertNull(product.calculated().fbeDisposalCostRon());
        }
    }

    private static CategoryProduct measuredProduct(String code, String pnk, boolean retracted,
                                                    BigDecimal lengthMm, BigDecimal weightG) {
        return new CategoryProduct(code, "Product " + code, pnk, retracted, new BigDecimal("169.99"),
                "Profit", true, "Company", new BigDecimal("0.18"), 7L,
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
                new BigDecimal("169.99"), "Profit", true, "Company",
                BigDecimal.ZERO, 0L);
        var missing = new CategoryProduct("missing", "S. 2 - Product", "PNK2", false,
                new BigDecimal("169.99"), "Profit", true, "Company",
                null, null);
        var noPrice = new CategoryProduct("no-price", "S. 3 - Product", "PNK3", false,
                null, "Profit", true, "Company", new BigDecimal("0.18"), 7L);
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
    void evaluatesIndependentlyKnownZerosWithoutPriceOrOtherCostInputs() {
        var originalRegime = " \tprOFit\u2003";
        var source = new CategoryProduct("code", "Product", "PNK", false,
                null, originalRegime, false);
        var product = ProfitCalculatorCategory.create("S", "Trimmers", List.of(source)).products().getFirst();
        var calculated = product.calculated();

        assertEquals(BigDecimal.ZERO, calculated.googleAdsCostRon());
        assertEquals(BigDecimal.ZERO, calculated.socialMediaAdsCostRon());
        assertNull(calculated.storageCostRon());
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
                null, "\u2003vENIt\t", true);
        var calculated = ProfitCalculatorCategory.create("S", "Trimmers", List.of(source))
                .products().getFirst().calculated();

        assertEquals(BigDecimal.ZERO, calculated.googleAdsCostRon());
        assertEquals(BigDecimal.ZERO, calculated.socialMediaAdsCostRon());
        assertEquals(BigDecimal.ZERO, calculated.profitTaxCostRon());
        assertEquals(BigDecimal.ZERO, calculated.dividendTaxCostRon());
        assertNull(calculated.turnoverTaxCostRon());
        assertNull(calculated.vatCostRon());
        assertNull(calculated.storageCostRon());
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
            assertNull(calculated.storageCostRon());
            assertNull(calculated.turnoverTaxCostRon());
            assertNull(calculated.vatCostRon(), "Unknown VAT status must not be treated as false");
            assertNull(calculated.profitTaxCostRon());
            assertNull(calculated.dividendTaxCostRon());
        }
    }

    @Test
    void serializesKnownZeroCostsAsNumbersAndUnknownCostsAsNull() {
        var source = new CategoryProduct("code", "Product", "PNK", false,
                null, "Profit", false);
        var response = ProfitCalculatorCategory.create("S", "Trimmers", List.of(source));
        var mapper = new ObjectMapper();
        var calculated = mapper.readTree(mapper.writeValueAsString(response))
                .get("products").get(0).get("calculated");

        for (var field : List.of("googleAdsCostRon", "socialMediaAdsCostRon",
                "turnoverTaxCostRon", "vatCostRon")) {
            assertTrue(calculated.get(field).isNumber(), field);
            assertEquals(0, calculated.get(field).asInt(), field);
        }
        assertTrue(calculated.get("profitTaxCostRon").isNull());
        assertTrue(calculated.get("dividendTaxCostRon").isNull());
        assertTrue(calculated.get("storageCostRon").isNull());
        assertTrue(calculated.get("parcelPreparationCostRon").isNull());
        assertTrue(calculated.get("replacementCostRon").isNull());
    }

    @Test
    void suppressesCalculatedValuesForIneligibleProducts() {
        for (var input : List.of(
                new CategoryProduct("retracted", "Name", "PNK", true,
                        new BigDecimal("169.99"), "Profit", false, "Company",
                        new BigDecimal("0.18"), 42L),
                new CategoryProduct("retracted-venit", "Name", "PNK", true,
                        new BigDecimal("169.99"), "Venit", false, "Company",
                        new BigDecimal("0.18"), 42L),
                new CategoryProduct("missing", "Name", " \t", false,
                        new BigDecimal("169.99"), "Profit", false, "Company",
                        new BigDecimal("0.18"), 42L),
                new CategoryProduct("null-pnk", "Name", null, false,
                        new BigDecimal("169.99"), "Venit", false, "Company",
                        new BigDecimal("0.18"), 42L))) {
            var result = ProfitCalculatorCategory.create("S", "Trimmers", List.of(input)).products().getFirst();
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
}
