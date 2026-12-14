package ro.sellfluence.db;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Locale;
import java.util.Map;

import static java.math.BigDecimal.ONE;
import static java.math.BigDecimal.ZERO;
import static ro.sellfluence.db.StockCategoryReport.ForecastEstimate;
import static ro.sellfluence.db.StockCategoryReport.ForecastMarket;
import static ro.sellfluence.db.StockCategoryReport.MarketProduct;

/** Projects sales using only completed own months and published market observations. */
final class StockSalesForecast {
    private static final BigDecimal DEFAULT_ERROR = new BigDecimal("0.30");
    private static final BigDecimal GREEN_ERROR = new BigDecimal("0.20");
    private static final BigDecimal YELLOW_ERROR = new BigDecimal("0.40");
    private static final MarketProduct UNKNOWN_PRODUCT = new MarketProduct(null, null, null);

    record Projection(BigDecimal units, String basis) {}

    private final YearMonth current;
    private final Map<YearMonth, BigDecimal> history;
    private final ForecastMarket market;
    private final MarketProduct product;
    private final boolean freshMarket;
    private final BigDecimal recentOwnSales;
    private final int comparisons;
    private final BigDecimal historicalError;

    StockSalesForecast(YearMonth current, String pnk, ForecastMarket market, Map<YearMonth, BigDecimal> history) {
        this.current = current;
        this.history = history;
        this.market = market;
        this.product = pnk == null ? UNKNOWN_PRODUCT
                : market.products().getOrDefault(pnk.strip().toUpperCase(Locale.ROOT), UNKNOWN_PRODUCT);
        this.freshMarket = current.minusMonths(1).equals(market.marketAsOf())
                && market.recentMarketUnits() != null && market.recentMarketUnits().signum() >= 0
                && market.priorMarketUnits() != null && market.priorMarketUnits().signum() > 0;
        this.recentOwnSales = recentOwnAverage();
        var errors = new ArrayList<BigDecimal>();
        for (int i = 1; i <= 12; i++) {
            var month = current.minusMonths(i);
            var actual = history.get(month);
            var lastYear = history.get(month.minusYears(1));
            if (actual != null && lastYear != null) errors.add(actual.subtract(lastYear).abs());
        }
        this.comparisons = errors.size();
        if (comparisons >= 6) {
            errors.sort(BigDecimal::compareTo);
            int nearestRank = (4 * comparisons + 4) / 5;
            this.historicalError = errors.get(nearestRank - 1);
        } else {
            this.historicalError = null;
        }
    }

    private BigDecimal recentOwnAverage() {
        BigDecimal sum = ZERO;
        int known = 0;
        for (int i = 1; i <= 3; i++) {
            var sales = history.get(current.minusMonths(i));
            if (sales == null) continue;
            sum = sum.add(sales);
            known++;
        }
        return known < 2 ? null : divide(sum, BigDecimal.valueOf(known));
    }

    Projection project(YearMonth period, BigDecimal soldToDate, BigDecimal elapsed) {
        var lastYear = history.get(period.minusYears(1));
        if (lastYear == null && period.equals(current) && soldToDate != null && elapsed != null) return null;
        var units = lastYear != null ? lastYear : recentOwnSales;
        if (units == null) return null;
        String basis = lastYear != null ? "seasonal" : "recent_own";
        if (freshMarket && lastYear != null) {
            units = units.multiply(market.recentMarketUnits());
            if (product.shareFactor() != null && product.shareFactor().signum() > 0) {
                units = units.multiply(product.shareFactor());
            }
            units = divide(units, market.priorMarketUnits());
        }
        if (period.equals(current) && soldToDate != null) {
            var minimum = soldToDate.max(ZERO);
            if (elapsed != null) {
                var days = BigDecimal.valueOf(period.lengthOfMonth());
                units = minimum.add(divide(units.multiply(days.subtract(elapsed).max(ZERO)), days));
                basis = "seasonal_to_date";
            }
            units = units.max(minimum);
        }
        return new Projection(units, basis);
    }

    ForecastEstimate range(YearMonth period, BigDecimal point, BigDecimal minimum, String basis, boolean manual) {
        BigDecimal lower = point;
        BigDecimal upper = point;
        BigDecimal highDemand = point;
        String confidence = "red";
        if (manual) {
            confidence = "manual";
        } else if (point != null) {
            var nonnegative = point.max(ZERO);
            var error = historicalError == null ? nonnegative.multiply(DEFAULT_ERROR) : historicalError;
            var floor = minimum == null ? ZERO : minimum.max(ZERO);
            lower = nonnegative.subtract(error).max(floor);
            upper = nonnegative.add(error).max(floor);
            highDemand = upper.max(nonnegative.multiply(ONE.add(DEFAULT_ERROR)));
            if (comparisons >= 6 && freshMarket && basis.startsWith("seasonal")
                    && error.compareTo(nonnegative.multiply(GREEN_ERROR)) <= 0) {
                confidence = "green";
            } else if (comparisons >= 3 && error.compareTo(nonnegative.multiply(YELLOW_ERROR)) <= 0) {
                confidence = "yellow";
            }
        }
        return new ForecastEstimate(lower, upper, highDemand, confidence, basis, history.get(period.minusYears(1)),
                market.recentMarketUnits(), market.priorMarketUnits(), product.rank(), product.share(),
                market.marketAsOf() == null ? null : market.marketAsOf().toString());
    }

    private static BigDecimal divide(BigDecimal numerator, BigDecimal denominator) {
        return numerator.divide(denominator, 6, RoundingMode.HALF_UP);
    }
}
