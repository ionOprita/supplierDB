package ro.sellfluence.db;

import ro.sellfluence.db.ProfitCalculatorSettingsTable.CategorySettings;
import ro.sellfluence.support.Statistics;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/** Product metadata and reference values for the category profit calculator. */
public final class ProfitCalculatorTable {
    static final String STRIP_CHARACTERS = stripCharacters();

    private ProfitCalculatorTable() {
    }

    public record CategoryProduct(String productCode, String name, String pnk, boolean retracted,
                                  BigDecimal emagSalePriceRon, String incomeProfitTax, Boolean vatPayer,
                                  String companyName, BigDecimal emagCommission, Long previousMonthGrossUnits,
                                  BigDecimal productLengthMm, BigDecimal productWidthMm,
                                  BigDecimal productHeightMm, BigDecimal productWeightG) {
        public CategoryProduct(String productCode, String name, String pnk, boolean retracted) {
            this(productCode, name, pnk, retracted, null, null, null);
        }

        public CategoryProduct(String productCode, String name, String pnk, boolean retracted,
                               BigDecimal emagSalePriceRon, String incomeProfitTax, Boolean vatPayer) {
            this(productCode, name, pnk, retracted, emagSalePriceRon, incomeProfitTax, vatPayer,
                    null, null, null);
        }

        public CategoryProduct(String productCode, String name, String pnk, boolean retracted,
                               BigDecimal emagSalePriceRon, String incomeProfitTax, Boolean vatPayer,
                               String companyName, BigDecimal emagCommission, Long previousMonthGrossUnits) {
            this(productCode, name, pnk, retracted, emagSalePriceRon, incomeProfitTax, vatPayer,
                    companyName, emagCommission, previousMonthGrossUnits, null, null, null, null);
        }
    }

    public record ReturnRates(Double returnRate, Double refusalRate) {
    }

    /** Category products and calculation inputs from one database snapshot. */
    public record CategoryData(List<CategoryProduct> products, List<ProfitCalculatorFbeTariffTable.Tariff> tariffs,
                               Map<String, ReturnRates> returnRatesByPnk, CategorySettings settings,
                               Map<String, BigDecimal> replacementRatesByPnk,
                               Map<String, ProfitCalculatorStockTable.ProductStock> stockByProductCode) {
        public CategoryData {
            products = List.copyOf(products);
            tariffs = List.copyOf(tariffs);
            returnRatesByPnk = Map.copyOf(returnRatesByPnk);
            replacementRatesByPnk = Map.copyOf(replacementRatesByPnk);
            stockByProductCode = Map.copyOf(stockByProductCode);
        }

        public CategoryData(List<CategoryProduct> products, List<ProfitCalculatorFbeTariffTable.Tariff> tariffs,
                            Map<String, ReturnRates> returnRatesByPnk, CategorySettings settings,
                            Map<String, BigDecimal> replacementRatesByPnk) {
            this(products, tariffs, returnRatesByPnk, settings, replacementRatesByPnk, Map.of());
        }

        public CategoryData(List<CategoryProduct> products, List<ProfitCalculatorFbeTariffTable.Tariff> tariffs,
                            Map<String, ReturnRates> returnRatesByPnk, CategorySettings settings) {
            this(products, tariffs, returnRatesByPnk, settings, Map.of());
        }

        public CategoryData(List<CategoryProduct> products, List<ProfitCalculatorFbeTariffTable.Tariff> tariffs) {
            this(products, tariffs, Map.of());
        }

        public CategoryData(List<CategoryProduct> products, List<ProfitCalculatorFbeTariffTable.Tariff> tariffs,
                            Map<String, ReturnRates> returnRatesByPnk) {
            this(products, tariffs, returnRatesByPnk, CategorySettings.empty());
        }
    }

    static Map<String, ReturnRates> readReturnRates(Connection db, List<CategoryProduct> products,
                                                   YearMonth currentMonth) throws SQLException {
        var pnks = products.stream()
                .filter(product -> !product.retracted() && product.pnk() != null && !product.pnk().isBlank())
                .map(CategoryProduct::pnk)
                .collect(Collectors.toSet());
        if (pnks.isEmpty()) return Map.of();

        // Follow the central overview's rate populations, including its account and snapshot rules.
        var longStart = currentMonth.minusMonths(12);
        var shortStart = currentMonth.minusMonths(6);
        var orders = MonthlyUnitCounts.read(db, longStart, currentMonth, OrderQuantityTable.MONTHS_SQL, pnks);
        var returns = MonthlyUnitCounts.read(db, longStart, currentMonth, MonthlyUnitCounts.RETURN_SQL, pnks);
        var stornos = MonthlyUnitCounts.read(db, longStart, currentMonth, MonthlyUnitCounts.STORNO_SQL, pnks);

        var ratesByPnk = new LinkedHashMap<String, ReturnRates>();
        for (var pnk : pnks) {
            var rates = windowRates(shortStart, currentMonth, orders.get(pnk), returns.get(pnk), stornos.get(pnk));
            if (rates.exceedsThreshold()) {
                rates = windowRates(longStart, currentMonth, orders.get(pnk), returns.get(pnk), stornos.get(pnk));
            }
            ratesByPnk.put(pnk, new ReturnRates(rates.returnRate(), rates.refusalRate()));
        }
        return ratesByPnk;
    }

    private static WindowRates windowRates(YearMonth start, YearMonth end, Map<YearMonth, Integer> orders,
                                           Map<YearMonth, Integer> returns, Map<YearMonth, Integer> stornos) {
        var ordered = Statistics.sumOver(start, end, orders);
        var returned = Statistics.sumOver(start, end, returns);
        var storned = Statistics.sumOver(start, end, stornos);
        return new WindowRates(observedRate(storned, ordered), observedRate(returned, ordered),
                observedRate((long) storned - returned, ordered));
    }

    private static Double observedRate(long count, long ordered) {
        var estimate = Statistics.estimateRateOrNull(count, ordered, 0.95);
        return estimate == null ? null : estimate.rate();
    }

    private record WindowRates(Double stornoRate, Double returnRate, Double refusalRate) {
        boolean exceedsThreshold() {
            return aboveThreshold(stornoRate) || aboveThreshold(returnRate) || aboveThreshold(refusalRate);
        }

        private static boolean aboveThreshold(Double rate) {
            return rate != null && rate > 0.25;
        }
    }

    static List<CategoryProduct> getCategoryProducts(Connection db, String vendorGroup, String category,
                                                     YearMonth previousMonth) throws SQLException {
        Objects.requireNonNull(previousMonth, "previousMonth");
        var products = new ArrayList<CategoryProduct>();
        try (var statement = db.prepareStatement("""
                WITH selected_products AS (
                    SELECT p.product_code, p.name, p.emag_pnk, p.retracted,
                           p.emag_sale_price_ron, p.income_profit_tax, p.vat_payer, p.emag_commission,
                           p.product_length_mm, p.product_width_mm, p.product_height_mm, p.product_weight_g,
                           v.company_name
                    FROM product p
                    JOIN vendor v ON p.vendor = v.id
                    WHERE btrim(v.vendor_group, ?) = ? AND btrim(p.category, ?) = ?
                ), monthly_gross_units AS (
                    SELECT pio.part_number_key AS pnk,
                           CASE WHEN COUNT(pio.quantity) = COUNT(*)
                                THEN SUM(pio.quantity)::bigint END AS gross_units
                    FROM emag_order o
                    JOIN vendor seller ON seller.id = o.vendor_id
                    JOIN product_in_order pio ON pio.emag_order_surrogate_id = o.surrogate_id
                    WHERE o.status = 4 AND o.date >= ? AND o.date < ?
                      AND btrim(seller.vendor_group, ?) = ?
                      AND pio.part_number_key IN (SELECT emag_pnk FROM selected_products)
                    GROUP BY pio.part_number_key
                )
                SELECT p.*,
                       CASE WHEN units.pnk IS NULL THEN 0::bigint ELSE units.gross_units END
                           AS previous_month_gross_units
                FROM selected_products p
                LEFT JOIN monthly_gross_units units ON units.pnk = p.emag_pnk
                """)) {
            statement.setString(1, STRIP_CHARACTERS);
            statement.setString(2, vendorGroup);
            statement.setString(3, STRIP_CHARACTERS);
            statement.setString(4, category);
            // API dates are Romanian local timestamps, stored without a time zone.
            statement.setTimestamp(5, Timestamp.valueOf(previousMonth.atDay(1).atStartOfDay()));
            statement.setTimestamp(6, Timestamp.valueOf(previousMonth.plusMonths(1).atDay(1).atStartOfDay()));
            statement.setString(7, STRIP_CHARACTERS);
            statement.setString(8, vendorGroup);
            try (var result = statement.executeQuery()) {
                while (result.next()) {
                    products.add(new CategoryProduct(result.getString("product_code"), result.getString("name"),
                            result.getString("emag_pnk"), result.getBoolean("retracted"),
                            result.getBigDecimal("emag_sale_price_ron"), result.getString("income_profit_tax"),
                            result.getObject("vat_payer", Boolean.class), result.getString("company_name"),
                            result.getBigDecimal("emag_commission"),
                            result.getObject("previous_month_gross_units", Long.class),
                            result.getBigDecimal("product_length_mm"), result.getBigDecimal("product_width_mm"),
                            result.getBigDecimal("product_height_mm"), result.getBigDecimal("product_weight_g")));
                }
            }
        }
        return products;
    }

    private static String stripCharacters() {
        // Selector options use String.strip(); PostgreSQL's default btrim only removes spaces.
        var characters = new StringBuilder();
        for (int codePoint = 0; codePoint <= Character.MAX_CODE_POINT; codePoint++) {
            if (Character.isWhitespace(codePoint)) characters.appendCodePoint(codePoint);
        }
        return characters.toString();
    }
}
