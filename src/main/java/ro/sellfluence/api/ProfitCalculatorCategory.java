package ro.sellfluence.api;

import ro.sellfluence.db.ProfitCalculatorFbeTariffTable.Tariff;
import ro.sellfluence.db.ProfitCalculatorSettingsTable.CategorySettings;
import ro.sellfluence.db.ProfitCalculatorStockTable.Lot;
import ro.sellfluence.db.ProfitCalculatorStockTable.ProductStock;
import ro.sellfluence.db.ProfitCalculatorTable.CategoryData;
import ro.sellfluence.db.ProfitCalculatorTable.CategoryProduct;
import ro.sellfluence.db.ProfitCalculatorTable.ReturnRates;

import java.math.BigDecimal;
import java.math.MathContext;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

/** The selected category's product columns and the implemented database-backed reference values. */
public final class ProfitCalculatorCategory {
    private static final ReturnRates UNKNOWN_RATES = new ReturnRates(null, null);

    private ProfitCalculatorCategory() {
    }

    public record Calculated(BigDecimal effectiveSalePriceRon, BigDecimal effectiveCommissionRate,
                             BigDecimal commissionCostRon, BigDecimal purchaseCostRon, BigDecimal transportCostRon,
                             BigDecimal googleAdsCostRon, BigDecimal socialMediaAdsCostRon,
                             BigDecimal storageCostRon, BigDecimal turnoverTaxCostRon, BigDecimal vatCostRon,
                             BigDecimal profitTaxCostRon, BigDecimal dividendTaxCostRon,
                             Long previousMonthGrossUnits, BigDecimal fbeProcessingCostRon,
                             BigDecimal fbeReturnCostRon, BigDecimal fbeWithdrawalCostRon,
                             BigDecimal fbeDisposalCostRon, Double returnRate, Double refusalRate,
                             BigDecimal warehousePreparationCostRon, BigDecimal refusalCostRon,
                             BigDecimal defectiveProductCostRon, BigDecimal parcelPreparationCostRon,
                             BigDecimal geniusCostRon, BigDecimal accountingCostPerUnitRon,
                             BigDecimal employeeCostPerUnitRon, BigDecimal miscellaneousCostPerUnitRon,
                             BigDecimal transitFinancingCostRon, BigDecimal postDeliveryFinancingCostRon,
                             BigDecimal replacementRate, BigDecimal replacementCostRon, BigDecimal inflationCostRon,
                             BigDecimal importVatCostRon, BigDecimal customsDutyCostRon, BigDecimal exposurePerUnitRon,
                             BigDecimal previousMonthExposureRon, Stock stock) {
    }

    public record ImportLot(UUID id, String reference, String method, BigDecimal quantity) {
        private static ImportLot from(Lot lot) {
            return lot == null ? null : new ImportLot(lot.id(), lot.reference(), lot.method(), lot.units());
        }
    }

    public record Stock(ImportLot previous, ImportLot current, ImportLot next, BigDecimal transitDays,
                        BigDecimal daysSinceDelivery, BigDecimal daysUntilDepletion, BigDecimal averageDaysInStock,
                        BigDecimal remainingUnits, BigDecimal nextDaysSinceDelivery) {
        private static Stock from(ProductStock stock, Lot current) {
            if (stock == null) return null;
            return new Stock(ImportLot.from(stock.previous()), ImportLot.from(current), ImportLot.from(stock.next()),
                    current == null ? null : current.transitDays(), stock.daysSinceCurrentDelivery(),
                    stock.estimatedDaysUntilCurrentDepletion(), stock.averageCurrentDaysInStock(),
                    stock.currentUnitsRemaining(), stock.daysSinceNextDelivery());
        }
    }

    public record Product(String productCode, String name, String pnk, boolean retracted,
                          BigDecimal emagSalePriceRon, String incomeProfitTax, Boolean vatPayer,
                          String companyName, Calculated calculated) {
    }

    public record Response(String vendorGroup, String category, List<Product> products,
                           BigDecimal previousMonthExposureRon) {
        public Response(String vendorGroup, String category, List<Product> products) {
            this(vendorGroup, category, products, null);
        }
    }

    static Response create(String vendorGroup, String category, List<CategoryProduct> products) {
        return create(vendorGroup, category, products, List.of());
    }

    static Response create(String vendorGroup, String category, List<CategoryProduct> products, List<Tariff> tariffs) {
        return create(vendorGroup, category, new CategoryData(products, tariffs));
    }

    static Response create(String vendorGroup, String category, CategoryData data) {
        var ordered = data.products().stream()
                .map(product -> evaluate(product, data))
                .sorted(Comparator.comparing(Product::retracted)
                        .thenComparing(ProfitCalculatorCategory::sortName,
                                ProductPerformanceOptions::compareProductNames)
                        .thenComparing(Product::productCode))
                .toList();
        return new Response(vendorGroup, category, ordered, categoryExposure(ordered));
    }

    private static Product evaluate(CategoryProduct product, CategoryData data) {
        boolean eligible = eligible(product.retracted(), product.pnk());
        var price = eligible ? product.emagSalePriceRon() : null;
        var commission = eligible ? product.emagCommission() : null;
        var stock = eligible ? data.stockByProductCode().get(product.productCode()) : null;
        var currentLot = stock == null ? null : stock.current();
        var purchase = currentLot == null ? null : currentLot.purchaseUnitRon();
        var transport = currentLot == null ? null : currentLot.freightUnitRon();
        var importVat = currentLot == null ? null : currentLot.importVatUnitRon();
        var customsDuty = currentLot == null ? null : currentLot.customsDutyUnitRon();
        var exposure = addKnown(addKnown(purchase, transport), addKnown(importVat, customsDuty));
        var grossUnits = eligible ? product.previousMonthGrossUnits() : null;
        var monthlyExposure = grossUnits == null ? null : multiply(exposure, BigDecimal.valueOf(grossUnits));
        var regime = product.incomeProfitTax() == null ? null : product.incomeProfitTax().strip();
        // Emit independently known zero costs even if unrelated inputs are missing.
        var advertising = eligible ? BigDecimal.ZERO : null;
        var vat = eligible && Boolean.FALSE.equals(product.vatPayer()) ? BigDecimal.ZERO : null;
        var profitTax = eligible && "Venit".equalsIgnoreCase(regime) ? BigDecimal.ZERO : null;
        var fbe = eligible ? ProfitCalculatorFbeCosts.calculate(product.productLengthMm(), product.productWidthMm(),
                product.productHeightMm(), product.productWeightG(), data.tariffs()) : ProfitCalculatorFbeCosts.Costs.unknown();
        var rates = eligible ? data.returnRatesByPnk().getOrDefault(product.pnk(), UNKNOWN_RATES) : UNKNOWN_RATES;
        var settings = data.settings();
        var turnoverTax = eligible ? turnoverTax(regime, price, settings) : null;
        var transitBasis = transitBasis(currentLot, purchase, transport);
        var transitDays = currentLot == null ? null : currentLot.transitDays();
        var averageStockDays = stock == null ? null : stock.averageCurrentDaysInStock();
        var daysPerMonth = settings.averageDaysPerMonth();
        var transitFinancing = eligible
                ? capitalCost(transitBasis, settings.monthlyCapitalRate(), transitDays, daysPerMonth) : null;
        var postDeliveryFinancing = eligible
                ? capitalCost(exposure, settings.monthlyCapitalRate(), averageStockDays, daysPerMonth) : null;
        var inflationCost = eligible ? capitalCost(transitBasis, settings.monthlyInflationRate(),
                addKnown(transitDays, averageStockDays), daysPerMonth) : null;
        var vatRate = settings.vatRate();
        var vatMultiplier = vatRate == null ? null : BigDecimal.ONE.add(vatRate);
        var replacementRate = eligible ? data.replacementRatesByPnk().get(product.pnk()) : null;
        // Fulfillment is unknown. A known zero replacement rate still determines the cost.
        var replacementCost = replacementRate != null && replacementRate.signum() == 0 ? BigDecimal.ZERO : null;
        var warehousePreparation = eligible ? settings.warehousePreparationCostRon() : null;
        var fbePreparation = multiply(fbe.processingCostRon(), vatMultiplier);
        var refusalRate = rates.refusalRate();
        var refusalCost = refusalRate == null ? null
                : refusalRate == 0 ? BigDecimal.ZERO : multiply(fbePreparation, BigDecimal.valueOf(refusalRate));
        var defectiveProductCost = rates.returnRate() != null && rates.returnRate() == 0 ? BigDecimal.ZERO : null;
        var geniusCost = eligible ? multiply(multiply(settings.geniusEasyboxRate(), settings.geniusCostRon()), vatMultiplier) : null;
        var miscellaneousCost = eligible ? multiply(settings.miscellaneousCostPerUnitRon(), vatMultiplier) : null;
        return new Product(product.productCode(), product.name(), product.pnk(), product.retracted(),
                price, eligible ? product.incomeProfitTax() : null,
                eligible ? product.vatPayer() : null, eligible ? product.companyName() : null,
                new Calculated(price, commission, multiply(price, commission), purchase, transport,
                        advertising, advertising, null, turnoverTax, vat, profitTax, profitTax,
                        grossUnits, fbe.processingCostRon(),
                        fbe.returnCostRon(), fbe.withdrawalCostRon(), fbe.disposalCostRon(),
                        rates.returnRate(), refusalRate, warehousePreparation, refusalCost,
                        defectiveProductCost, null, geniusCost,
                        eligible ? settings.accountingCostPerUnitRon() : null,
                        eligible ? settings.employeeCostPerUnitRon() : null, miscellaneousCost,
                        transitFinancing, postDeliveryFinancing, replacementRate, replacementCost, inflationCost,
                        importVat, customsDuty, exposure, monthlyExposure, Stock.from(stock, currentLot)));
    }

    private static boolean eligible(boolean retracted, String pnk) {
        return !retracted && pnk != null && !pnk.isBlank();
    }

    private static BigDecimal categoryExposure(List<Product> products) {
        BigDecimal total = null;
        for (var product : products) {
            if (!eligible(product.retracted(), product.pnk())) continue;
            var calculated = product.calculated();
            var units = calculated.previousMonthGrossUnits();
            if (units == null) return null;
            var contribution = units == 0 ? BigDecimal.ZERO : calculated.previousMonthExposureRon();
            if (contribution == null) return null;
            total = total == null ? contribution : total.add(contribution);
        }
        return total;
    }

    private static BigDecimal transitBasis(Lot lot, BigDecimal purchase, BigDecimal transport) {
        if (lot == null || lot.method() == null) return null;
        return switch (lot.method()) {
            case "AIR" -> addKnown(purchase, transport);
            case "SEA", "RAIL", "TRUCK" -> purchase;
            default -> null;
        };
    }

    private static BigDecimal capitalCost(BigDecimal basis, BigDecimal monthlyRate,
                                          BigDecimal days, BigDecimal daysPerMonth) {
        if (monthlyRate == null) return null;
        if (monthlyRate.signum() == 0) return BigDecimal.ZERO;
        if (basis == null || days == null || days.signum() < 0 || daysPerMonth == null || daysPerMonth.signum() <= 0) {
            return null;
        }
        var months = days.divide(daysPerMonth, MathContext.DECIMAL128);
        double factor = StrictMath.expm1(StrictMath.log1p(monthlyRate.doubleValue()) * months.doubleValue());
        return Double.isFinite(factor) ? basis.multiply(BigDecimal.valueOf(factor), MathContext.DECIMAL128) : null;
    }

    private static BigDecimal addKnown(BigDecimal first, BigDecimal second) {
        return first == null || second == null ? null : first.add(second);
    }

    private static BigDecimal turnoverTax(String regime, BigDecimal price, CategorySettings settings) {
        if ("Profit".equalsIgnoreCase(regime)) return BigDecimal.ZERO;
        if (!"Venit".equalsIgnoreCase(regime) || price == null || settings.turnoverTaxVatRate() == null
                || settings.courierCostRon() == null || settings.incomeTaxRate() == null) return null;
        var netPrice = price.divide(BigDecimal.ONE.add(settings.turnoverTaxVatRate()), MathContext.DECIMAL128);
        return netPrice.add(settings.courierCostRon()).multiply(settings.incomeTaxRate());
    }

    private static BigDecimal multiply(BigDecimal first, BigDecimal second) {
        return first == null || second == null ? null : first.multiply(second);
    }

    private static String sortName(Product product) {
        return product.name() == null || product.name().isBlank() ? product.productCode() : product.name();
    }
}
