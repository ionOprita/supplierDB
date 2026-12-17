package ro.sellfluence.api;

import com.google.gson.Gson;
import ro.sellfluence.db.AdsCampaignTable.AdsAdsetTableData;
import ro.sellfluence.db.AdsCampaignTable.AdsCampaignTableData;
import ro.sellfluence.db.AdsCampaignTable.AdsKeywordTableData;
import ro.sellfluence.db.AdsCampaignTable.AdsSearchPhraseTableData;
import ro.sellfluence.db.AdsCampaignTable.AdsTargetedProductTableData;
import ro.sellfluence.db.AdsReportPeriod;
import ro.sellfluence.db.EmagMirrorDB;
import ro.sellfluence.db.GMV;
import ro.sellfluence.db.OffersTable.ProductHotness;
import ro.sellfluence.db.OffersTable.ProductVisits;
import ro.sellfluence.db.OverviewTable.OverviewData;
import ro.sellfluence.db.OverviewTable.RangeData;
import ro.sellfluence.db.GMVDashboardTable.GMVDashboardData;
import ro.sellfluence.db.Vendor;
import ro.sellfluence.db.EmagMirrorDB.ReturnStornoOrderDetail;
import ro.sellfluence.db.ProductTable.ProductInfo;
import ro.sellfluence.db.ProductTable.ProductWithVendor;
import ro.sellfluence.db.ProductPerformanceTable.DailyAdset;
import ro.sellfluence.db.ProductPerformanceSource;
import ro.sellfluence.db.ProductPerformanceSource.ProductSales;
import ro.sellfluence.db.ProductPerformanceSource.ReviewHistory;
import ro.sellfluence.db.ProductPerformanceHistoryTable.Observation;
import ro.sellfluence.db.Task;
import ro.sellfluence.db.TaskHistory;
import ro.sellfluence.support.DoubleWindow;
import ro.sellfluence.support.Statistics;
import ro.sellfluence.support.Statistics.Estimate;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.Clock;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.Map;
import java.util.logging.Logger;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static java.math.RoundingMode.HALF_EVEN;
import static java.util.logging.Level.SEVERE;
import static ro.sellfluence.api.API.ProductForFrontend.nameComparator;
import static ro.sellfluence.db.ProductTable.ProductInfo.nameComparatorString;

/**
 * The API for the frontend.
 */
public class API {

    private final EmagMirrorDB mirrorDB;

    private static final Gson gson = new Gson();
    private static final Logger logger = Logger.getLogger(API.class.getName());

    public API(EmagMirrorDB db) {
        mirrorDB = db;
    }

    /** Current-month ordered and returned product quantities using the Romanian business calendar. */
    public OverviewData getOverview() throws SQLException {
        return getOverview(null);
    }

    /** Product quantities for a completed month, or through today for the current month. */
    public OverviewData getOverview(YearMonth month) throws SQLException {
        return mirrorDB.getOverview(overviewThroughDate(month, Clock.systemUTC()));
    }

    public RangeData getOverviewRange(LocalDate from, LocalDate to) throws SQLException {
        var today = overviewDate(Clock.systemUTC());
        validateOverviewRange(from, to, today);
        return mirrorDB.getOverviewRange(from, to, today);
    }

    static void validateOverviewRange(LocalDate from, LocalDate to, LocalDate today) {
        if (from == null || to == null || from.getYear() < 1 || to.getYear() > 9999
                || from.isAfter(to) || to.isAfter(today) || ChronoUnit.DAYS.between(from, to) >= 366) {
            throw new IllegalArgumentException("Choose a date range of up to 366 days, ending no later than today.");
        }
    }

    /** Recalculate VAT-inclusive company GMV from current order data without storing it. */
    public GMVDashboardData getGMVDashboard() throws SQLException {
        return getGMVDashboard(null);
    }

    public GMVDashboardData getGMVDashboard(YearMonth month) throws SQLException {
        return mirrorDB.getGMVDashboard(overviewThroughDate(month, Clock.systemUTC()));
    }

    static LocalDate overviewDate(Clock clock) {
        return LocalDate.now(clock.withZone(ZoneId.of("Europe/Bucharest")));
    }

    static LocalDate overviewThroughDate(YearMonth month, Clock clock) {
        var today = overviewDate(clock);
        var currentMonth = YearMonth.from(today);
        var requestedMonth = month == null ? currentMonth : month;
        if (requestedMonth.getYear() < 1 || requestedMonth.getYear() > 9999) {
            throw new IllegalArgumentException("Dashboard month must have a year between 0001 and 9999.");
        }
        if (requestedMonth.isAfter(currentMonth)) {
            throw new IllegalArgumentException("Dashboard month must not be in the future.");
        }
        return requestedMonth.equals(currentMonth) ? today : requestedMonth.atEndOfMonth();
    }

    /** Compute an inclusive period on demand, or return empty when the product does not exist. */
    public Optional<GMVPeriodResponse> getGMVForPeriod(String productCode, LocalDate startDate, LocalDate endDate)
            throws SQLException {
        if (productCode == null || productCode.isBlank()) return Optional.empty();
        if (mirrorDB.readProduct(productCode).isEmpty()) return Optional.empty();
        var breakdown = mirrorDB.computeGMVBreakdownForProduct(productCode, startDate, endDate);
        return Optional.of(GMVPeriodResponse.create(productCode, startDate, endDate, breakdown));
    }

    /** Decimal text preserves the exact amount when the response is consumed by JavaScript. */
    public record GMVPeriodResponse(String productCode, String startDate, String endDate, String gmv,
                                    List<GMVContributionResponse> contributions) {
        public GMVPeriodResponse {
            contributions = List.copyOf(contributions);
        }

        public GMVPeriodResponse(String productCode, String startDate, String endDate, String gmv) {
            this(productCode, startDate, endDate, gmv, List.of());
        }

        static GMVPeriodResponse create(String productCode, LocalDate startDate, LocalDate endDate, BigDecimal gmv) {
            return new GMVPeriodResponse(productCode, startDate.toString(), endDate.toString(),
                    gmv.setScale(2, HALF_EVEN).toPlainString());
        }

        static GMVPeriodResponse create(String productCode, LocalDate startDate, LocalDate endDate,
                                       GMV.Breakdown breakdown) {
            return new GMVPeriodResponse(productCode, startDate.toString(), endDate.toString(),
                    breakdown.total().setScale(2, HALF_EVEN).toPlainString(),
                    breakdown.contributions().stream().map(GMVContributionResponse::create).toList());
        }
    }

    public record GMVContributionResponse(String orderId, String orderDate, String status, long quantity,
                                          String unitPrice, String gmv, String sellerVoucherAdjustment) {
        public GMVContributionResponse(String orderId, String orderDate, String status, long quantity,
                                       String unitPrice, String gmv) {
            this(orderId, orderDate, status, quantity, unitPrice, gmv, "0.00");
        }

        static GMVContributionResponse create(GMV.Contribution contribution) {
            var source = contribution.source();
            var status = source.orderStatus() == 4 ? "Finalized"
                    : contribution.quantity() < 0 ? "Storno deduction"
                    : contribution.quantity() == 0 ? "Storno" : "Remaining after storno";
            return new GMVContributionResponse(source.orderId(), source.orderDate().toString(), status,
                    contribution.quantity(), source.price().setScale(2, HALF_EVEN).toPlainString(),
                    contribution.amount().setScale(2, HALF_EVEN).toPlainString(),
                    contribution.sellerVoucherAdjustment().setScale(2, HALF_EVEN).toPlainString());
        }
    }

    public ProductPerformanceOptions.Response getProductPerformanceOptions() throws SQLException {
        return ProductPerformanceOptions.create(mirrorDB.getAllVendors(), mirrorDB.readProducts());
    }

    public ProfitCalculatorOptions.Response getProfitCalculatorOptions() throws SQLException {
        return ProfitCalculatorOptions.create(mirrorDB.readVendorGroupCategories());
    }

    public ProfitCalculatorCategory.Response getProfitCalculatorCategory(String vendorGroup, String category)
            throws SQLException {
        return getProfitCalculatorCategory(vendorGroup, category, Clock.systemUTC());
    }

    ProfitCalculatorCategory.Response getProfitCalculatorCategory(String vendorGroup, String category, Clock clock)
            throws SQLException {
        var data = mirrorDB.readProfitCalculatorCategoryData(vendorGroup, category, overviewDate(clock));
        return ProfitCalculatorCategory.create(vendorGroup, category, data);
    }

    public ProfitCalculatorCategory.Response previewProfitCalculatorCategory(ProfitCalculatorOverrides.Request request)
            throws SQLException {
        return previewProfitCalculatorCategory(request, Clock.systemUTC());
    }

    ProfitCalculatorCategory.Response previewProfitCalculatorCategory(
            ProfitCalculatorOverrides.Request request, Clock clock) throws SQLException {
        var data = mirrorDB.readProfitCalculatorCategoryData(request.vendorGroup(), request.category(), overviewDate(clock));
        return ProfitCalculatorCategory.preview(request.vendorGroup(), request.category(), data, request.changes());
    }

    static YearMonth profitCalculatorPreviousMonth(Clock clock) {
        return YearMonth.from(overviewDate(clock)).minusMonths(1);
    }

    public void saveProfitCalculatorOverrides(ProfitCalculatorOverrides.Request request) throws SQLException {
        mirrorDB.saveProfitCalculatorOverrides(request.changes());
    }

    public ProfitCalculatorFbeTariffs.Response getProfitCalculatorFbeTariffs() throws SQLException {
        return new ProfitCalculatorFbeTariffs.Response(mirrorDB.readProfitCalculatorFbeTariffs());
    }

    public void saveProfitCalculatorFbeTariffs(ProfitCalculatorFbeTariffs.Request request) throws SQLException {
        mirrorDB.saveProfitCalculatorFbeTariffs(request.changes());
    }

    public ProfitCalculatorSettings.Response getProfitCalculatorSettings(String vendorGroup) throws SQLException {
        return getProfitCalculatorSettings(vendorGroup, Clock.systemUTC());
    }

    public ProfitCalculatorSettings.Response getProfitCalculatorSettings(String vendorGroup, Clock clock) throws SQLException {
        var group = ProfitCalculatorSettings.requireGroup(vendorGroup);
        var previousMonth = profitCalculatorPreviousMonth(clock);
        return ProfitCalculatorSettings.create(group, previousMonth, mirrorDB.readProfitCalculatorSettings(group, previousMonth));
    }

    public void saveProfitCalculatorSettings(ProfitCalculatorSettings.Request request) throws SQLException {
        mirrorDB.saveProfitCalculatorSettings(request.change());
    }

    public ProfitCalculatorSharedSettings.Response getProfitCalculatorSharedSettings() throws SQLException {
        var settings = mirrorDB.readProfitCalculatorSharedSettings();
        var rate = settings.turnoverTaxVatRate();
        return new ProfitCalculatorSharedSettings.Response(settings.revision(), rate == null ? null : rate.toPlainString());
    }

    public void saveProfitCalculatorSharedSettings(ProfitCalculatorSharedSettings.Request request) throws SQLException {
        mirrorDB.saveProfitCalculatorSharedSettings(request.expectedRevision(), request.turnoverTaxVatRate());
    }

    public String getProfitCalculatorSimulation() throws SQLException {
        return mirrorDB.readProfitCalculatorSimulation();
    }

    public void updateProfitCalculatorSimulation(String changes) throws SQLException {
        mirrorDB.updateProfitCalculatorSimulation(changes);
    }

    /** Retained compatibility endpoint for the most recent rolling observation. */
    public Optional<ProductVisits> getProductVisits(UUID vendorId, String productCode)
            throws SQLException {
        if (vendorId == null || productCode == null || productCode.isBlank()) return Optional.empty();
        var vendors = mirrorDB.getAllVendors();
        var product = mirrorDB.readProduct(productCode)
                .flatMap(info -> ProductPerformanceOptions.resolve(vendors, info, vendorId, productCode));
        if (product.isEmpty()) return Optional.empty();
        return Optional.of(mirrorDB.getLatestProductVisits(vendorId, product.get().pnk(), overviewDate(Clock.systemUTC())));
    }

    public TaskHistory.HistoryPage getTaskHistory(String taskName, String status,
            LocalDate from, LocalDate to, int page, int pageSize) throws SQLException {
        return mirrorDB.getTaskHistory(taskName, status, from, to, page, pageSize);
    }

    public List<TaskHistory.CollectionDay> getOfferCollectionDays(
            String taskName, LocalDate from, LocalDate to) throws SQLException {
        return mirrorDB.getOfferCollectionDays(taskName, from, to, overviewDate(Clock.systemUTC()));
    }

    public Optional<ProductPerformanceData.Response> getProductPerformance(UUID vendorId, String productCode)
            throws SQLException {
        return getProductPerformance(vendorId, productCode, ProductPerformanceData.Period.FOURTEEN_DAYS);
    }

    public Optional<ProductPerformanceData.Response> getProductPerformance(
            UUID vendorId, String productCode, ProductPerformanceData.Period period) throws SQLException {
        if (vendorId == null || productCode == null || productCode.isBlank()) return Optional.empty();
        var vendors = mirrorDB.getAllVendors();
        var product = mirrorDB.readProduct(productCode)
                .flatMap(info -> ProductPerformanceOptions.resolve(vendors, info, vendorId, productCode));
        if (product.isEmpty()) return Optional.empty();
        // Ownership is checked before any report source is queried.
        return Optional.of(buildProductPerformance(mirrorDB, product.orElseThrow(), vendorId, productCode,
                period, Clock.systemUTC()));
    }

    static ProductPerformanceData.Response buildProductPerformance(ProductPerformanceSource source,
            ProductPerformanceData.Product metadata, UUID vendorId, String productCode,
            ProductPerformanceData.Period period, Clock clock) throws SQLException {
        var today = overviewDate(clock);
        var snapshots = metadata.pnk() == null ? List.<DailyAdset>of()
                : source.getProductPerformanceAdsets(vendorId, metadata.pnk());
        var history = source.getProductPerformanceHistory(vendorId, productCode).stream()
                .filter(observation -> "organic".equals(observation.domain()) || "ads".equals(observation.domain()))
                .toList();
        var reviews = metadata.pnk() == null ? ReviewHistory.empty()
                : source.getProductPerformanceReviews(metadata.pnk(), null, today);
        // Imported blank corrections supersede earlier values but do not establish activity.
        var firstActivity = Stream.of(
                        source.getFirstProductPerformanceActivity(vendorId, productCode, metadata.pnk()).stream(),
                        snapshots.stream().map(snapshot -> snapshot.key().reportDate()),
                        history.stream().filter(Observation::hasMetricValues).map(Observation::observationDate),
                        reviews.days().keySet().stream())
                .flatMap(Function.identity()).min(LocalDate::compareTo);
        var periods = ProductPerformancePeriods.create(period, firstActivity.orElse(null), today);
        var periodEnds = new TreeMap<LocalDate, LocalDate>();
        var snapshotDates = new HashSet<LocalDate>();
        var missedCloseFallbackDates = new HashSet<LocalDate>();
        for (var interval : periods) {
            var end = interval.endDate();
            periodEnds.put(interval.startDate(), end);
            if (interval.provisional()) continue;
            snapshotDates.add(end);
            var nextDay = end.plusDays(1);
            if (nextDay.isBefore(today)) {
                missedCloseFallbackDates.add(nextDay);
                snapshotDates.add(nextDay);
            }
        }
        if (periods.isEmpty()) {
            return ProductPerformanceData.createNativeReport(metadata, periods, List.of(), List.of(), Map.of(),
                    Map.of(), Map.of(), Map.of(), Map.of(), missedCloseFallbackDates, reviews);
        }
        var firstDay = periodEnds.firstKey();
        var adsReportDates = source.getProductPerformanceAdsReportDates(vendorId, firstDay, today);
        var offers = source.getProductPerformanceOffers(vendorId, metadata.pnk(), firstDay, today);
        var gmvByPeriod = new HashMap<>(source.getObservedGMVForProductPeriods(vendorId, productCode, periodEnds));
        var productSales = metadata.pnk() == null ? Map.<LocalDate, ProductSales>of()
                : source.getProductPerformanceSales(vendorId, metadata.pnk(), periodEnds);
        var totalSalesByPeriod = new HashMap<LocalDate, BigDecimal>();
        var ordersByPeriod = new HashMap<LocalDate, Long>();
        for (var interval : periods) {
            var start = interval.startDate();
            var sale = productSales.get(start);
            if (sale != null) {
                ordersByPeriod.put(start, sale.units());
                totalSalesByPeriod.put(start, sale.netSales());
            } else if (!interval.provisional() && metadata.pnk() != null) {
                ordersByPeriod.put(start, 0L);
                totalSalesByPeriod.put(start, BigDecimal.ZERO.setScale(2));
            }
            if (!interval.provisional()) {
                gmvByPeriod.putIfAbsent(start, BigDecimal.ZERO.setScale(2));
            }
        }
        Map<LocalDate, ProductVisits> visitsByDate = snapshotDates.isEmpty() ? Map.of()
                : source.getProductVisitsForDates(vendorId, metadata.pnk(), snapshotDates);
        Map<LocalDate, ProductHotness> hotnessByDate = snapshotDates.isEmpty() ? Map.of()
                : source.getProductHotnessForDates(vendorId, metadata.pnk(), snapshotDates);
        var nativeReport = ProductPerformanceData.createNativeReport(metadata, periods, snapshots, offers, gmvByPeriod,
                ordersByPeriod, visitsByDate, totalSalesByPeriod, hotnessByDate, missedCloseFallbackDates, reviews);
        return ProductPerformanceHistory.apply(ProductPerformanceData.omitEmptyPreview(nativeReport), history, adsReportDates, offers);
    }

    record ProductForFrontend(String name, String id) {
        public static final Comparator<ProductForFrontend> nameComparator = Comparator.comparing(ProductForFrontend::name, nameComparatorString);
    }

    record CachedDailyAmounts(LocalDateTime lastRead, Map<LocalDate, Integer> cachedData) {
    }

    private static final Map<String, CachedDailyAmounts> cachedDailyOrders = new HashMap<>();
    private static final Map<String, CachedDailyAmounts> cachedDailyStorno = new HashMap<>();
    private static final Map<String, CachedDailyAmounts> cachedDailyReturns = new HashMap<>();

    public record CountByDate(LocalDate date, int count) {
    }

    public record ValueByDate(LocalDate date, double value) {
    }

    public record SmoothedRateByDate(LocalDate date,
                                     long soldQty,
                                     long returnedQty,
                                     Double rawRate,
                                     double smoothedRate,
                                     boolean reliable) {
    }

    public record CurrentMonthRatesRow(String name, String pnk, Double returnRate, Double stornoRate) {
    }

    private interface Retriever<T, V> {
        V retrieve(T t) throws SQLException;
    }

    /**
     * Retrieves a list of products from the database and returns it as a JSON string.
     * Each product includes its name and product code.
     * In case of a database access error, the method returns null.
     *
     * @return a JSON string representing a list of products, or null if a database error occurs.
     */
    public String getProducts() {
        try {
            var productList = mirrorDB.readProducts().stream()
                    .map(it -> new ProductForFrontend(it.name(), it.productCode()))
                    .sorted(nameComparator)
                    .toList();
            return gson.toJson(productList);
        } catch (SQLException e) {
            return null;
        }
    }

    public record AdsVendor(UUID vendorId, String name, String account) {
    }

    public record AdsVendors(List<AdsVendor> vendors, UUID defaultVendorId) {
    }

    public AdsVendors getAdsVendors() {
        try {
            return adsVendorOptions(mirrorDB.getAdsVendors());
        } catch (SQLException e) {
            logger.log(SEVERE, "Failed to load ads vendors.", e);
            return null;
        }
    }

    static AdsVendors adsVendorOptions(List<Vendor> vendors) {
        var options = vendors.stream()
                .sorted(Comparator.comparing(Vendor::name, Comparator.nullsLast(String::compareTo))
                        .thenComparing(Vendor::account, Comparator.nullsLast(String::compareTo))
                        .thenComparing(Vendor::id))
                .map(vendor -> new AdsVendor(vendor.id(), vendor.name(), vendor.account()))
                .toList();
        var defaultVendorId = options.stream()
                .filter(vendor -> "sellfusion".equals(vendor.account()))
                .map(AdsVendor::vendorId)
                .findFirst()
                .orElse(options.isEmpty() ? null : options.getFirst().vendorId());
        return new AdsVendors(options, defaultVendorId);
    }

    public List<String> getAdsCampaignReportDates(UUID vendorId) {
        try {
            return mirrorDB.getAdsCampaignReportDates(vendorId).stream()
                    .map(LocalDate::toString)
                    .toList();
        } catch (SQLException e) {
            logger.log(SEVERE, "Failed to load ads campaign report dates.", e);
            return null;
        }
    }

    public AdsCampaignTableData getAdsCampaignsByReportDate(UUID vendorId, LocalDate reportDate) {
        try {
            return mirrorDB.getAdsCampaignsByReportDate(vendorId, reportDate);
        } catch (SQLException e) {
            logger.log(SEVERE, "Failed to load ads campaigns for report date " + reportDate + ".", e);
            return null;
        }
    }

    public AdsCampaignTableData getAdsCampaigns(UUID vendorId, AdsReportPeriod period) {
        try {
            return mirrorDB.getAdsCampaigns(vendorId, period);
        } catch (SQLException e) {
            logger.log(SEVERE, "Failed to load ads campaigns for report period " + period.label() + ".", e);
            return null;
        }
    }

    public List<String> getAdsAdsetReportDates(UUID vendorId, int campaignId) {
        try {
            return mirrorDB.getAdsAdsetReportDates(vendorId, campaignId).stream()
                    .map(LocalDate::toString)
                    .toList();
        } catch (SQLException e) {
            logger.log(SEVERE, "Failed to load ads adset report dates for campaign " + campaignId + ".", e);
            return null;
        }
    }

    public AdsAdsetTableData getAdsAdsetsByReportDate(UUID vendorId, int campaignId, LocalDate reportDate) {
        try {
            return mirrorDB.getAdsAdsetsByReportDate(vendorId, campaignId, reportDate);
        } catch (SQLException e) {
            logger.log(SEVERE, "Failed to load ads adsets for campaign " + campaignId + " and report date " + reportDate + ".", e);
            return null;
        }
    }

    public AdsAdsetTableData getAdsAdsets(UUID vendorId, int campaignId, AdsReportPeriod period) {
        try {
            return mirrorDB.getAdsAdsets(vendorId, campaignId, period);
        } catch (SQLException e) {
            logger.log(SEVERE, "Failed to load ads adsets for campaign " + campaignId
                    + " and report period " + period.label() + ".", e);
            return null;
        }
    }

    public AdsSearchPhraseTableData getAdsSearchPhrases(UUID vendorId, int campaignId, int adsetId, LocalDate reportDate) {
        try {
            return mirrorDB.getAdsSearchPhrases(vendorId, campaignId, adsetId, reportDate);
        } catch (SQLException e) {
            logger.log(SEVERE, "Failed to load ads search phrases for campaign " + campaignId
                    + ", adset " + adsetId + ", and report date " + reportDate + ".", e);
            return null;
        }
    }

    public AdsSearchPhraseTableData getAdsSearchPhrases(UUID vendorId, int campaignId, int adsetId, AdsReportPeriod period) {
        try {
            return mirrorDB.getAdsSearchPhrases(vendorId, campaignId, adsetId, period);
        } catch (SQLException e) {
            logger.log(SEVERE, "Failed to load ads search phrases for campaign " + campaignId
                    + ", adset " + adsetId + ", and report period " + period.label() + ".", e);
            return null;
        }
    }

    public AdsTargetedProductTableData getAdsTargetedProducts(UUID vendorId, int campaignId, int adsetId, LocalDate reportDate) {
        try {
            return mirrorDB.getAdsTargetedProducts(vendorId, campaignId, adsetId, reportDate);
        } catch (SQLException e) {
            logger.log(SEVERE, "Failed to load ads targeted products for campaign " + campaignId
                    + ", adset " + adsetId + ", and report date " + reportDate + ".", e);
            return null;
        }
    }

    public AdsTargetedProductTableData getAdsTargetedProducts(UUID vendorId, int campaignId, int adsetId, AdsReportPeriod period) {
        try {
            return mirrorDB.getAdsTargetedProducts(vendorId, campaignId, adsetId, period);
        } catch (SQLException e) {
            logger.log(SEVERE, "Failed to load ads targeted products for campaign " + campaignId
                    + ", adset " + adsetId + ", and report period " + period.label() + ".", e);
            return null;
        }
    }

    public AdsKeywordTableData getAdsKeywords(UUID vendorId, int campaignId, int adsetId, LocalDate reportDate) {
        try {
            return mirrorDB.getAdsKeywords(vendorId, campaignId, adsetId, reportDate);
        } catch (SQLException e) {
            logger.log(SEVERE, "Failed to load ads keywords for campaign " + campaignId
                    + ", adset " + adsetId + ", and report date " + reportDate + ".", e);
            return null;
        }
    }

    public AdsKeywordTableData getAdsKeywords(UUID vendorId, int campaignId, int adsetId, AdsReportPeriod period) {
        try {
            return mirrorDB.getAdsKeywords(vendorId, campaignId, adsetId, period);
        } catch (SQLException e) {
            logger.log(SEVERE, "Failed to load ads keywords for campaign " + campaignId
                    + ", adset " + adsetId + ", and report period " + period.label() + ".", e);
            return null;
        }
    }

    public List<ValueByDate> getRRR(String id) {
        var orders = getOrders(id);
        var startDate = orders.getFirst().date();
        var endDate = orders.getLast().date();
        var returns = getReturns(id);
        if (returns.getFirst().date().isAfter(startDate)) {
            startDate = returns.getFirst().date();
        }
        if (returns.getLast().date().isBefore(endDate)) {
            endDate = returns.getLast().date();
        }
        var ordersByDate = orders.stream().collect(Collectors.toMap(CountByDate::date, CountByDate::count));
        var returnsByDate = returns.stream().collect(Collectors.toMap(CountByDate::date, CountByDate::count));
        var orderWindow = new DoubleWindow(90);
        var returnWindow = new DoubleWindow(90);
        var date = startDate;
        var result = new ArrayList<ValueByDate>();
        while (!date.isAfter(endDate)) {
            orderWindow.add(ordersByDate.get(date));
            returnWindow.add(returnsByDate.get(date));
            if (orderWindow.isFull() && returnWindow.isFull()) {
                result.add(new ValueByDate(date, returnWindow.getSum() / orderWindow.getSum()));
            }
            date = date.plusDays(1);
        }
        return result;
    }

    /**
     * Return the rolling return rate for a product.
     *
     * @param id of the product.
     * @return The computed RRR both raw and smoothed.
     */
    public List<SmoothedRateByDate> getCohortSmoothedRRR(String id) {
        try {
            //TODO: Figure out if the parameters are appropriate.
            return mirrorDB.getCohortSmoothedRollingReturnRate(id, 90, 90, 100, 20).stream()
                    .map(it -> new SmoothedRateByDate(
                            it.date(),
                            it.soldQty(),
                            it.returnedQty(),
                            it.rawRate(),
                            it.smoothedRate(),
                            it.reliable()
                    ))
                    .toList();
        } catch (SQLException e) {
            logger.log(SEVERE, "Failed to compute cohort smoothed RRR for product " + id, e);
            return null;
        }
    }

    /**
     * Retrieves the order counts by date for a given product ID, within the past 12 months.
     * The result is returned as a JSON string containing a list of date-count pairs.
     *
     * @param id the product ID for which the order counts are to be retrieved.
     * @return a JSON string representation of order counts by date
     */
    public List<CountByDate> getOrders(String id) {
        return getCountById(id, cachedDailyOrders, mirrorDB::countOrdersByDayForProduct);
    }

    /**
     * Retrieves the number of storno orders by date for a given product ID, within the past 12 months.
     * The result is returned as a JSON string containing a list of date-count pairs.
     *
     * @param id the product ID for which the order counts are to be retrieved.
     * @return a JSON string representation of order counts by date
     */
    public List<CountByDate> getStorno(String id) {
        return getCountById(id, cachedDailyStorno, mirrorDB::countStornoByDayForProduct);
    }

    /**
     * Retrieves the number of returns by date for a given product ID, within the past 12 months.
     * The result is returned as a JSON string containing a list of date-count pairs.
     *
     * @param id the product ID for which the order counts are to be retrieved.
     * @return a JSON string representation of order counts by date
     */
    public List<CountByDate> getReturns(String id) {
        return getCountById(id, cachedDailyReturns, mirrorDB::countReturnByDayForProduct);
    }

    /**
     * Retrieves the count of the orders by month for all products, within the past 2 years.
     *
     * @return map from product to map of month to the storno count.
     * @throws SQLException on database error.
     */
    public Map<ProductWithVendor, Map<YearMonth, Integer>> getOrdersByProductAndMonth() throws SQLException {
        var result = new LinkedHashMap<ProductWithVendor, Map<YearMonth, Integer>>();
        var products = mirrorDB.readProductsWithVendor().stream()
                .sorted(ProductWithVendor.nameComparator)
                .toList();
        var end = YearMonth.now();
        var month = end.minusYears(2);
        while (month.isBefore(end)) {
            var ordersByMonth = mirrorDB.countOrdersByMonth(month);
            for (ProductWithVendor product : products) {
                var map = result.computeIfAbsent(product, _ -> new HashMap<>());
                map.put(month, ordersByMonth.getOrDefault(product.pnk(), 0));
            }
            month = month.plusMonths(1);
        }
        return result;
    }

    public record MonthStats(int orderCount, int returnCount, int stornoCount, int refusedCount, Estimate returnRate,
                             Estimate stornoRate, Estimate refusedRate) {
    }

    private record MonthCountMaps(
            Map<String, Map<YearMonth, Integer>> ordersByKey,
            Map<String, Map<YearMonth, Integer>> returnsByKey,
            Map<String, Map<YearMonth, Integer>> stornoByKey
    ) {
    }

    /**
     * Get statistics for each month in [startMonth, endMonth), aggregating over the preceding {@code aggregateMonths}.
     *
     * @param aggregateMonths number of months over which to aggregate the sale values.
     * @param confidenceLevel
     * @param startMonth first month for which to return an aggregated statistic.
     * @param endMonth first month after the returned range.
     * @return map from product to map of month to the monthly statistics.
     * @throws SQLException on database error.
     */
    public Map<ProductWithVendor, Map<YearMonth, MonthStats>> getMonthStats(YearMonth startMonth, YearMonth endMonth, int aggregateMonths, double confidenceLevel) throws SQLException {
        if (aggregateMonths <= 0) {
            throw new IllegalArgumentException("aggregateMonths must be > 0");
        }
        var products = mirrorDB.readProductsWithVendor().stream()
                .sorted(ProductWithVendor.nameComparator)
                .toList();
        var aggregateStartMonth = startMonth.minusMonths(aggregateMonths);
        return buildMonthStats(
                products,
                ProductWithVendor::pnk,
                getMonthCountMaps(aggregateStartMonth, endMonth),
                startMonth,
                endMonth,
                aggregateMonths,
                confidenceLevel
        );
    }

    public Map<String, Map<YearMonth, MonthStats>> getMonthStatsByCategory(YearMonth startMonth,
                                                                            YearMonth endMonth,
                                                                            int aggregateMonths,
                                                                            double confidenceLevel) throws SQLException {
        if (aggregateMonths <= 0) {
            throw new IllegalArgumentException("aggregateMonths must be > 0");
        }
        var products = mirrorDB.readProducts().stream()
                .sorted(ProductInfo.nameComparator)
                .toList();
        var aggregateStartMonth = startMonth.minusMonths(aggregateMonths);
        var countsByProduct = getMonthCountMaps(aggregateStartMonth, endMonth);
        var countsByCategory = new MonthCountMaps(
                aggregateCountsByCategory(products, countsByProduct.ordersByKey()),
                aggregateCountsByCategory(products, countsByProduct.returnsByKey()),
                aggregateCountsByCategory(products, countsByProduct.stornoByKey())
        );
        var categories = products.stream()
                .map(product -> normalizeCategory(product.category()))
                .distinct()
                .sorted(String.CASE_INSENSITIVE_ORDER)
                .toList();
        return buildMonthStats(
                categories,
                Function.identity(),
                countsByCategory,
                startMonth,
                endMonth,
                aggregateMonths,
                confidenceLevel
        );
    }

    public List<ReturnStornoOrderDetail> orderDetails(String pnk, YearMonth month) throws SQLException {
        return mirrorDB.getOrderDetails(pnk, month);
    }

    /**
     * Retrieves the count of the storno by month for all products, within the past 2 years.
     *
     * @return map from product to map of month to the storno count.
     * @throws SQLException on database error.
     */
    public Map<ProductWithVendor, Map<YearMonth, Integer>> getStornoByProductAndMonth() throws SQLException {
        var result = new LinkedHashMap<ProductWithVendor, Map<YearMonth, Integer>>();
        var products = mirrorDB.readProductsWithVendor().stream()
                .sorted(ProductWithVendor.nameComparator)
                .toList();
        var endExclusive = YearMonth.now().plusMonths(1);
        var month = endExclusive.minusYears(2);
        while (month.isBefore(endExclusive)) {
            var storno = mirrorDB.countStornoByMonth(month);
            for (ProductWithVendor product : products) {
                var map = result.computeIfAbsent(product, _ -> new HashMap<>());
                map.put(month, storno.getOrDefault(product.pnk(), 0));
            }
            month = month.plusMonths(1);
        }
        return result;
    }

    public List<ReturnStornoOrderDetail> stornoDetails(String pnk, YearMonth month) throws SQLException {
        return mirrorDB.getStornoDetails(pnk, month);
    }

    /**
     * Retrieves the count of the returns by month for all products, within the past 2 years.
     *
     * @return map from product to map of month to the storno count.
     * @throws SQLException on database error.
     */
    public Map<ProductWithVendor, Map<YearMonth, Integer>> getReturnsByProductAndMonth() throws SQLException {
        var result = new LinkedHashMap<ProductWithVendor, Map<YearMonth, Integer>>();
        var products = mirrorDB.readProductsWithVendor().stream()
                .sorted(ProductWithVendor.nameComparator)
                .toList();
        var endExclusive = YearMonth.now().plusMonths(1);
        var month = endExclusive.minusYears(2);
        while (month.isBefore(endExclusive)) {
            var countByPNK = mirrorDB.countReturnByMonth(month);
            for (ProductWithVendor product : products) {
                var map = result.computeIfAbsent(product, _ -> new HashMap<>());
                map.put(month, countByPNK.getOrDefault(product.pnk(), 0));
            }
            month = month.plusMonths(1);
        }
        return result;
    }

    /**
     * Retrieves the storno percentage by month for all products, within the past 2 years.
     * For month M, the value is avg(storno in M-3..M-1) / avg(orders in M-3..M-1).
     *
     * @return map from product to map of month to storno percentage.
     * @throws SQLException on database error.
     */
    public Map<ProductWithVendor, Map<YearMonth, Double>> getStornoRateByProductAndMonth() throws SQLException {
        var result = new LinkedHashMap<ProductWithVendor, Map<YearMonth, Double>>();
        var products = mirrorDB.readProductsWithVendor().stream()
                .sorted(ProductWithVendor.nameComparator)
                .toList();
        var endExclusive = YearMonth.now().plusMonths(1);
        var start = endExclusive.minusYears(2);
        var ratioByPNK = mirrorDB.getStornoRateByProductAndMonth(start, endExclusive);
        var month = start;
        while (month.isBefore(endExclusive)) {
            for (ProductWithVendor product : products) {
                var map = result.computeIfAbsent(product, _ -> new HashMap<>());
                var value = ratioByPNK.getOrDefault(product.pnk(), Map.of()).get(month);
                map.put(month, value);
            }
            month = month.plusMonths(1);
        }
        return result;
    }

    /**
     * Retrieves the return percentage by month for all products, within the past 2 years.
     * For month M, the value is avg(returns in M-3..M-1) / avg(orders in M-3..M-1).
     *
     * @return map from product to map of month to return percentage.
     * @throws SQLException on database error.
     */
    public Map<ProductWithVendor, Map<YearMonth, Double>> getReturnRateByProductAndMonth() throws SQLException {
        var result = new LinkedHashMap<ProductWithVendor, Map<YearMonth, Double>>();
        var products = mirrorDB.readProductsWithVendor().stream()
                .sorted(ProductWithVendor.nameComparator)
                .toList();
        var endExclusive = YearMonth.now().plusMonths(1);
        var start = endExclusive.minusYears(2);
        var ratioByPNK = mirrorDB.getReturnRateByProductAndMonth(start, endExclusive);
        var month = start;
        while (month.isBefore(endExclusive)) {
            for (ProductWithVendor product : products) {
                var map = result.computeIfAbsent(product, _ -> new HashMap<>());
                var value = ratioByPNK.getOrDefault(product.pnk(), Map.of()).get(month);
                map.put(month, value);
            }
            month = month.plusMonths(1);
        }
        return result;
    }

    /**
     * Retrieves a compact table of current-month percentages for all products.
     * The value for the current month M is computed as avg(M-3..M-1) numerator / avg(M-3..M-1) orders.
     *
     * @return list of rows with product name, PNK, return-percentage, and storno-percentage.
     * @throws SQLException on database error.
     */
    public List<CurrentMonthRatesRow> getCurrentMonthRatesTable() throws SQLException {
        var products = mirrorDB.readProductsWithVendor().stream()
                .sorted(ProductWithVendor.nameComparator)
                .toList();
        var month = YearMonth.now();
        var end = month.plusMonths(1);
        var returnRateByPNK = mirrorDB.getReturnRateByProductAndMonth(month, end);
        var stornoRateByPNK = mirrorDB.getStornoRateByProductAndMonth(month, end);
        var result = new ArrayList<CurrentMonthRatesRow>(products.size());
        for (ProductWithVendor product : products) {
            var returnRate = returnRateByPNK.getOrDefault(product.pnk(), Map.of()).get(month);
            var stornoRate = stornoRateByPNK.getOrDefault(product.pnk(), Map.of()).get(month);
            result.add(new CurrentMonthRatesRow(product.name(), product.pnk(), returnRate, stornoRate));
        }
        return result;
    }

    private MonthCountMaps getMonthCountMaps(YearMonth startMonth, YearMonth endMonth) throws SQLException {
        return new MonthCountMaps(
                mirrorDB.countOrdersByMonth(startMonth, endMonth),
                mirrorDB.countReturnByMonth(startMonth, endMonth),
                mirrorDB.countStornoByMonth(startMonth, endMonth)
        );
    }

    private Map<String, Map<YearMonth, Integer>> aggregateCountsByCategory(List<ProductInfo> products,
                                                                           Map<String, Map<YearMonth, Integer>> countsByProduct) {
        var result = new HashMap<String, Map<YearMonth, Integer>>();
        for (ProductInfo product : products) {
            var category = normalizeCategory(product.category());
            var counts = countsByProduct.get(product.pnk());
            if (counts == null) {
                continue;
            }
            var categoryCounts = result.computeIfAbsent(category, _ -> new HashMap<>());
            for (var entry : counts.entrySet()) {
                categoryCounts.merge(entry.getKey(), entry.getValue(), Integer::sum);
            }
        }
        return result;
    }

    private <T> Map<T, Map<YearMonth, MonthStats>> buildMonthStats(List<T> rows,
                                                                   Function<T, String> keyExtractor,
                                                                   MonthCountMaps counts,
                                                                   YearMonth startMonth,
                                                                   YearMonth endMonth,
                                                                   int aggregateMonths,
                                                                   double confidenceLevel) {
        var result = new LinkedHashMap<T, Map<YearMonth, MonthStats>>();
        var month = startMonth;
        while (month.isBefore(endMonth)) {
            var aggregateStart = month.minusMonths(aggregateMonths);
            for (T row : rows) {
                var key = keyExtractor.apply(row);
                var map = result.computeIfAbsent(row, _ -> new HashMap<>());
                var ordersLastNMonths = Statistics.sumOver(aggregateStart, month, counts.ordersByKey().get(key));
                var returnsLastNMonths = Statistics.sumOver(aggregateStart, month, counts.returnsByKey().get(key));
                var stornoLastNMonths = Statistics.sumOver(aggregateStart, month, counts.stornoByKey().get(key));
                var refusedLastNMonths = stornoLastNMonths - returnsLastNMonths;
                var returnsRate = Statistics.estimateRateOrNull(returnsLastNMonths, ordersLastNMonths, confidenceLevel);
                var stornoRate = Statistics.estimateRateOrNull(stornoLastNMonths, ordersLastNMonths, confidenceLevel);
                var refusedRate = Statistics.estimateRateOrNull(refusedLastNMonths, ordersLastNMonths, confidenceLevel);
                map.put(month, new MonthStats(ordersLastNMonths, returnsLastNMonths, stornoLastNMonths, refusedLastNMonths, returnsRate, stornoRate, refusedRate));
            }
            month = month.plusMonths(1);
        }
        return result;
    }

    private static String normalizeCategory(String category) {
        return category == null ? "" : category.trim();
    }

    public List<ReturnStornoOrderDetail> returnDetails(String pnk, YearMonth month) throws SQLException {
        return mirrorDB.getReturnDetails(pnk, month);
    }

    public List<Task> getTasks() throws SQLException {
        return mirrorDB.getAllTasks();
    }

    /**
     * Retrieves the count of items by date for a given ID, within the past 12 months.
     * The result is returned as a JSON string containing a list of date-count pairs.
     *
     * @param id        the identifier for which the counts are to be retrieved
     * @param cache     the cache holding previously retrieved counts to minimize database calls
     * @param retriever a retriever function to fetch counts from the database if not in the cache.
     * @return a JSON string representation of counts by date
     */
    private List<CountByDate> getCountById(String id, final Map<String, CachedDailyAmounts> cache, final Retriever<String, Map<LocalDate, Integer>> retriever) {
        var ordersByDate = getOrRefresh(cache, id, retriever);
        var date = YearMonth.now().minusMonths(12).atDay(1);
        var end = LocalDate.now();
        var result = new ArrayList<CountByDate>();
        while (date.isBefore(end)) {
            result.add(
                    new CountByDate(
                            date,
                            ordersByDate.getOrDefault(date, 0)
                    )
            );
            date = date.plusDays(1);
        }
        return result;
    }

    /**
     * Fetches a map of item counts by date from the cache or retrieves the data from the database if
     * the cached data is outdated or missing. If retrieved from the database, the cache is updated.
     *
     * @param cache     the cache holding previously retrieved counts to minimize database calls.
     * @param id        the identifier for which the counts are to be retrieved.
     * @param retriever the retriever function that fetches counts from the database if not present in the cache.
     * @return a map where the keys are dates and the values are item counts for the specified ID.
     * @throws RuntimeException if unable to retrieve data from the external source due to an SQL error.
     */
    private Map<LocalDate, Integer> getOrRefresh(Map<String, CachedDailyAmounts> cache, String id, Retriever<String, Map<LocalDate, Integer>> retriever) {
        var cachedValue = cache.get(id);
        LocalDateTime now = LocalDateTime.now();
        if (cachedValue == null || cachedValue.lastRead.isBefore(now.minusHours(1))) {
            CachedDailyAmounts newCachedValue;
            try {
                newCachedValue = new CachedDailyAmounts(now, retriever.retrieve(id));
            } catch (SQLException e) {
                throw new RuntimeException("Could not read from the database for the product %s".formatted(id), e);
            }
            cache.put(id, newCachedValue);
            return newCachedValue.cachedData;
        } else {
            return cachedValue.cachedData;
        }
    }
}
