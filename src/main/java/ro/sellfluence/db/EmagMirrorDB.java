package ro.sellfluence.db;

import ch.claudio.db.DB;
import com.yubico.webauthn.RegisteredCredential;
import com.yubico.webauthn.data.ByteArray;
import com.yubico.webauthn.data.PublicKeyCredentialDescriptor;
import org.jspecify.annotations.NonNull;
import ro.sellfluence.apphelper.EmployeeSheetData;
import ro.sellfluence.db.CategoryDataTable.CategoryInfo;
import ro.sellfluence.db.EmagFetchLog.EmagFetchHistogram;
import ro.sellfluence.db.EmployeeDataTable.EmployeeInfo;
import ro.sellfluence.db.EmagOrder.ExtendedOrder;
import ro.sellfluence.db.ProductTable.ProductInfo;
import ro.sellfluence.db.ProductTable.ProductWithVendor;
import ro.sellfluence.db.AdsCampaignTable.AdsAdsetKey;
import ro.sellfluence.db.AdsCampaignTable.AdsAdsetReport;
import ro.sellfluence.db.ProductTable.EmployeeSheetTabUpdate;
import ro.sellfluence.db.versions.SetupDB;
import ro.sellfluence.emagdashboard.AdsKeyword;
import ro.sellfluence.emagdashboard.AdsCampaignSnapshot;
import ro.sellfluence.emagdashboard.AdsSearchPhrase;
import ro.sellfluence.emagdashboard.AdsTargetedProduct;
import ro.sellfluence.emagapi.CampaignRating;
import ro.sellfluence.emagapi.CancellationReason;
import ro.sellfluence.emagapi.LockerDetails;
import ro.sellfluence.emagapi.OrderResult;
import ro.sellfluence.emagapi.Product;
import ro.sellfluence.emagapi.ProductOfferPage;
import ro.sellfluence.emagapi.RMAResult;
import ro.sellfluence.emagdashboard.OffersData;
import ro.sellfluence.emagsiteapi.ReviewsResponse;
import ro.sellfluence.sheetSupport.Conversions;
import ro.sellfluence.support.Logs;

import java.io.IOException;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.UUID;
import java.util.logging.Logger;
import java.util.stream.Stream;

import static java.math.RoundingMode.HALF_EVEN;
import static java.util.logging.Level.INFO;
import static java.util.logging.Level.SEVERE;
import static ro.sellfluence.db.AdsCampaignTable.upsertCampaigns;
import static ro.sellfluence.db.AdsCampaignTable.upsertCampaignsAndAdsets;
import static ro.sellfluence.db.AdsCampaignTable.upsertKeywordReports;
import static ro.sellfluence.db.AdsCampaignTable.upsertSearchPhraseReports;
import static ro.sellfluence.db.AdsCampaignTable.upsertTargetedProductReports;
import static ro.sellfluence.db.EmagFetchLog.deleteFetchLogsBefore;
import static ro.sellfluence.db.EmagFetchLog.getEmagLog;
import static ro.sellfluence.db.EmagFetchLog.insertEmagLog;
import static ro.sellfluence.db.EmagFetchLog.updateEmagLog;
import static ro.sellfluence.db.EmagOrder.addOrderResult;
import static ro.sellfluence.db.GMV.computeAndStoreGMVForProduct;
import static ro.sellfluence.db.GMV.getAllGMVByProductCode;
import static ro.sellfluence.db.GMV.getGMVByMonth;
import static ro.sellfluence.db.ProductTable.getProductCodes;
import static ro.sellfluence.db.ProductTable.getProducts;
import static ro.sellfluence.db.ProductTable.insertOrUpdateProduct;
import static ro.sellfluence.db.ProductTable.insertOrUpdateProductPreservingEmployeeSheetTab;
import static ro.sellfluence.db.RMA.addRMAResult;
import static ro.sellfluence.db.Vendor.insertOrUpdateVendor;
import static ro.sellfluence.db.Vendor.selectFetchTimeByAccount;
import static ro.sellfluence.db.Vendor.selectVendorIdByName;
import static ro.sellfluence.db.Vendor.updateFetchTimeByAccount;
import static ro.sellfluence.support.UsefulMethods.require;
import static ro.sellfluence.support.UsefulMethods.toLocalDate;
import static ro.sellfluence.support.UsefulMethods.toLocalDateTime;
import static ro.sellfluence.support.UsefulMethods.toTimestamp;
import static ro.sellfluence.support.UsefulMethods.toYearMonth;

/**
 * EmagMirrorDB provides a mechanism for managing and interacting with the eMAG mirrored database system.
 * It allows operations such as retrieving, updating, and analysing order data, product information,
 * vendor details, GMV data, and other related database functionalities. This class ensures database
 * interaction is streamlined, encapsulated, and accessible through its defined public methods.
 *
 * <p>This module delegates all operations, which touch only a single table to the respective class
 * while it handles operations that need multiple tables itself.</p>
 */
// TODO: Does this need to be stored in the database?
public class EmagMirrorDB implements ProductPerformanceSource {

    private static final Map<String, EmagMirrorDB> openDatabases = new HashMap<>();

    private static final Logger logger = Logs.getConsoleLogger("EmagMirrorDB", INFO);

    private final DB database;

    public ExchangeRateTable exchangeRates() {
        return new ExchangeRateTable(database);
    }

    public StockImportTable stockImports() {
        return new StockImportTable(database);
    }

    public ImportTrackingTable importTracking() {
        return new ImportTrackingTable(database);
    }

    public StockCategoryTable stockCategories() {
        return new StockCategoryTable(database);
    }

    public boolean marketReportCurrent(String fileId, String version) throws SQLException {
        return database.readTX(db -> MarketReportsTable.isCurrent(db, fileId, version));
    }

    public boolean marketReportSuperseded(String fileId, String fileName, String category) throws SQLException {
        return database.readTX(db -> MarketReportsTable.isSuperseded(db, fileId, fileName, category, false));
    }

    public boolean storeMarketReport(MarketReportsTable.Workbook book) throws SQLException {
        return database.writeTX(db -> MarketReportsTable.store(db, book));
    }

    public MarketReportsTable.Counts marketReportCounts() throws SQLException {
        return database.readTX(MarketReportsTable::counts);
    }

    public MarketReportsTable.Diagnostics marketReportDiagnostics(int offset, int limit) throws SQLException {
        return database.readTX(db -> MarketReportsTable.diagnostics(db, offset, limit));
    }

    public List<MikiReports.WorkbookOption> mikiReportCatalog(String query) throws SQLException {
        return database.readTX(db -> MikiReports.catalog(db, query));
    }

    public MikiReports.Report mikiReport(String fileId, Integer sheetId, Integer year, String productQuery, int page)
            throws SQLException {
        return database.readTX(db -> MikiReports.report(db, fileId, sheetId, year, productQuery, page));
    }

    public record ProductWrite(ProductInfo productInfo, boolean insert) {
    }

    public record ProductWriteResult(int inserted, int updated) {
    }

    public record EmployeeWrite(EmployeeInfo employeeInfo, boolean insert) {
    }

    public record EmployeeWriteResult(int inserted, int updated) {
    }

    public record CategoryWrite(CategoryInfo categoryInfo, boolean insert) {
    }

    public record CategoryWriteResult(int inserted, int updated) {
    }

    EmagMirrorDB(DB database) {
        this.database = database;
    }

    /**
     * Get a database by alias. This will also update the database to the latest version.
     *
     * @param alias name of the database.
     * @return instance of this class.
     * @throws SQLException on database errors.
     * @throws IOException  on alias lookup.
     */
    public static EmagMirrorDB getEmagMirrorDB(String alias) throws SQLException, IOException {
        var mirrorDB = openDatabases.get(alias);
        if (mirrorDB == null) {
            var db = new DB(alias);
            try {
                SetupDB.setupAndUpdateDB(db);
            } catch (SQLException e) {
                String message = "Unable to setup database %s.".formatted(alias);
                logger.log(SEVERE, message, e);
                throw new IOException(message, e);
            }
            mirrorDB = new EmagMirrorDB(db);
            openDatabases.put(alias, mirrorDB);
        }
        return mirrorDB;
    }

    /**
     * Add or update the order in the database.
     *
     * @param order   as received from eMAG.
     * @param account The account name associated with the vendor.
     * @throws SQLException if something goes wrong.
     */
    public void addOrder(OrderResult order, String account) throws SQLException {
        database.writeTX(db -> {
            var vendorId = insertOrUpdateVendor(db, order.vendor_name(), account);
            return addOrderResult(order, db, vendorId, order.vendor_name());
        });
    }

    public UUID requireVendorIdByAccount(String account) throws SQLException {
        return database.readTX(db -> Vendor.requireVendorIdByAccount(db, account));
    }

    public List<Vendor> getAdsVendors() throws SQLException {
        return database.readTX(AdsCampaignTable::getVendors);
    }

    public List<ProductPerformanceTable.DailyAdset> getProductPerformanceAdsets(UUID vendorId, String pnk)
            throws SQLException {
        return database.readTX(db -> ProductPerformanceTable.getDailyAdsets(db, vendorId, pnk));
    }

    public List<ProductPerformanceHistoryTable.Observation> getProductPerformanceHistory(UUID vendorId, String productCode)
            throws SQLException {
        return database.readTX(db -> ProductPerformanceHistoryTable.getProductPerformanceHistory(db, vendorId, productCode));
    }

    @Override
    public ReviewHistory getProductPerformanceReviews(String pnk, LocalDate from, LocalDate to) throws SQLException {
        return database.readTX(db -> ReviewsTable.readPublishedReviewDays(db, pnk, from, to));
    }

    public Set<LocalDate> getProductPerformanceAdsReportDates(UUID vendorId, LocalDate start, LocalDate end)
            throws SQLException {
        return database.readTX(db -> ProductPerformanceHistoryTable.getProductPerformanceAdsReportDates(db, vendorId, start, end));
    }

    public ProductPerformanceHistoryTable.StoreResult storeProductPerformanceHistory(
            ProductPerformanceHistoryTable.ImportBatch batch) throws SQLException {
        return database.writeTX(db -> ProductPerformanceHistoryTable.storeBatch(db, batch));
    }

    public List<OffersTable.DailyProductOffer> getProductPerformanceOffers(
            UUID vendorId, String pnk, LocalDate firstDate, LocalDate lastDate) throws SQLException {
        return database.readTX(db -> OffersTable.getDailyProductOffers(db, vendorId, pnk, firstDate, lastDate));
    }

    /** Calculate company GMV for the month through the supplied date without writing stored GMV values. */
    public GMVDashboardTable.GMVDashboardData getGMVDashboard(LocalDate throughDate) throws SQLException {
        return database.readTX(db -> GMVDashboardTable.read(db, throughDate));
    }

    public int addOrUpdateAdCampaigns(UUID vendorId, List<AdsCampaignSnapshot> campaigns) throws SQLException {
        return database.writeTX(db -> upsertCampaigns(db, vendorId, campaigns));
    }

    /**
     * Atomically replaces a vendor's complete offers snapshot for the fetch date.
     * Earlier dates remain available; an empty snapshot clears only the supplied date.
     *
     * @return the number of offers stored
     */
    public int storeOffersSnapshot(UUID vendorId, LocalDate fetchDate, OffersData data) throws SQLException {
        return database.writeTX(db -> OffersTable.storeSnapshot(db, vendorId, fetchDate, data));
    }

    public int storeOffersSnapshot(UUID vendorId, LocalDate fetchDate, OffersData data, Instant fetchedAt)
            throws SQLException {
        return database.writeTX(db -> OffersTable.storeSnapshot(db, vendorId, fetchDate, data, fetchedAt));
    }

    /**
     * Atomically replaces the API pages and derived offer rows for one vendor and Bucharest date.
     * Pages include the terminal empty response. A stop checkpoint can abort the transaction.
     *
     * @return the number of offers stored
     */
    public int storeApiProductOfferSnapshot(UUID vendorId, LocalDate fetchDate, Instant fetchedAt,
                                           List<ProductOfferPage> pages, Runnable checkpoint) throws SQLException {
        return storeApiProductOfferSnapshot(vendorId, fetchDate, fetchedAt, pages, Optional.empty(), checkpoint);
    }

    /** An absent rating read preserves earlier matching ratings for this date. A successful empty read clears them. */
    public int storeApiProductOfferSnapshot(UUID vendorId, LocalDate fetchDate, Instant fetchedAt,
                                           List<ProductOfferPage> pages, Optional<List<CampaignRating>> ratings,
                                           Runnable checkpoint) throws SQLException {
        return database.writeTX(db -> ApiProductOfferTable.storeSnapshot(
                db, vendorId, fetchDate, fetchedAt, pages, ratings, checkpoint));
    }

    public OffersTable.ProductVisits getLatestProductVisits(UUID vendorId, String pnk, LocalDate today)
            throws SQLException {
        return database.readTX(db -> OffersTable.getLatestProductVisits(db, vendorId, pnk, today));
    }

    public Map<LocalDate, OffersTable.ProductVisits> getProductVisitsForDates(
            UUID vendorId, String pnk, Collection<LocalDate> dates) throws SQLException {
        return database.readTX(db -> OffersTable.getProductVisitsForDates(db, vendorId, pnk, dates));
    }

    public Map<LocalDate, OffersTable.ProductHotness> getProductHotnessForDates(
            UUID vendorId, String pnk, Collection<LocalDate> dates) throws SQLException {
        return database.readTX(db -> OffersTable.getProductHotnessForDates(db, vendorId, pnk, dates));
    }

    /**
     * Earliest offer, dashboard visits or dated sales event for the selected account, including zero-stock offers.
     * Also checks the PNK stored for the internal product code when locating sales events.
     */
    public Optional<LocalDate> getFirstProductPerformanceActivity(UUID vendorId, String productCode, String pnk)
            throws SQLException {
        return database.readTX(db -> getFirstProductPerformanceActivity(db, vendorId, productCode, pnk));
    }

    static Optional<LocalDate> getFirstProductPerformanceActivity(
            Connection db, UUID vendorId, String productCode, String pnk) throws SQLException {
        Objects.requireNonNull(db, "db");
        Objects.requireNonNull(vendorId, "vendorId");
        Objects.requireNonNull(productCode, "productCode");
        var normalizedPnk = pnk == null || pnk.isBlank() ? null : pnk.strip();
        try (var statement = db.prepareStatement("""
                WITH requested_pnks AS (
                    SELECT ?::text AS pnk
                    UNION
                    SELECT emag_pnk FROM product WHERE product_code = ?
                ), activity AS (
                    SELECT MIN(a.fetch_date) AS activity_date
                    FROM api_product_offer AS a
                    WHERE a.vendor_id = ? AND %s
                    UNION ALL
                    SELECT MIN(o.fetch_date)
                    FROM offers_offer AS o
                    JOIN vendor AS v ON v.id = o.vendor_id
                    JOIN offers_snapshot AS s USING (vendor_id, fetch_date)
                    LEFT JOIN api_product_offer_snapshot AS api USING (vendor_id, fetch_date)
                    WHERE %s AND o.vendor_id = ? AND regexp_replace(o.doc_product_part_number_key,
                        '^[[:space:]]+|[[:space:]]+$', '', 'g') = ?
                        AND (api.vendor_id IS NULL OR NOT api.campaign_ratings_enabled
                            OR (s.visits_fetched_at IS NOT NULL AND (o.product_performance_visits IS NOT NULL
                                OR o.product_performance_visits_last14 IS NOT NULL)))
                    UNION ALL
                    SELECT MIN(event_date)
                    FROM product_performance_sale_event
                    WHERE vendor_id = ? AND pnk IN (SELECT pnk FROM requested_pnks)
                )
                SELECT MIN(activity_date) FROM activity
                """.formatted(OffersTable.REPORT_API_MATCH, OffersTable.REPORT_SELLER_MATCH))) {
            statement.setString(1, normalizedPnk);
            statement.setString(2, productCode);
            statement.setObject(3, vendorId);
            statement.setString(4, normalizedPnk);
            statement.setObject(5, vendorId);
            statement.setString(6, normalizedPnk);
            statement.setObject(7, vendorId);
            try (var rows = statement.executeQuery()) {
                rows.next();
                return Optional.ofNullable(rows.getObject(1, LocalDate.class));
            }
        }
    }

    /** Stores a complete product fetch atomically, retaining reviews and comments no longer returned by eMAG. */
    public ReviewsTable.StoreResult storeReviews(String pnk, Instant fetchedAt, ReviewsResponse response)
            throws SQLException {
        return database.writeTX(db -> ReviewsTable.storeReviews(db, pnk, fetchedAt, response));
    }

    /** Reads all retained and current reviews as a consistent snapshot for the review sheet. */
    public List<ReviewsTable.ExportReview> readReviewExportRows() throws SQLException {
        return database.readTX(ReviewsTable::readReviewExportRows);
    }

    public int addOrUpdateAdsAndCampaigns(UUID vendorId, List<AdsCampaignSnapshot> campaigns) throws SQLException {
        return database.writeTX(db -> upsertCampaignsAndAdsets(db, vendorId, campaigns));
    }

    public int addOrUpdateAdsKeywords(List<AdsAdsetReport<AdsKeyword>> reports) throws SQLException {
        return database.writeTX(db -> upsertKeywordReports(db, reports));
    }

    public int addOrUpdateAdsSearchPhrases(List<AdsAdsetReport<AdsSearchPhrase>> reports) throws SQLException {
        return database.writeTX(db -> upsertSearchPhraseReports(db, reports));
    }

    public int addOrUpdateAdsTargetedProducts(List<AdsAdsetReport<AdsTargetedProduct>> reports) throws SQLException {
        return database.writeTX(db -> upsertTargetedProductReports(db, reports));
    }

    public List<AdsAdsetKey> getAdsAdsetKeys(UUID vendorId, LocalDate startDate, LocalDate endDate) throws SQLException {
        return database.readTX(db -> AdsCampaignTable.getAdsetKeys(db, vendorId, startDate, endDate));
    }

    public List<LocalDate> getAdsCampaignReportDates(UUID vendorId) throws SQLException {
        return database.readTX(db -> AdsCampaignTable.getCampaignReportDates(db, vendorId));
    }

    public AdsCampaignTable.AdsCampaignTableData getAdsCampaignsByReportDate(UUID vendorId, LocalDate reportDate) throws SQLException {
        return database.readTX(db -> AdsCampaignTable.getCampaignsByReportDate(db, vendorId, reportDate));
    }

    public AdsCampaignTable.AdsCampaignTableData getAdsCampaigns(UUID vendorId, AdsReportPeriod period) throws SQLException {
        return database.readTX(db -> AdsCampaignTable.getCampaigns(db, vendorId, period));
    }

    public List<LocalDate> getAdsAdsetReportDates(UUID vendorId, int campaignId) throws SQLException {
        return database.readTX(db -> AdsCampaignTable.getAdsetReportDates(db, vendorId, campaignId));
    }

    public AdsCampaignTable.AdsAdsetTableData getAdsAdsetsByReportDate(UUID vendorId, int campaignId, LocalDate reportDate) throws SQLException {
        return database.readTX(db -> AdsCampaignTable.getAdsetsByReportDate(db, vendorId, campaignId, reportDate));
    }

    public AdsCampaignTable.AdsAdsetTableData getAdsAdsets(UUID vendorId, int campaignId, AdsReportPeriod period) throws SQLException {
        return database.readTX(db -> AdsCampaignTable.getAdsets(db, vendorId, campaignId, period));
    }

    public AdsCampaignTable.AdsSearchPhraseTableData getAdsSearchPhrases(UUID vendorId, int campaignId,
                                                                          int adsetId,
                                                                          LocalDate reportDate) throws SQLException {
        return database.readTX(db -> AdsCampaignTable.getSearchPhrases(db, vendorId, campaignId, adsetId, reportDate));
    }

    public AdsCampaignTable.AdsSearchPhraseTableData getAdsSearchPhrases(UUID vendorId, int campaignId,
                                                                          int adsetId,
                                                                          AdsReportPeriod period) throws SQLException {
        return database.readTX(db -> AdsCampaignTable.getSearchPhrases(db, vendorId, campaignId, adsetId, period));
    }

    public AdsCampaignTable.AdsTargetedProductTableData getAdsTargetedProducts(UUID vendorId, int campaignId,
                                                                                int adsetId,
                                                                                LocalDate reportDate) throws SQLException {
        return database.readTX(db -> AdsCampaignTable.getTargetedProducts(db, vendorId, campaignId, adsetId, reportDate));
    }

    public AdsCampaignTable.AdsTargetedProductTableData getAdsTargetedProducts(UUID vendorId, int campaignId,
                                                                                int adsetId,
                                                                                AdsReportPeriod period) throws SQLException {
        return database.readTX(db -> AdsCampaignTable.getTargetedProducts(db, vendorId, campaignId, adsetId, period));
    }

    public AdsCampaignTable.AdsKeywordTableData getAdsKeywords(UUID vendorId, int campaignId,
                                                                int adsetId,
                                                                LocalDate reportDate) throws SQLException {
        return database.readTX(db -> AdsCampaignTable.getKeywords(db, vendorId, campaignId, adsetId, reportDate));
    }

    public AdsCampaignTable.AdsKeywordTableData getAdsKeywords(UUID vendorId, int campaignId,
                                                                int adsetId,
                                                                AdsReportPeriod period) throws SQLException {
        return database.readTX(db -> AdsCampaignTable.getKeywords(db, vendorId, campaignId, adsetId, period));
    }

    /**
     * Return all orders that are open, grouped by the vendor.
     *
     * @return Map from the eMAG account to new orders associated with that account.
     * @throws SQLException on database issues.
     */
    public Map<String, List<String>> readOrderIdForOpenOrdersByVendor(boolean newOnly) throws SQLException {
        return database.singleReadTX(db -> {
            var result = new HashMap<String, List<String>>();
            String sql = """
                    SELECT o.id, v.account
                    FROM emag_order AS o
                    INNER JOIN vendor AS v
                    ON o.vendor_id = v.id
                    WHERE status IN (1,2,3)
                    """;
            if (newOnly) {
                sql = sql + " AND date >= LOCALTIMESTAMP - INTERVAL '30 days'";
            }
            try (var s = db.prepareStatement(sql)) {
                try (var rs = s.executeQuery()) {
                    while (rs.next()) {
                        result.computeIfAbsent(rs.getString(2), _ -> new ArrayList<>()).add(rs.getString(1));
                    }
                }
            }
            return result;
        });
    }

    public int resetTasks() throws SQLException {
        return database.writeTX(Task::resetState);
    }

    public int registerTasks(List<String> taskNames) throws SQLException {
        return database.writeTX(db -> {
            var inserted = Task.registerTasks(db, taskNames);
            TaskHistory.registerOfferSources(db, taskNames);
            return inserted;
        });
    }

    public int startTask(String name) throws SQLException {
        return database.writeTX(db -> {
            // A newly configured account may acquire its vendor mapping after server startup.
            if (name.startsWith("Fetch offers for ")) TaskHistory.registerOfferSources(db, List.of(name));
            return Task.startTask(db, name);
        });
    }

    public int endTask(String name, String error) throws SQLException {
        return database.writeTX(db -> Task.endTask(db, name, error));
    }

    public int endTask(String name, Throwable e) throws SQLException {
        return database.writeTX(db -> Task.endTask(db, name, e));
    }

    public boolean isRunning(String name) throws SQLException {
        return database.readTX((Connection db) -> Task.isRunning(db, name));
    }

    public List<Task> getAllTasks() throws SQLException {
        return database.readTX(Task::getAllTasks);
    }

    public TaskHistory.HistoryPage getTaskHistory(String taskName, String status, LocalDate from, LocalDate to,
                                                 int page, int pageSize) throws SQLException {
        return database.readTX(db -> TaskHistory.readHistory(db, taskName, status, from, to, page, pageSize));
    }

    public List<TaskHistory.CollectionDay> getOfferCollectionDays(String taskName, LocalDate from, LocalDate to,
                                                                 LocalDate today) throws SQLException {
        return database.readTX(db -> TaskHistory.readCollectionDays(db, taskName, from, to, today));
    }

    public boolean hasSystemUsageSample(Instant at) throws SQLException {
        return database.readTX(db -> SystemUsage.exists(db, at));
    }

    public boolean saveSystemUsage(SystemUsage.Sample sample) throws SQLException {
        return database.writeTX(db -> {
            db.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            return SystemUsage.insert(db, sample);
        });
    }

    public SystemUsage.Report getSystemUsage(Instant fromInclusive, Instant toExclusive) throws SQLException {
        return database.readTX(db -> SystemUsage.read(db, fromInclusive, toExclusive));
    }

    public record ReturnStornoOrderDetail(LocalDateTime time, String orderId, String vendor, String pnk, String name,
                                          int quantity) {
    }

    /**
     * Retrieves a list of storno details based on the provided part number key and date range.
     * The storno details include information about the storno date, associated order, vendor,
     * product, and quantity.
     *
     * @param pnk   the part number key (PNK) which uniquely identifies the product.
     * @param month the YearMonth object representing the month for which the storno details should be fetched.
     *              Details are retrieved for the entire month starting from the first day and ending before
     *              the first day of the next month.
     * @return a list of StronoInfo objects containing the storno details. Each entry in the list represents
     * a storno record with corresponding metadata.
     * @throws SQLException if any database access error occurs while retrieving the storno details.
     */
    public List<ReturnStornoOrderDetail> getOrderDetails(String pnk, YearMonth month) throws SQLException {
        return database.readTX(db -> {
            var result = new ArrayList<ReturnStornoOrderDetail>();
            try (var s = db.prepareStatement("""
                    SELECT DISTINCT ON (o.id, pio.part_number_key) o.id, o.date, v.vendor_name, pio.part_number_key, p.name, CASE WHEN o.status = 4 THEN pio.quantity ELSE pio.initial_qty END AS quantity
                    FROM emag_order AS o
                    JOIN product_in_order AS pio ON pio.emag_order_surrogate_id = o.surrogate_id
                    JOIN vendor AS v ON v.id = o.vendor_id
                    JOIN product AS p ON pio.part_number_key = p.emag_pnk
                    WHERE o.status IN (4,5) AND o.date >= ? AND o.date <  ? AND pio.part_number_key = ?
                    ORDER BY o.id, pio.part_number_key;
                    """)) {
                s.setTimestamp(1, toTimestamp(month.atDay(1)));
                s.setTimestamp(2, toTimestamp(month.plusMonths(1).atDay(1)));
                s.setString(3, pnk);
                try (var rs = s.executeQuery()) {
                    while (rs.next()) {
                        result.add(
                                new ReturnStornoOrderDetail(
                                        toLocalDateTime(rs.getTimestamp("date")),
                                        rs.getString("id"),
                                        rs.getString("vendor_name"),
                                        rs.getString("part_number_key"),
                                        rs.getString("name"),
                                        rs.getInt("quantity")
                                )
                        );
                    }
                }
            }
            return result;
        });
    }

    /**
     * Retrieves a list of storno details based on the provided part number key and date range.
     * The storno details include information about the storno date, associated order, vendor,
     * product, and quantity.
     *
     * @param pnk   the part number key (PNK) which uniquely identifies the product.
     * @param month the YearMonth object representing the month for which the storno details should be fetched.
     *              Details are retrieved for the entire month starting from the first day and ending before
     *              the first day of the next month.
     * @return a list of StronoInfo objects containing the storno details. Each entry in the list represents
     * a storno record with corresponding metadata.
     * @throws SQLException if any database access error occurs while retrieving the storno details.
     */
    public List<ReturnStornoOrderDetail> getStornoDetails(String pnk, YearMonth month) throws SQLException {
        return database.readTX(db -> {
            var result = new ArrayList<ReturnStornoOrderDetail>();
            try (var s = db.prepareStatement("""
                    SELECT  s.storno_date, s.order_id, v.vendor_name, pio.part_number_key, p.name, s.quantity
                    FROM storno AS s
                    JOIN emag_order AS o ON o.id = s.order_id
                    JOIN product_in_order AS pio ON pio.id = s.product_id AND pio.emag_order_surrogate_id = o.surrogate_id
                    JOIN vendor AS v ON v.id = o.vendor_id
                    JOIN product AS p ON pio.part_number_key = p.emag_pnk
                    WHERE o.status = 5 AND s.storno_date >= ? AND s.storno_date <  ? AND pio.part_number_key = ?
                    ORDER BY s.storno_date, s.order_id;""")) {
                s.setTimestamp(1, toTimestamp(month.atDay(1)));
                s.setTimestamp(2, toTimestamp(month.plusMonths(1).atDay(1)));
                s.setString(3, pnk);
                try (var rs = s.executeQuery()) {
                    while (rs.next()) {
                        result.add(
                                new ReturnStornoOrderDetail(
                                        toLocalDateTime(rs.getTimestamp(1)),
                                        rs.getString(2),
                                        rs.getString(3),
                                        rs.getString(4),
                                        rs.getString(5),
                                        rs.getInt(6)
                                )
                        );
                    }
                }
            }
            return result;
        });
    }

    public List<ReturnStornoOrderDetail> getReturnDetails(String pnk, YearMonth month) throws SQLException {
        return database.readTX(db -> {
            var result = new ArrayList<ReturnStornoOrderDetail>();
            try (var s = db.prepareStatement("""
                            SELECT r.date, r.order_id, v.vendor_name, pio.part_number_key, p.name, rp.quantity
                            FROM rma_result AS r
                            INNER JOIN emag_returned_products AS rp ON r.emag_id = rp.emag_id
                            INNER JOIN (
                                SELECT DISTINCT ON (id) id, surrogate_id, vendor_id
                                FROM emag_order
                                ORDER BY id, status DESC
                            ) AS o ON r.order_id = o.id
                            INNER JOIN vendor AS v ON v.id = o.vendor_id
                            INNER JOIN product_in_order AS pio ON o.surrogate_id = pio.emag_order_surrogate_id
                            INNER JOIN product AS p ON pio.part_number_key = p.emag_pnk
                            WHERE r.request_status = 7 AND rp.product_id = pio.product_id AND rp.product_emag_id = pio.mkt_id AND r.date >= ? AND r.date < ? AND pio.part_number_key = ?
                            ORDER BY r.date, r.order_id;
                    """)) {
                s.setTimestamp(1, toTimestamp(month.atDay(1)));
                s.setTimestamp(2, toTimestamp(month.plusMonths(1).atDay(1)));
                s.setString(3, pnk);
                try (var rs = s.executeQuery()) {
                    while (rs.next()) {
                        result.add(
                                new ReturnStornoOrderDetail(
                                        toLocalDateTime(rs.getTimestamp(1)),
                                        rs.getString(2),
                                        rs.getString(3),
                                        rs.getString(4),
                                        rs.getString(5),
                                        rs.getInt(6)
                                )
                        );
                    }
                }
            }
            return result;
        });
    }

    @FunctionalInterface
    public interface SQLFunction<R> {
        R apply(Connection db) throws SQLException;
    }

    /**
     * Execute a read operation on this database.
     *
     * @param readOp operation that reads the database.
     * @param <T>    type of result.
     * @return result of read operation.
     * @throws SQLException if a database error occurs in readOp.
     */
    public <T> T read(SQLFunction<T> readOp) throws SQLException {
        return database.readTX(readOp::apply);
    }

    public List<EmagFetchHistogram> readFetchHistogram() throws SQLException {
        return database.readTX(EmagFetchLog::getFetchHistogram);
    }

    /**
     * Read orders in a format that is useful to update the employee sheets.
     *
     * @param pnk       Product identifier.
     * @param startTime start time of the period to read orders for.
     * @param endTime   end time of the period to read orders for.
     * @return list of orders in a format that is useful to update the employee sheets.
     * @throws SQLException if anything goes wrong with the database.
     */
    public List<EmployeeSheetData> readOrderData(String pnk, LocalDateTime startTime, LocalDateTime endTime) throws SQLException {
        return database.readTX(db -> getOrderDataByProductAndTime(db, pnk, startTime, endTime));
    }

    /**
     * Adds an RMA record to the database.
     *
     * @param rmaResult the RMA details to be added.
     * @throws SQLException if an error occurs during the database operation.
     */
    public void addRMA(RMAResult rmaResult) throws SQLException {
        database.writeTX(db -> addRMAResult(db, rmaResult));
    }


    public void addOrUpdateProduct(ProductInfo productInfo) throws SQLException {
        database.writeTX(db -> insertOrUpdateProduct(db, productInfo));
    }

    public void addOrUpdateProductPreservingEmployeeSheetTab(ProductInfo productInfo) throws SQLException {
        database.writeTX(db -> insertOrUpdateProductPreservingEmployeeSheetTab(db, productInfo));
    }

    /**
     * Updates only employee-sheet tab mappings in one transaction.
     *
     * @param updates tab mappings and the product associations used to resolve them
     * @return number of updated product rows
     */
    public int updateProductEmployeeSheetTabs(List<EmployeeSheetTabUpdate> updates) throws SQLException {
        if (updates == null) {
            throw new NullPointerException("updates");
        }
        return database.writeTX(db -> {
            var updatedRows = 0;
            for (var update : updates) {
                if (update.productCode() == null || update.productCode().isBlank()) {
                    throw new IllegalArgumentException("A product code must not be null or blank.");
                }
                var affectedRows = ProductTable.updateProductEmployeeSheetTab(db, update);
                if (affectedRows != 1) {
                    throw new SQLException("Expected to update one product with code %s, but updated %d."
                            .formatted(update.productCode(), affectedRows));
                }
                updatedRows += affectedRows;
            }
            return updatedRows;
        });
    }

    public int replaceEmployeeData(List<EmployeeInfo> employees) throws SQLException {
        return database.writeTX(db -> EmployeeDataTable.replaceEmployeeData(db, employees));
    }

    public List<EmployeeInfo> readEmployeeData() throws SQLException {
        return database.readTX(EmployeeDataTable::getEmployeeData);
    }

    public int nextEmployeeDataSourceRowNumber() throws SQLException {
        return database.singleReadTX(EmployeeDataTable::nextSourceRowNumber);
    }

    public EmployeeWriteResult saveEmployeeDataChanges(List<EmployeeWrite> changes) throws SQLException {
        return database.writeTX(db -> {
            int inserted = 0;
            int updated = 0;
            for (var change : changes) {
                if (change.insert()) {
                    var rows = EmployeeDataTable.insertEmployeeData(db, change.employeeInfo());
                    if (rows == 0) {
                        throw new IllegalArgumentException("Employee data row could not be inserted. It may already exist: " + change.employeeInfo().sourceRowNumber() + ".");
                    }
                    inserted += rows;
                } else {
                    var rows = EmployeeDataTable.updateEmployeeData(db, change.employeeInfo());
                    if (rows == 0) {
                        throw new IllegalArgumentException("Employee data row not found: " + change.employeeInfo().sourceRowNumber() + ".");
                    }
                    updated += rows;
                }
            }
            return new EmployeeWriteResult(inserted, updated);
        });
    }

    public int replaceCategoryData(List<CategoryInfo> categories) throws SQLException {
        return database.writeTX(db -> CategoryDataTable.replaceCategoryData(db, categories));
    }

    public List<CategoryInfo> readCategoryData() throws SQLException {
        return database.readTX(CategoryDataTable::getCategoryData);
    }

    public int nextCategoryDataSourceRowNumber() throws SQLException {
        return database.singleReadTX(CategoryDataTable::nextSourceRowNumber);
    }

    public CategoryWriteResult saveCategoryDataChanges(List<CategoryWrite> changes) throws SQLException {
        return database.writeTX(db -> {
            int inserted = 0;
            int updated = 0;
            for (var change : changes) {
                if (change.insert()) {
                    var rows = CategoryDataTable.insertCategoryData(db, change.categoryInfo());
                    if (rows == 0) {
                        throw new IllegalArgumentException("Category data row could not be inserted. It may already exist: " + change.categoryInfo().sourceRowNumber() + ".");
                    }
                    inserted += rows;
                } else {
                    var rows = CategoryDataTable.updateCategoryData(db, change.categoryInfo());
                    if (rows == 0) {
                        throw new IllegalArgumentException("Category data row not found: " + change.categoryInfo().sourceRowNumber() + ".");
                    }
                    updated += rows;
                }
            }
            return new CategoryWriteResult(inserted, updated);
        });
    }

    public int insertProduct(ProductInfo productInfo) throws SQLException {
        return database.writeTX(db -> ProductTable.insertNewProduct(db, productInfo));
    }

    public int updateProduct(ProductInfo productInfo) throws SQLException {
        return database.writeTX(db -> ProductTable.updateExistingProduct(db, productInfo));
    }

    public ProductWriteResult saveProductChanges(List<ProductWrite> changes) throws SQLException {
        return database.writeTX(db -> {
            int inserted = 0;
            int updated = 0;
            for (var change : changes) {
                if (change.insert()) {
                    var rows = ProductTable.insertNewProduct(db, change.productInfo());
                    if (rows == 0) {
                        throw new IllegalArgumentException("Product could not be inserted. It may already exist: " + change.productInfo().productCode() + ".");
                    }
                    inserted += rows;
                } else {
                    var rows = ProductTable.updateExistingProduct(db, change.productInfo());
                    if (rows == 0) {
                        throw new IllegalArgumentException("Product not found: " + change.productInfo().productCode() + ".");
                    }
                    updated += rows;
                }
            }
            return new ProductWriteResult(inserted, updated);
        });
    }

    public void addEmagLog(String account, LocalDate date, LocalDateTime fetchTime, String error) throws SQLException {
        database.writeTX(db -> {
            var insertedRows = insertEmagLog(db, account, date, fetchTime, error);
            if (insertedRows == 0) {
                updateEmagLog(db, account, date, fetchTime, error);
            }
            return "";
        });
    }

    public LocalDateTime getLastFetchTimeByAccount(String account) throws SQLException {
        return database.singleReadTX(db -> selectFetchTimeByAccount(db, account));
    }

    public int saveLastFetchTime(String account, LocalDateTime fetchTime) throws SQLException {
        return database.writeTX(db -> updateFetchTimeByAccount(db, account, fetchTime));
    }

    public Optional<EmagFetchLog> getFetchStatus(String account, LocalDate date) throws SQLException {
        return database.readTX(db -> Optional.ofNullable(getEmagLog(db, account, date)));
    }

    public int deleteFetchLogsOlderThan(LocalDate oldestDay) throws SQLException {
        return database.writeTX(db -> deleteFetchLogsBefore(db, oldestDay));
    }

    public List<POInfo> readProductInOrderByProductAndMonth(String productCode, YearMonth yearMonth) throws SQLException {
        return database.readTX(db -> POInfo.getByProductAndMonth(db, productCode, yearMonth));
    }

    public List<ProductInfo> readProducts() throws SQLException {
        return database.readTX(ProductTable::getProducts);
    }

    public List<ProfitCalculatorTable.CategoryProduct> readProfitCalculatorProducts(String vendorGroup, String category,
                                                                                   YearMonth previousMonth)
            throws SQLException {
        return database.readTX(db -> ProfitCalculatorTable.getCategoryProducts(db, vendorGroup, category, previousMonth));
    }

    public ProfitCalculatorTable.CategoryData readProfitCalculatorCategoryData(String vendorGroup, String category,
                                                                              LocalDate asOf)
            throws SQLException {
        var currentMonth = YearMonth.from(asOf);
        var previousMonth = currentMonth.minusMonths(1);
        return database.readTX(db -> {
            var products = ProfitCalculatorTable.getCategoryProducts(db, vendorGroup, category, previousMonth);
            return new ProfitCalculatorTable.CategoryData(products, ProfitCalculatorFbeTariffTable.readTariffs(db),
                    ProfitCalculatorTable.readReturnRates(db, products, currentMonth),
                    ProfitCalculatorSettingsTable.readCategorySettings(db, vendorGroup, previousMonth),
                    ProfitCalculatorReplacementRateTable.read(db, products),
                    ProfitCalculatorStockTable.read(db, vendorGroup, products, asOf));
        });
    }

    public int replaceProfitCalculatorReplacementRates(Map<String, BigDecimal> rates, Instant capturedAt)
            throws SQLException {
        var snapshot = Map.copyOf(rates);
        return database.writeTX(db -> ProfitCalculatorReplacementRateTable.replace(db, snapshot, capturedAt));
    }

    public List<ProfitCalculatorFbeTariffTable.Tariff> readProfitCalculatorFbeTariffs() throws SQLException {
        return database.readTX(ProfitCalculatorFbeTariffTable::readTariffs);
    }

    public void saveProfitCalculatorFbeTariffs(List<ProfitCalculatorFbeTariffTable.Change> changes) throws SQLException {
        database.writeTX(db -> {
            ProfitCalculatorFbeTariffTable.saveChanges(db, changes);
            return true;
        });
    }

    public ProfitCalculatorSettingsTable.Data readProfitCalculatorSettings(String vendorGroup, YearMonth previousMonth)
            throws SQLException {
        return database.readTX(db -> ProfitCalculatorSettingsTable.read(db, vendorGroup, previousMonth));
    }

    public void saveProfitCalculatorSettings(ProfitCalculatorSettingsTable.Change change) throws SQLException {
        database.writeTX(db -> {
            ProfitCalculatorSettingsTable.save(db, change);
            return true;
        });
    }

    public ProfitCalculatorSettingsTable.SharedSettings readProfitCalculatorSharedSettings() throws SQLException {
        return database.readTX(ProfitCalculatorSettingsTable::readSharedSettings);
    }

    public void saveProfitCalculatorSharedSettings(long expectedRevision, BigDecimal turnoverTaxVatRate)
            throws SQLException {
        database.writeTX(db -> {
            ProfitCalculatorSettingsTable.saveSharedSettings(db, expectedRevision, turnoverTaxVatRate);
            return true;
        });
    }

    public String readProfitCalculatorSimulation() throws SQLException {
        return database.readTX(db -> {
            try (var statement = db.prepareStatement("""
                    SELECT inputs - 'daysPerMonth' - 'exchangeRate' FROM profit_calculator_simulation WHERE id = 1
                    """); var row = statement.executeQuery()) {
                if (!row.next()) throw new SQLException("Shared Simulation inputs are missing.");
                return row.getString(1);
            }
        });
    }

    public void updateProfitCalculatorSimulation(String changes) throws SQLException {
        database.writeTX(db -> {
            // Merge with the latest committed row if another request saved first.
            db.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            try (var statement = db.prepareStatement("""
                    UPDATE profit_calculator_simulation
                    SET inputs = jsonb_strip_nulls((inputs || CAST(? AS jsonb)) - 'exchangeRate')
                    WHERE id = 1
                    """)) {
                statement.setString(1, changes);
                if (statement.executeUpdate() != 1) throw new SQLException("Shared Simulation inputs are missing.");
            }
            return true;
        });
    }

    public record VendorGroupCategory(String vendorGroup, String category) {
    }

    /** Read selector metadata without loading complete product records or dropping empty vendor groups. */
    public List<VendorGroupCategory> readVendorGroupCategories() throws SQLException {
        return database.readTX(db -> {
            var rows = new ArrayList<VendorGroupCategory>();
            try (var statement = db.prepareStatement("""
                    SELECT DISTINCT v.vendor_group, p.category
                    FROM vendor v
                    LEFT JOIN product p ON p.vendor = v.id
                    """);
                 var result = statement.executeQuery()) {
                while (result.next()) {
                    rows.add(new VendorGroupCategory(result.getString("vendor_group"), result.getString("category")));
                }
            }
            return rows;
        });
    }

    public Optional<ProductInfo> readProduct(String productCode) throws SQLException {
        return database.readTX(db -> ProductTable.getProducts(db).stream()
                .filter(product -> productCode.equals(product.productCode()))
                .findFirst());
    }

    public List<ProductWithVendor> readProductsWithVendor() throws SQLException {
        return database.readTX(ProductTable::getProductsWithVendor);
    }

    /**
     * Update the GMV table based on all orders in the database.
     *
     * @throws SQLException on database errors.
     */
    public void updateGMVTable() throws SQLException {
        database.writeTX(EmagMirrorDB::computeGMV);
    }

    /**
     * Compute a product's GMV without storing the result, treating the inclusive period as one bucket.
     * Uses finalized and storno snapshots and VAT-inclusive prices, following the monthly GMV rules.
     * Period membership uses the snapshots' order dates, not their modification timestamps.
     *
     * @param productCode internal product code.
     * @param startDate first order date to include.
     * @param endDate last order date to include.
     * @return GMV rounded to two decimals, or 0.00 when nothing contributes.
     * @throws NullPointerException if any argument is null.
     * @throws IllegalArgumentException if startDate is after endDate.
     * @throws SQLException on database errors.
     */
    public BigDecimal computeGMVForProduct(String productCode, LocalDate startDate, LocalDate endDate) throws SQLException {
        Objects.requireNonNull(productCode, "productCode");
        GMV.validatePeriod(startDate, endDate);
        return database.readTX(db -> GMV.computeGMVForPeriod(getOrderDataByProduct(db, productCode), startDate, endDate));
    }

    /**
     * Compute a product's GMV for several inclusive periods from one read of its full order history.
     * Each map entry supplies a period's start and end; results are keyed by the same start dates.
     * Matching snapshots outside each period remain available to the existing GMV calculation.
     *
     * @return GMV rounded to two decimals for each period, including 0.00 when nothing contributes.
     * @throws NullPointerException if the product code, periods, or either date is null.
     * @throws IllegalArgumentException if any start date is after its end date.
     * @throws SQLException on database errors.
     */
    public Map<LocalDate, BigDecimal> computeGMVForProductPeriods(
            String productCode, Map<LocalDate, LocalDate> periodEnds) throws SQLException {
        validateGMVPeriods(productCode, periodEnds);
        if (periodEnds.isEmpty()) return Map.of();
        return database.readTX(db -> computeGMVForProductPeriods(db, productCode, periodEnds));
    }

    static Map<LocalDate, BigDecimal> computeGMVForProductPeriods(
            Connection db, String productCode, Map<LocalDate, LocalDate> periodEnds) throws SQLException {
        return computeProductSalesForPeriods(db, productCode, periodEnds, SalesTaxBasis.INCLUDING_VAT, null);
    }

    /** VAT-inclusive product sales restricted to the exact selected selling-account vendor. */
    public Map<LocalDate, BigDecimal> computeGMVForProductPeriods(
            UUID vendorId, String productCode, Map<LocalDate, LocalDate> periodEnds) throws SQLException {
        Objects.requireNonNull(vendorId, "vendorId");
        validateGMVPeriods(productCode, periodEnds);
        if (periodEnds.isEmpty()) return Map.of();
        return database.readTX(db -> computeGMVForProductPeriods(db, vendorId, productCode, periodEnds));
    }

    static Map<LocalDate, BigDecimal> computeGMVForProductPeriods(
            Connection db, UUID vendorId, String productCode, Map<LocalDate, LocalDate> periodEnds) throws SQLException {
        Objects.requireNonNull(vendorId, "vendorId");
        return computeProductSalesForPeriods(db, productCode, periodEnds, SalesTaxBasis.INCLUDING_VAT, vendorId);
    }

    /**
     * Compute VAT-exclusive sales using the same period, storno and seller voucher allocation as GMV.
     * Net prices and net voucher values come directly from each order snapshot; no aggregate VAT rate
     * is assumed. The existing product attribution includes all selling accounts.
     *
     * @return net sales rounded to two decimals for each period, including 0.00 when nothing contributes.
     */
    public Map<LocalDate, BigDecimal> computeNetSalesForProductPeriods(
            String productCode, Map<LocalDate, LocalDate> periodEnds) throws SQLException {
        validateGMVPeriods(productCode, periodEnds);
        if (periodEnds.isEmpty()) return Map.of();
        return database.readTX(db -> computeNetSalesForProductPeriods(db, productCode, periodEnds));
    }

    static Map<LocalDate, BigDecimal> computeNetSalesForProductPeriods(
            Connection db, String productCode, Map<LocalDate, LocalDate> periodEnds) throws SQLException {
        return computeProductSalesForPeriods(db, productCode, periodEnds, SalesTaxBasis.EXCLUDING_VAT, null);
    }

    /** Net product sales restricted to the exact selected selling-account vendor. */
    public Map<LocalDate, BigDecimal> computeNetSalesForProductPeriods(
            UUID vendorId, String productCode, Map<LocalDate, LocalDate> periodEnds) throws SQLException {
        Objects.requireNonNull(vendorId, "vendorId");
        validateGMVPeriods(productCode, periodEnds);
        if (periodEnds.isEmpty()) return Map.of();
        return database.readTX(db -> computeNetSalesForProductPeriods(db, vendorId, productCode, periodEnds));
    }

    static Map<LocalDate, BigDecimal> computeNetSalesForProductPeriods(
            Connection db, UUID vendorId, String productCode, Map<LocalDate, LocalDate> periodEnds) throws SQLException {
        Objects.requireNonNull(vendorId, "vendorId");
        return computeProductSalesForPeriods(db, productCode, periodEnds, SalesTaxBasis.EXCLUDING_VAT, vendorId);
    }

    @Override
    public Map<LocalDate, BigDecimal> getObservedGMVForProductPeriods(
            UUID vendorId, String productCode, Map<LocalDate, LocalDate> periodEnds) throws SQLException {
        return getObservedProductSalesForPeriods(vendorId, productCode, periodEnds, SalesTaxBasis.INCLUDING_VAT);
    }

    public Map<LocalDate, BigDecimal> getObservedNetSalesForProductPeriods(
            UUID vendorId, String productCode, Map<LocalDate, LocalDate> periodEnds) throws SQLException {
        return getObservedProductSalesForPeriods(vendorId, productCode, periodEnds, SalesTaxBasis.EXCLUDING_VAT);
    }

    private Map<LocalDate, BigDecimal> getObservedProductSalesForPeriods(
            UUID vendorId, String productCode, Map<LocalDate, LocalDate> periodEnds, SalesTaxBasis taxBasis)
            throws SQLException {
        Objects.requireNonNull(vendorId, "vendorId");
        validateGMVPeriods(productCode, periodEnds);
        if (periodEnds.isEmpty()) return Map.of();
        return database.readTX(db -> GMV.computeObservedGMVForPeriods(
                getOrderDataByProduct(db, productCode, taxBasis, vendorId), periodEnds));
    }

    private static Map<LocalDate, BigDecimal> computeProductSalesForPeriods(
            Connection db, String productCode, Map<LocalDate, LocalDate> periodEnds, SalesTaxBasis taxBasis,
            UUID vendorId)
            throws SQLException {
        validateGMVPeriods(productCode, periodEnds);
        if (periodEnds.isEmpty()) return Map.of();
        var orders = getOrderDataByProduct(db, productCode, taxBasis, vendorId);
        var result = new HashMap<>(GMV.computeObservedGMVForPeriods(orders, periodEnds));
        periodEnds.keySet().forEach(start -> result.putIfAbsent(start, BigDecimal.ZERO.setScale(2)));
        return Map.copyOf(result);
    }

    private static void validateGMVPeriods(String productCode, Map<LocalDate, LocalDate> periodEnds) {
        Objects.requireNonNull(productCode, "productCode");
        Objects.requireNonNull(periodEnds, "periodEnds");
        periodEnds.forEach(GMV::validatePeriod);
    }

    /**
     * Compute a product's current GMV and contributing order lines without storing either result.
     * Both dates are inclusive, and matching snapshots outside the period remain available to the calculation.
     *
     * @throws NullPointerException if any argument is null.
     * @throws IllegalArgumentException if startDate is after endDate.
     * @throws SQLException on database errors.
     */
    public GMV.Breakdown computeGMVBreakdownForProduct(String productCode, LocalDate startDate, LocalDate endDate)
            throws SQLException {
        Objects.requireNonNull(productCode, "productCode");
        GMV.validatePeriod(startDate, endDate);
        return database.readTX(db -> GMV.computeGMVBreakdownForPeriod(
                getOrderDataByProduct(db, productCode), startDate, endDate));
    }

    /**
     * Refresh materialized views used by the cohort-based rolling return rate chart.
     * Refresh order matters because downstream views depend on upstream ones.
     *
     * @throws SQLException on database errors.
     */
    public void refreshReturnRateMaterializedViews() throws SQLException {
        database.writeTX(db -> {
            try (var s = db.prepareStatement("REFRESH MATERIALIZED VIEW orders_canonical")) {
                s.execute();
            }
            try (var s = db.prepareStatement("REFRESH MATERIALIZED VIEW sales_daily")) {
                s.execute();
            }
            try (var s = db.prepareStatement("REFRESH MATERIALIZED VIEW returns_linked")) {
                s.execute();
            }
            return true;
        });
    }

    /**
     * Retrieve GMVs for a particular month.
     *
     * @param month to retrieve.
     * @return map having the product name as the key and the GMV as the value.
     * @throws SQLException on database error.
     */
    public Map<String, BigDecimal> readGMVByMonth(YearMonth month) throws SQLException {
        return database.readTX(db -> getGMVByMonth(db, month));
    }

    public SortedMap<ProductInfo, SortedMap<YearMonth, BigDecimal>> getGMVTable() throws SQLException {
        return database.readTX(EmagMirrorDB::getGMV);
    }

    /**
     * Retrieve the full GMV table.
     *
     * @param db database connection.
     * @return map from productInfo to map of month to GMV.
     * @throws SQLException on database error
     */
    public static SortedMap<ProductInfo, SortedMap<YearMonth, BigDecimal>> getGMV(Connection db) throws SQLException {
        var rows = new TreeMap<ProductInfo, SortedMap<YearMonth, BigDecimal>>(
                Comparator.comparing(ProductInfo::name, Comparator.nullsLast(String::compareTo))
                        .thenComparing(ProductInfo::productCode, Comparator.nullsFirst(String::compareTo))
        );
        var products = getProducts(db);
        var gmvsByProduct = getAllGMVByProductCode(db);
        for (ProductInfo product : products) {
            var gmvs = gmvsByProduct.getOrDefault(product.productCode(), Map.of());
            rows.put(product, new TreeMap<>(gmvs));
        }
        return rows;
    }

    /**
     * Read database information and prepare them for inclusion in the spreadsheet.
     * Only orders with status finalized or returned matching the year are provided.
     *
     * @param year Return only orders where the date has this as its year value.
     * @return list of rows containing a list of cell groups. Each cell group is a list of cells.
     * @throws SQLException on database error
     */
    public List<List<List<Object>>> readForSheet(int year) throws SQLException {
        return database.readTX(db -> {
            List<List<List<Object>>> rows = new ArrayList<>();
            try (var s = db.prepareStatement(
                    //language=sql
                    """
                            SELECT
                              o.date,
                              o.id,
                              o.status,
                              pi.name,
                              p.quantity,
                              p.sale_price,
                              o.delivery_mode,
                              c.name,
                              c.shipping_phone,
                              c.billing_name,
                              c.billing_phone,
                              c.code,
                              o.observation,
                              v.vendor_name,
                              v.isFBE,
                              pi.message_keyword,
                              p.currency,
                              pi.product_code,
                              pi.emag_pnk,
                              p.vat,
                              o.detailed_payment_method,
                              o.payment_status,
                              CONCAT_WS(', ', c.billing_locality_id, c.billing_street, c.billing_country, c.billing_postal_code, c.billing_suburb, c.billing_city) AS billing_address,
                              CONCAT_WS(', ', c.shipping_locality_id, c.shipping_street, c.shipping_country, c.shipping_postal_code, c.shipping_suburb, c.shipping_city) AS shipping_address,
                              p.storno_qty as storno_quantity
                            FROM emag_order as o
                            LEFT JOIN customer as c
                            ON o.customer_id = c.id
                            LEFT JOIN vendor as v
                            ON o.vendor_id = v.id
                            INNER JOIN product_in_order as p
                            ON p.emag_order_surrogate_id = o.surrogate_id
                            LEFT JOIN product as pi
                            ON p.part_number_key = pi.emag_pnk
                            WHERE EXTRACT(YEAR FROM o.date) = ? AND (o.status = 4 OR o.status = 5)
                            ORDER BY o.date
                            """)) {
                s.setInt(1, year);
                try (var rs = s.executeQuery()) {
                    while (rs.next()) {
                        var priceWithoutVAT = rs.getBigDecimal(6);
                        var vatRate = new BigDecimal(rs.getString("vat"));
                        var vat = priceWithoutVAT.multiply(vatRate);
                        var priceWithVAT = priceWithoutVAT.add(vat);
                        String customerName = rs.getString(8);
                        boolean isFBE = rs.getBoolean(15);
                        String modPlata = rs.getString(21);
                        String statusPlata = modPlata.equals("RAMBURS") ? "Ramburs" : rs.getInt(22) == 1 ? "Incasata" : "Neincasata";
                        int status = rs.getInt(3);
                        int quantity = status == 5 ? -rs.getInt("storno_quantity") : rs.getInt(5);
                        var row = List.of(
                                // Group 0
                                Stream.of(
                                        toLocalDateTime(rs.getTimestamp(1)).toString(), // creation date
                                        rs.getString(2), // id
                                        Conversions.statusToString(status), // status
                                        rs.getString(18), // product code
                                        rs.getString(19), // PNK
                                        rs.getString(4), // Product name
                                        quantity, // quantity
                                        priceWithoutVAT.setScale(2, HALF_EVEN),
                                        priceWithVAT.setScale(2, HALF_EVEN),
                                        rs.getString(17), // Currency
                                        rs.getString(20), // TVA
                                        modPlata, // Mod plata
                                        statusPlata,
                                        rs.getString(7), // deliver mode
                                        customerName, // customerName
                                        customerName, // customer shipment name
                                        rs.getString(9), // customer shipping phone
                                        rs.getString("shipping_address"),
                                        rs.getString(10), // customer billing name
                                        rs.getString(11), // customer billing phone
                                        rs.getString("billing_address"),
                                        rs.getString(12), // company code
                                        rs.getString(13) // observation
                                ).map(Object.class::cast).toList(),
                                // Group 1
                                Stream.of(rs.getString(14), // vendor
                                        Conversions.booleanToFBE(isFBE) // platform
                                ).map(Object.class::cast).toList(),
                                // Group 2
                                Stream.of(isFBE, isFBE, isFBE, false).map(Object.class::cast).toList(),
                                // Group 3
                                Stream.of(rs.getString(16)).map(Object.class::cast).toList());
                        rows.add(row);
                    }
                }
            }
            return rows;
        });
    }

    /**
     * Given the vendor name, find the UUID.
     *
     * @param vendorName vendor name
     * @return UUID for vendor
     * @throws SQLException for any database errors
     */
    public UUID getVendorByName(String vendorName) throws SQLException {
        return database.readTX(db -> selectVendorIdByName(db, vendorName));
    }

    /**
     * <b>DEBUG ONLY!</b>
     *
     * <p>
     * This returns the orders, which are not fully filled for a given vendor, time range, and status.
     * </p>
     *
     * @param startTime start time inclusive
     * @param endTime   end time exclusive
     * @param vendorId  vendor UUID
     * @return Orders that are missing all dependents like products, attachments, and so on.
     * @throws SQLException for database errors.
     */
    public List<OrderResult> readOrderByDateAndHardCodedStatus(LocalDateTime startTime, LocalDateTime endTime, UUID vendorId) throws SQLException {
        return database.readTX(db -> {
            List<OrderResult> results = new ArrayList<>();
            try (var s = db.prepareStatement("SELECT * FROM emag_order WHERE vendor_id=? and modified >= ? and modified <? and status in (5)")) {
                OrderResult order;
                s.setObject(1, vendorId);
                s.setTimestamp(2, toTimestamp(startTime));
                s.setTimestamp(3, toTimestamp(endTime));
                //s.setObject(4, statusList);
                try (var rs = s.executeQuery()) {
                    while (rs.next()) {
                        order = new OrderResult(
                                "", rs.getString("id"), rs.getInt("status"), rs.getInt("is_complete"), rs.getInt("type"), rs.getString("payment_mode"),
                                rs.getInt("payment_mode_id"), rs.getString("delivery_payment_mode"), rs.getString("delivery_mode"), rs.getString("observation"),
                                new LockerDetails(rs.getString("details_id"), null, 0, null), // Assuming LockerDetails has a constructor that takes locker_id
                                toLocalDateTime(rs.getTimestamp("date")), rs.getInt("payment_status"), rs.getBigDecimal("cashed_co"), rs.getBigDecimal("cashed_cod"),
                                rs.getBigDecimal("shipping_tax"),
                                null, null, null, null, null,
                                rs.getBoolean("is_storno"),
                                rs.getBigDecimal("refunded_amount"),
                                rs.getString("refund_status"),
                                toLocalDateTime(rs.getTimestamp("maximum_date_for_shipment")),
                                toLocalDateTime(rs.getTimestamp("finalization_date")),
                                rs.getString("parent_id"),
                                rs.getString("detailed_payment_method"),
                                ProformsJson.decode(rs.getString("proforms"), rs.getString("id")),
                                rs.getString("cancellation_request"),
                                rs.getInt("has_editable_products"),
                                new CancellationReason(rs.getObject("cancellation_reason", Integer.class),
                                        rs.getString("cancellation_reason_text")),
                                rs.getObject("late_shipment", Integer.class), // Assuming late_shipment is a Timestamp
                                null, rs.getInt("emag_club"),
                                rs.getInt("weekend_delivery"),
                                toLocalDateTime(rs.getTimestamp("created")),
                                toLocalDateTime(rs.getTimestamp("modified")),
                                null,
                                "", //TODO Currency
                                "" //TODO Payment processor
                        );
                        results.add(order);
                    }
                }
            }
            return results;
        });
    }

    /**
     * Read database information and prepare them for inclusion in the spreadsheet.
     *
     * @return list of rows containing a list of cell groups. Each cell group is a list of cells.
     * @throws SQLException on database error
     */
    public List<List<Object>> readForComparisonApp() throws SQLException {
        return database.readTX(db -> {
            List<List<Object>> rows = new ArrayList<>();
            try (var s = db.prepareStatement(
                    //language=sql
                    """
                            SELECT
                              o.id,
                              v.vendor_name,
                              v.isFBE,
                              p.part_number_key,
                              o.date,
                              o.status,
                              o.type,
                              pi.name,
                              p.quantity,
                              p.sale_price,
                              o.delivery_mode,
                              c.name,
                              c.shipping_phone,
                              c.billing_name,
                              c.billing_phone,
                              c.code,
                              o.observation,
                              pi.message_keyword,
                              p.vat
                            FROM emag_order as o
                            LEFT JOIN customer as c
                            ON o.customer_id = c.id
                            LEFT JOIN vendor as v
                            ON o.vendor_id = v.id
                            LEFT JOIN product_in_order as p
                            ON p.emag_order_surrogate_id = o.surrogate_id
                            LEFT JOIN product as pi
                            ON p.part_number_key = pi.emag_pnk
                            """)) {
                try (var rs = s.executeQuery()) {
                    while (rs.next()) {
                        // var priceWithoutVAT = rs.getBigDecimal(6);
                        // var vatRate = new BigDecimal(rs.getString("vat"));
                        // var vat = priceWithoutVAT.multiply(vatRate);
                        // var priceWithVAT = priceWithoutVAT.add(vat);
                        // String customerName = rs.getString(8);
                        var row = Arrays.<Object>asList(rs.getString(1), // id
                                rs.getString(2), // company name
                                rs.getBoolean(3), // platform
                                rs.getString(4), // PNK
                                toLocalDateTime(rs.getTimestamp(5)), // creation date
                                rs.getInt(6), // status
                                rs.getInt(7) // type
                                        /*
                                        // Group 0
                                        Stream.of(
                                                toLocalDateTime(rs.getTimestamp(1)).format(formatDate), // creation date
                                                statusToString(rs.getInt(3)) // status
                                        ).map(Object.class::cast).toList(),
                                        // Group 1
                                        Stream.of(
                                                rs.getString(4),
                                                rs.getInt(5), // quantity
                                                priceWithoutVAT.setScale(2, HALF_EVEN),
                                                priceWithVAT.setScale(2, HALF_EVEN)
                                        ).map(Object.class::cast).toList(),
                                        // Group 2
                                        Stream.of(
                                                rs.getString(7), // deliver mode
                                                customerName, // customerName
                                                customerName, // customer shipment name
                                                rs.getString(9) // customer shipping phone
                                        ).map(Object.class::cast).toList(),
                                        // Group 3
                                        Stream.of(
                                                rs.getString(10), // customer billing name
                                                rs.getString(11) // customer billing phone
                                        ).map(Object.class::cast).toList(),
                                        // Group 4
                                        Stream.of(
                                                rs.getString(12), // company code
                                                rs.getString(13) // observation
                                        ).map(Object.class::cast).toList(),
                                        // Group 5
                                        Stream.of(
                                        ).map(Object.class::cast).toList(),
                                        // Group 6
                                        Stream.of(
                                                rs.getBoolean(2),
                                                rs.getBoolean(2),
                                                rs.getBoolean(2),
                                                false
                                        ).map(Object.class::cast).toList(),
                                        // Group 7
                                        Stream.of(
                                                rs.getString(16)
                                        ).map(Object.class::cast).toList()

                                        */);
                        rows.add(row);
                    }
                }
            }
            return rows;
        });
    }

    public Map<Integer, List<Product>> readAllProducts() throws SQLException {
        return database.readTX(EmagOrder::selectAllProduct);
    }

    public HashMap<String, List<ExtendedOrder>> readAllOrders(Map<Integer, List<Product>> allProducts, Map<UUID, String> allVendors) throws SQLException {
        return database.readTX(db -> EmagOrder.selectAllOrders(db, allProducts, allVendors));
    }

    public @NonNull Map<UUID, String> readVendors() throws SQLException {
        return database.readTX(Vendor::selectAllVendors);
    }

    public @NonNull Map<UUID, String> readVendorCompanies() throws SQLException {
        return database.readTX(Vendor::selectAllVendorCompanies);
    }

    public OverviewTable.OverviewData getOverview(LocalDate throughDate) throws SQLException {
        return database.readTX(db -> OverviewTable.read(db, throughDate));
    }

    public OverviewTable.RangeData getOverviewRange(LocalDate from, LocalDate to, LocalDate today) throws SQLException {
        return database.readTX(db -> OverviewTable.readRange(db, from, to, today));
    }

    public @NonNull List<Vendor> getAllVendors() throws SQLException {
        return database.readTX(Vendor::getVendors);
    }

    public @NonNull List<Brand> getAllBrands() throws SQLException {
        return database.readTX(Brand::getBrands);
    }

    public int insertBrand(String name, UUID vendor) throws SQLException {
        return database.writeTX(db -> Brand.insertBrand(db, name, vendor));
    }

    public int deleteBrand(UUID id) throws SQLException {
        return database.writeTX(db -> Brand.deleteBrand(db, id));
    }

    public int updateStornoTable() throws SQLException {
        return database.writeTX(EmagMirrorDB::stornoBackfill);
    }

    public record SalesDailyDateRange(LocalDate startDate, LocalDate endDate) {
    }

    /**
     * Return the date interval covered by the sales_daily materialized view.
     *
     * @return Optional date range; empty when sales_daily has no rows.
     */
    public @NonNull Optional<SalesDailyDateRange> getSalesDailyDateRange() throws SQLException {
        return database.readTX(db -> {
            try (var s = db.prepareStatement("""
                    SELECT MIN(sale_d) AS min_sale_date,
                           MAX(sale_d) AS max_sale_date
                    FROM sales_daily
                    """)) {
                try (var rs = s.executeQuery()) {
                    if (!rs.next()) {
                        return Optional.empty();
                    }
                    var minDate = rs.getDate("min_sale_date");
                    var maxDate = rs.getDate("max_sale_date");
                    if (minDate == null || maxDate == null) {
                        return Optional.empty();
                    }
                    return Optional.of(new SalesDailyDateRange(minDate.toLocalDate(), maxDate.toLocalDate()));
                }
            }
        });
    }

    /**
     * Return sold quantity by day for one product and one month using sales_daily.
     *
     * @param productCode selected product code.
     * @param month       selected month.
     * @return map date -> sold quantity.
     */
    public @NonNull Map<LocalDate, Long> countSalesByDayForProductAndMonth(@NonNull String productCode,
                                                                            @NonNull YearMonth month) throws SQLException {
        return database.singleReadTX(db -> {
                    var result = new HashMap<LocalDate, Long>();
                    try (var s = db.prepareStatement("""
                            SELECT sale_d AS sale_date,
                                   SUM(sold_qty)::bigint AS sold_qty
                            FROM sales_daily
                            WHERE product_code = ?
                              AND sale_d >= ?
                              AND sale_d < ?
                            GROUP BY sale_d
                            ORDER BY sale_d
                            """)) {
                        s.setString(1, productCode);
                        s.setTimestamp(2, toTimestamp(month.atDay(1).atStartOfDay()));
                        s.setTimestamp(3, toTimestamp(month.plusMonths(1).atDay(1).atStartOfDay()));
                        try (var rs = s.executeQuery()) {
                            while (rs.next()) {
                                var date = rs.getDate("sale_date").toLocalDate();
                                var oldValue = result.put(date, rs.getLong("sold_qty"));
                                require(oldValue == null, () -> "Unexpected duplicate for date %s".formatted(date));
                            }
                        }
                    }
                    return result;
                }
        );
    }

    /**
     * Return the number of storno for each product in a specific month.
     *
     * @param productCode for which to return the number of storno.
     * @return map from PNK to number of storno.
     */
    public @NonNull Map<LocalDate, Integer> countOrdersByDayForProduct(@NonNull String productCode) throws SQLException {
        return countByDayForProduct(productCode, """
                WITH picked AS (
                  SELECT DISTINCT ON (o.id, pio.part_number_key)
                         -- If we picked a status 4 row, use pio.quantity; otherwise (only 5 exists) use pio.initial_qty
                         CASE WHEN o.status = 4 THEN pio.quantity ELSE pio.initial_qty END AS picked_qty,
                         CAST(o.date AS date) AS event_date
                  FROM emag_order o
                  JOIN product_in_order pio ON o.surrogate_id = pio.emag_order_surrogate_id
                  JOIN product p ON p.emag_pnk = pio.part_number_key
                  WHERE o.status IN (4,5) AND p.product_code = ?
                  ORDER BY o.id, pio.part_number_key,
                    o.status,  -- prefer status 4; fallback to 5
                    o.surrogate_id DESC                         -- tie-breaker if needed
                )
                SELECT SUM(picked_qty) AS quantity, event_date
                FROM picked
                GROUP BY event_date
                ORDER BY event_date;
                """);
    }

    /**
     * Return the number of storno for each product in a specific month.
     *
     * @param productCode for which to return the number of storno.
     * @return map from PNK to number of storno.
     */
    public @NonNull Map<LocalDate, Integer> countStornoByDayForProduct(@NonNull String productCode) throws SQLException {
        return countByDayForProduct(productCode, """
                SELECT
                  SUM(s.quantity) AS quantity,
                  CAST(s.storno_date AS date) AS event_date
                FROM storno AS s
                JOIN product_in_order AS pio
                  ON pio.id = s.product_id
                JOIN product AS p
                  ON p.emag_pnk = pio.part_number_key
                WHERE p.product_code = ?
                GROUP BY CAST(s.storno_date AS date)
                ORDER BY event_date;
                """);
    }

    /**
     * Return the number of returns for each product in a specific month.
     *
     * @param productCode for which to return the number of storno.
     * @return map from PNK to number of storno.
     */
    public @NonNull Map<LocalDate, Integer> countReturnByDayForProduct(@NonNull String productCode) throws SQLException {
        return countByDayForProduct(productCode, """
                SELECT SUM(rp.quantity) AS quantity, CAST(r.date AS date) AS event_date
                FROM rma_result AS r
                INNER JOIN emag_returned_products AS rp ON r.emag_id = rp.emag_id
                INNER JOIN emag_order AS o ON r.order_id = o.id
                INNER JOIN product_in_order AS pio ON o.surrogate_id = pio.emag_order_surrogate_id
                INNER JOIN product AS p ON p.emag_pnk = pio.part_number_key
                WHERE r.request_status = 7 AND rp.product_id = pio.product_id AND rp.product_emag_id = pio.mkt_id AND p.product_code = ?
                GROUP BY CAST(r.date AS date)
                ORDER BY event_date;
                """);
    }

    public record RollingReturnRatePoint(LocalDate date,
                                         long soldQty,
                                         long returnedQty,
                                         Double rawRate,
                                         double smoothedRate,
                                         boolean reliable) {
    }

    /**
     * Compute a daily cohort-linked rolling return rate for one product and smooth it with a Bayesian prior.
     * The rolling sums are computed using delta events + cumulative windows for performance.
     *
     * @param productCode        product code used by the frontend.
     * @param rollDays           rolling denominator window size (for example, 90).
     * @param maxReturnDays      maximum allowed return delay from sale date (for example, 90).
     * @param priorStrength      Bayesian prior strength m (for example, 100).
     * @param reliableMinSoldQty reliability threshold flag (for example, 20 or 30).
     * @return list of daily points ordered by date.
     * @throws SQLException on database errors.
     */
    public @NonNull List<RollingReturnRatePoint> getCohortSmoothedRollingReturnRate(@NonNull String productCode,
                                                                                      int rollDays,
                                                                                      int maxReturnDays,
                                                                                      double priorStrength,
                                                                                      long reliableMinSoldQty) throws SQLException {
        // TODO: Understand if this does the expected thing, as reported values look strange.
        require(rollDays > 0, () -> "rollDays must be > 0.");
        require(maxReturnDays > 0, () -> "maxReturnDays must be > 0.");
        require(priorStrength > 0, () -> "priorStrength must be > 0.");
        require(reliableMinSoldQty >= 0, () -> "reliableMinSoldQty must be >= 0.");

        var sql = """
                WITH params AS (
                  SELECT
                    ?::int AS roll_days,
                    ?::int AS max_return_days,
                    ?::numeric AS m,
                    ?::varchar AS product_code
                ),
                sales_filtered AS (
                  SELECT
                    sd.sale_d,
                    sd.sold_qty
                  FROM sales_daily sd
                  CROSS JOIN params p
                  WHERE sd.product_code = p.product_code
                ),
                returns_filtered AS (
                  SELECT
                    rl.sale_d,
                    rl.return_d,
                    rl.returned_qty
                  FROM returns_linked rl
                  CROSS JOIN params p
                  WHERE rl.product_code = p.product_code
                    AND rl.return_d <= rl.sale_d + p.max_return_days
                    AND rl.return_d <= rl.sale_d + (p.roll_days - 1)
                ),
                all_dates AS (
                  SELECT sf.sale_d AS d
                  FROM sales_filtered sf
                  UNION ALL
                  SELECT rf.sale_d AS d
                  FROM returns_filtered rf
                  UNION ALL
                  SELECT rf.return_d AS d
                  FROM returns_filtered rf
                ),
                bounds AS (
                  SELECT MIN(d) AS min_d, MAX(d) AS max_d
                  FROM all_dates
                ),
                calendar AS (
                  SELECT
                    gs::date AS d
                  FROM bounds b
                  CROSS JOIN LATERAL generate_series(b.min_d, b.max_d, interval '1 day') gs
                  WHERE b.min_d IS NOT NULL
                    AND b.max_d IS NOT NULL
                ),
                sales_events AS (
                  SELECT sf.sale_d AS d, sf.sold_qty AS delta
                  FROM sales_filtered sf
                  UNION ALL
                  SELECT
                    (sf.sale_d + p.roll_days)::date AS d,
                    -sf.sold_qty AS delta
                  FROM sales_filtered sf
                  CROSS JOIN params p
                ),
                sales_deltas AS (
                  SELECT d, SUM(delta)::bigint AS delta
                  FROM sales_events
                  GROUP BY d
                ),
                returns_events AS (
                  SELECT rf.return_d AS d, rf.returned_qty AS delta
                  FROM returns_filtered rf
                  UNION ALL
                  SELECT
                    (rf.sale_d + p.roll_days)::date AS d,
                    -rf.returned_qty AS delta
                  FROM returns_filtered rf
                  CROSS JOIN params p
                ),
                returns_deltas AS (
                  SELECT d, SUM(delta)::bigint AS delta
                  FROM returns_events
                  GROUP BY d
                ),
                series AS (
                  SELECT
                    c.d,
                    SUM(COALESCE(sd.delta, 0)) OVER (
                      ORDER BY c.d
                      ROWS BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW
                    )::bigint AS sold_qty,
                    SUM(COALESCE(rd.delta, 0)) OVER (
                      ORDER BY c.d
                      ROWS BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW
                      )::bigint AS returned_qty
                  FROM calendar c
                  LEFT JOIN sales_deltas sd
                    ON sd.d = c.d
                  LEFT JOIN returns_deltas rd
                    ON rd.d = c.d
                ),
                totals AS (
                  SELECT
                    COALESCE(SUM(returned_qty)::numeric / NULLIF(SUM(sold_qty), 0), 0)::numeric AS p0
                  FROM series
                )
                SELECT
                  s.d AS event_date,
                  s.sold_qty,
                  s.returned_qty,
                  (s.returned_qty::double precision / NULLIF(s.sold_qty::double precision, 0)) AS raw_rate,
                  (
                    (s.returned_qty::numeric + (t.p0 * p.m))
                    / (s.sold_qty::numeric + p.m)
                  )::double precision AS smoothed_rate,
                  (s.sold_qty >= ?) AS reliable
                FROM series s
                CROSS JOIN totals t
                CROSS JOIN params p
                ORDER BY s.d;
                """;

        return database.readTX(db -> {
            var result = new ArrayList<RollingReturnRatePoint>();
            try (var s = db.prepareStatement(sql)) {
                s.setInt(1, rollDays);
                s.setInt(2, maxReturnDays);
                s.setBigDecimal(3, BigDecimal.valueOf(priorStrength));
                s.setString(4, productCode);
                s.setLong(5, reliableMinSoldQty);
                try (var rs = s.executeQuery()) {
                    while (rs.next()) {
                        result.add(
                                new RollingReturnRatePoint(
                                        rs.getDate("event_date").toLocalDate(),
                                        rs.getLong("sold_qty"),
                                        rs.getLong("returned_qty"),
                                        rs.getObject("raw_rate", Double.class),
                                        rs.getDouble("smoothed_rate"),
                                        rs.getBoolean("reliable")
                                )
                        );
                    }
                }
            }
            return result;
        });
    }

    /**
     * Return the number of orders for each product in a specific month.
     *
     * @param month for which to return the number of orders.
     * @return map from PNK to number of orders.
     */
    public @NonNull Map<String, Integer> countOrdersByMonth(@NonNull YearMonth month) throws SQLException {
        return countByMonth(month, OrderQuantityTable.MONTH_SQL);
    }

    /**
     * Return the number of orders for each product and month in a month interval.
     *
     * @param startMonth first month to return (inclusive).
     * @param endMonth   last month to return (exclusive).
     * @return map from PNK to map of month to number of orders.
     */
    public @NonNull Map<String, Map<YearMonth, Integer>> countOrdersByMonth(@NonNull YearMonth startMonth,
                                                                             @NonNull YearMonth endMonth) throws SQLException {
        return countByMonthRange(startMonth, endMonth, OrderQuantityTable.MONTHS_SQL);
    }

    /**
     * Sum product units using the Orders table's snapshot rules independently inside each inclusive period.
     * Counts span order vendors and return zero for empty periods; no storno quantities are deducted.
     */
    public Map<LocalDate, Long> countOrdersForProductPeriods(
            String pnk, Map<LocalDate, LocalDate> inclusivePeriodEnds) throws SQLException {
        OrderQuantityTable.validatePeriods(pnk, inclusivePeriodEnds);
        if (inclusivePeriodEnds.isEmpty()) return Map.of();
        return database.readTX(db -> OrderQuantityTable.countForProductPeriods(db, pnk, inclusivePeriodEnds));
    }

    /** Ordered units for one selling account, preserving the Orders table's snapshot and quantity rules. */
    public Map<LocalDate, Long> countOrdersForProductPeriods(
            UUID vendorId, String pnk, Map<LocalDate, LocalDate> inclusivePeriodEnds) throws SQLException {
        Objects.requireNonNull(vendorId, "vendorId");
        OrderQuantityTable.validatePeriods(pnk, inclusivePeriodEnds);
        if (inclusivePeriodEnds.isEmpty()) return Map.of();
        return database.readTX(db -> OrderQuantityTable.countForProductPeriods(db, vendorId, pnk, inclusivePeriodEnds));
    }

    @Override
    public Map<LocalDate, ProductSales> getProductPerformanceSales(
            UUID vendorId, String pnk, Map<LocalDate, LocalDate> periods) throws SQLException {
        return database.readTX(db -> ProductPerformanceSalesTable.read(db, vendorId, pnk, periods));
    }

    public Map<LocalDate, ProductOrders> getProductPerformanceOrders(
            UUID vendorId, String pnk, Map<LocalDate, LocalDate> inclusivePeriodEnds) throws SQLException {
        Objects.requireNonNull(vendorId, "vendorId");
        OrderQuantityTable.validatePeriods(pnk, inclusivePeriodEnds);
        if (inclusivePeriodEnds.isEmpty()) return Map.of();
        return database.readTX(db -> OrderQuantityTable.readProductOrdersForPeriods(
                db, vendorId, pnk, inclusivePeriodEnds));
    }

    /**
     * Return the number of storno for each product in a specific month.
     *
     * @param month for which to return the number of storno.
     * @return map from PNK to number of storno.
     */
    public @NonNull Map<String, Integer> countStornoByMonth(@NonNull YearMonth month) throws SQLException {
        return countByMonth(month, """
                SELECT
                  SUM(s.quantity) AS quantity,
                  p.part_number_key AS pnk
                FROM storno AS s
                JOIN emag_order AS o ON o.id = s.order_id
                JOIN product_in_order AS p ON p.id = s.product_id AND p.emag_order_surrogate_id = o.surrogate_id
                WHERE o.status = 5 AND s.storno_date >= ? AND s.storno_date < ?
                GROUP BY p.part_number_key;
                """);
    }

    /**
     * Return the number of storno for each product and month in a month interval.
     *
     * @param startMonth first month to return (inclusive).
     * @param endMonth   last month to return (exclusive).
     * @return map from PNK to map of month to number of storno.
     */
    public @NonNull Map<String, Map<YearMonth, Integer>> countStornoByMonth(@NonNull YearMonth startMonth,
                                                                             @NonNull YearMonth endMonth) throws SQLException {
        return countByMonthRange(startMonth, endMonth, MonthlyUnitCounts.STORNO_SQL);
    }

    /**
     * Return the number of returns for each product in a specific month.
     *
     * @param month for which to return the number of returns.
     * @return map from PNK to the number of returns.
     */
    public @NonNull Map<String, Integer> countReturnByMonth(@NonNull YearMonth month) throws SQLException {
        return countByMonth(month, """
                SELECT SUM(rp.quantity) AS quantity, pio.part_number_key AS pnk
                FROM rma_result AS r
                INNER JOIN emag_returned_products AS rp ON r.emag_id = rp.emag_id
                    INNER JOIN (
                        SELECT DISTINCT ON (id) id, surrogate_id, vendor_id
                        FROM emag_order
                        ORDER BY id, status DESC
                    ) AS o ON r.order_id = o.id
                INNER JOIN product_in_order AS pio ON o.surrogate_id = pio.emag_order_surrogate_id
                WHERE r.request_status = 7 AND rp.product_id = pio.product_id AND rp.product_emag_id = pio.mkt_id AND r.date >= ? AND r.date < ?
                GROUP BY pnk
                """);
    }

    /**
     * Return the number of returns for each product and month in a month interval.
     *
     * @param startMonth first month to return (inclusive).
     * @param endMonth   last month to return (exclusive).
     * @return map from PNK to map of month to number of returns.
     */
    public @NonNull Map<String, Map<YearMonth, Integer>> countReturnByMonth(@NonNull YearMonth startMonth,
                                                                             @NonNull YearMonth endMonth) throws SQLException {
        return countByMonthRange(startMonth, endMonth, MonthlyUnitCounts.RETURN_SQL);
    }

    /**
     * Return storno percentage by product and month with the percentage for month M is
     * avg(storno in M-3..M-1) / avg(orders in M-3..M-1).
     *
     * @param startMonth first month to return (inclusive).
     * @param endMonth   last month to return (exclusive).
     * @return map from PNK to map of the month to storno ratio.
     * @throws SQLException on database error.
     */
    public @NonNull Map<String, Map<YearMonth, Double>> getStornoRateByProductAndMonth(@NonNull YearMonth startMonth,
                                                                                          @NonNull YearMonth endMonth) throws SQLException {
        return getRateByProductAndMonth(startMonth, endMonth, """
                SELECT
                  p.part_number_key AS pnk,
                  DATE_TRUNC('month', s.storno_date)::date AS month_start,
                  SUM(s.quantity)::double precision AS quantity
                FROM storno AS s
                JOIN emag_order AS o ON o.id = s.order_id
                JOIN product_in_order AS p ON p.id = s.product_id AND p.emag_order_surrogate_id = o.surrogate_id
                WHERE o.status = 5
                  AND s.storno_date >= (SELECT start_month - INTERVAL '3 month' FROM params)
                  AND s.storno_date < (SELECT end_month FROM params)
                GROUP BY p.part_number_key, month_start
                """);
    }

    /**
     * Return the return percentage by product and month with the percentage for month M is
     * avg(returns in M-3..M-1) / avg(orders in M-3..M-1).
     *
     * @param startMonth first month to return (inclusive).
     * @param endMonth   last month to return (exclusive).
     * @return map from PNK to map of the month to return ratio.
     * @throws SQLException on database error.
     */
    public @NonNull Map<String, Map<YearMonth, Double>> getReturnRateByProductAndMonth(@NonNull YearMonth startMonth,
                                                                                          @NonNull YearMonth endMonth) throws SQLException {
        return getRateByProductAndMonth(startMonth, endMonth, """
                SELECT
                  pio.part_number_key AS pnk,
                  DATE_TRUNC('month', r.date)::date AS month_start,
                  SUM(rp.quantity)::double precision AS quantity
                FROM rma_result AS r
                JOIN emag_returned_products AS rp ON r.emag_id = rp.emag_id
                JOIN (
                    SELECT DISTINCT ON (id) id, surrogate_id
                    FROM emag_order
                    ORDER BY id, status DESC
                ) AS o ON r.order_id = o.id
                JOIN product_in_order AS pio ON o.surrogate_id = pio.emag_order_surrogate_id
                WHERE r.request_status = 7
                  AND rp.product_id = pio.product_id
                  AND rp.product_emag_id = pio.mkt_id
                  AND r.date >= (SELECT start_month - INTERVAL '3 month' FROM params)
                  AND r.date < (SELECT end_month FROM params)
                GROUP BY pio.part_number_key, month_start
                """);
    }

    public Set<PublicKeyCredentialDescriptor> getCredentialIdsForUsername(String username) throws SQLException {
        return database.readTX(db -> PassKey.getCredentialIdsForUsername(db, username));
    }

    public Optional<ByteArray> getUserHandleForUsername(String username) throws SQLException {
        return database.readTX(db -> PassKey.getUserHandleForUsername(db, username));
    }

    public Optional<String> getUsernameForUserHandle(ByteArray userHandle) throws SQLException {
        return database.readTX(db -> PassKey.getUsernameForUserHandle(db, userHandle));
    }

    public Optional<PassKey.User> getUserForUserHandle(ByteArray userHandle) throws SQLException {
        return database.readTX(db -> PassKey.getUserForUserHandle(db, userHandle));
    }

    public List<PassKey.AdminUser> listUsers() throws SQLException {
        return database.readTX(PassKey::listUsers);
    }

    public int updateUserRole(long userId, PassKey.Role role) throws SQLException {
        return database.writeTX(db -> PassKey.updateUserRole(db, userId, role));
    }

    public int deleteUser(long userId) throws SQLException {
        return database.writeTX(db -> PassKey.deleteUser(db, userId));
    }

    public Optional<RegisteredCredential> lookup(ByteArray credentialId, ByteArray userHandle) throws SQLException {
        return database.readTX(db -> PassKey.lookup(db, credentialId, userHandle));
    }

    public Set<RegisteredCredential> lookupAll(ByteArray credentialId) throws SQLException {
        return database.readTX(db -> PassKey.lookupAll(db, credentialId));
    }

    public int insertCredential(long userId,
                                ByteArray credentialId,
                                ByteArray publicKeyCose,
                                long signCount,
                                String label) throws SQLException {
        return database.writeTX(db -> PassKey.insertCredential(db, userId, credentialId, publicKeyCose, signCount, label));
    }

    public int updateSignCountAndLastUsed(ByteArray credentialId, long newSignCount) throws SQLException {
        return database.writeTX(db -> PassKey.updateSignCountAndLastUsed(db, credentialId, newSignCount));
    }

    public Optional<String> findOptionsJson(long id, String flow) throws SQLException {
        return database.readTX(db -> PassKey.findOptionsJson(db, id, flow));
    }

    public Optional<Long> findUserIdByUsername(String username) throws SQLException {
        return database.readTX(db -> PassKey.findUserIdByUsername(db, username));
    }

    public Optional<Long> insertUser(String username) throws SQLException {
        return database.writeTX(db -> PassKey.insertUser(db, username));
    }

    public long findUser(long challengeId) throws SQLException {
        return database.readTX(db -> PassKey.findUser(db, challengeId));
    }

    public byte[] findUserHandleByUserID(long userID) throws SQLException {
        return database.readTX(db -> PassKey.findUserHandleByUserID(db, userID));
    }

    public int markUsed(long id) throws SQLException {
        return database.writeTX(db -> PassKey.markUsed(db, id));
    }

    public long insertAssertionRequest(Long userIdNullable, String rpId, String origin, String requestJson, Instant expiresAt) throws SQLException {
        return database.writeTX(db -> PassKey.insertAssertionRequest(db, userIdNullable, rpId, origin, requestJson, expiresAt));
    }

    public long insertAdminAssertionRequest(long userId, String rpId, String origin, String requestJson,
                                            Instant expiresAt, String purpose) throws SQLException {
        return database.writeTX(db -> PassKey.insertAdminAssertionRequest(db, userId, rpId, origin,
                requestJson, expiresAt, purpose));
    }

    public Optional<String> findAdminAssertionRequest(long id, long userId, String purpose) throws SQLException {
        return database.readTX(db -> PassKey.findAdminAssertionRequest(db, id, userId, purpose));
    }

    public boolean consumeAdminAssertionRequest(long id, long userId, String purpose) throws SQLException {
        return database.writeTX(db -> PassKey.consumeAdminAssertionRequest(db, id, userId, purpose));
    }

    public long insertRegistrationOptions(long userId, String rpId, String origin, String optionsJson, Instant expiresAt) throws SQLException {
        return database.writeTX(db -> PassKey.insertRegistrationOptions(db, userId, rpId, origin, optionsJson, expiresAt));
    }

    private @NonNull HashMap<LocalDate, Integer> countByDayForProduct(@NonNull final String productCode, @NonNull final String sql) throws SQLException {
        return database.singleReadTX(db -> {
                    var result = new HashMap<LocalDate, Integer>();
                    try (var s = db.prepareStatement(sql)) {
                        s.setString(1, productCode);
                        try (var rs = s.executeQuery()) {
                            while (rs.next()) {
                                var date = toLocalDate(rs.getTimestamp("event_Date"));
                                var oldValue = result.put(date, rs.getInt("quantity"));
                                require(oldValue == null, () -> "Unexpected duplicate for date %s".formatted(date));
                            }
                        }
                    }
                    return result;
                }
        );
    }

    private @NonNull HashMap<String, Integer> countByMonth(@NonNull final YearMonth month, @NonNull final String sql) throws SQLException {
        return database.singleReadTX(db -> {
                    var result = new HashMap<String, Integer>();
                    try (var s = db.prepareStatement(sql)) {
                        s.setTimestamp(1, toTimestamp(month.atDay(1).atStartOfDay()));
                        s.setTimestamp(2, toTimestamp(month.plusMonths(1).atDay(1).atStartOfDay()));
                        try (var rs = s.executeQuery()) {
                            while (rs.next()) {
                                var pnk = rs.getString("pnk");
                                var oldValue = result.put(pnk, rs.getInt("quantity"));
                                require(oldValue == null, () -> "Unexpected duplicate for PNK %s".formatted(pnk));
                            }
                        }
                    }
                    return result;
                }
        );
    }

    private @NonNull Map<String, Map<YearMonth, Integer>> countByMonthRange(@NonNull YearMonth startMonth,
                                                                           @NonNull YearMonth endMonth,
                                                                           @NonNull String sql) throws SQLException {
        require(startMonth.isBefore(endMonth), () -> "Invalid month interval: [%s, %s).".formatted(startMonth, endMonth));
        return database.singleReadTX(db -> MonthlyUnitCounts.read(db, startMonth, endMonth, sql, null));
    }

    private @NonNull HashMap<String, Map<YearMonth, Double>> getRateByProductAndMonth(@NonNull final YearMonth startMonth,
                                                                                        @NonNull final YearMonth endMonth,
                                                                                        @NonNull final String numeratorAggregationSQL) throws SQLException {
        require(startMonth.isBefore(endMonth), () -> "Invalid month interval: [%s, %s).".formatted(startMonth, endMonth));
        var sql = """
                WITH params AS (
                    SELECT ?::timestamp AS start_month,
                           ?::timestamp AS end_month
                ),
                months AS (
                    SELECT generate_series(
                        (SELECT (start_month - INTERVAL '3 month')::date FROM params),
                        (SELECT (end_month - INTERVAL '1 month')::date FROM params),
                        INTERVAL '1 month'
                    )::date AS month_start
                ),
                products AS (
                    SELECT p.emag_pnk AS pnk
                    FROM product AS p
                ),
                orders_agg AS (
                    WITH picked AS (
                        SELECT DISTINCT ON (o.id, pio.part_number_key)
                            CASE WHEN o.status = 4 THEN pio.quantity ELSE pio.initial_qty END AS picked_qty,
                            pio.part_number_key AS pnk,
                            DATE_TRUNC('month', o.date)::date AS month_start
                        FROM emag_order AS o
                        JOIN product_in_order AS pio ON o.surrogate_id = pio.emag_order_surrogate_id
                        WHERE o.status IN (4,5)
                          AND o.date >= (SELECT start_month - INTERVAL '3 month' FROM params)
                          AND o.date < (SELECT end_month FROM params)
                        ORDER BY o.id, pio.part_number_key, o.status, o.surrogate_id DESC
                    )
                    SELECT pnk, month_start, SUM(picked_qty)::double precision AS quantity
                    FROM picked
                    GROUP BY pnk, month_start
                ),
                numerator_agg AS (
                    %s
                ),
                base AS (
                    SELECT
                        p.pnk,
                        m.month_start,
                        COALESCE(n.quantity, 0) AS numerator_quantity,
                        COALESCE(o.quantity, 0) AS orders_quantity
                    FROM products AS p
                    CROSS JOIN months AS m
                    LEFT JOIN numerator_agg AS n ON n.pnk = p.pnk AND n.month_start = m.month_start
                    LEFT JOIN orders_agg AS o ON o.pnk = p.pnk AND o.month_start = m.month_start
                ),
                with_window AS (
                    SELECT
                        pnk,
                        month_start,
                        AVG(numerator_quantity) OVER (
                            PARTITION BY pnk
                            ORDER BY month_start
                            ROWS BETWEEN 3 PRECEDING AND 1 PRECEDING
                        ) AS numerator_avg,
                        AVG(orders_quantity) OVER (
                            PARTITION BY pnk
                            ORDER BY month_start
                            ROWS BETWEEN 3 PRECEDING AND 1 PRECEDING
                        ) AS orders_avg
                    FROM base
                )
                SELECT
                    pnk,
                    month_start,
                    CASE
                        WHEN orders_avg IS NULL OR orders_avg = 0 THEN NULL
                        ELSE numerator_avg / orders_avg
                    END AS ratio
                FROM with_window
                WHERE month_start >= (SELECT start_month::date FROM params)
                ORDER BY pnk, month_start;
                """.formatted(numeratorAggregationSQL);

        return database.singleReadTX(db -> {
            var result = new HashMap<String, Map<YearMonth, Double>>();
            try (var s = db.prepareStatement(sql)) {
                s.setTimestamp(1, toTimestamp(startMonth.atDay(1).atStartOfDay()));
                s.setTimestamp(2, toTimestamp(endMonth.atDay(1).atStartOfDay()));
                try (var rs = s.executeQuery()) {
                    while (rs.next()) {
                        var pnk = rs.getString("pnk");
                        var month = toYearMonth(rs.getDate("month_start"));
                        var ratio = rs.getObject("ratio", Double.class);
                        result.computeIfAbsent(pnk, _ -> new HashMap<>()).put(month, ratio);
                    }
                }
            }
            return result;
        });
    }

    /**
     * Computes the delta between product_in_order.storno_qty and what's already recorded in
     * the storno table, then inserts the missing amount (positive or negative) using the
     * emag_order.modified timestamp as storno_date.
     *
     * @return number of rows inserted into storno
     */
    private static int stornoBackfill(Connection db) throws SQLException {
        try (var s = db.prepareStatement("""
                WITH cancelled AS (
                  SELECT
                    o.id  AS order_id,
                    p.id  AS product_id,
                    COALESCE(p.storno_qty, 0) AS storno_qty,
                    o.modified AS storno_date
                  FROM emag_order o
                  JOIN product_in_order p
                    ON p.emag_order_surrogate_id = o.surrogate_id
                  WHERE o.status = 5
                    AND COALESCE(p.storno_qty, 0) <> 0
                ),
                already AS (
                  SELECT
                    s.order_id,
                    s.product_id,
                    SUM(s.quantity) AS already_qty
                  FROM storno s
                  GROUP BY s.order_id, s.product_id
                ),
                to_insert AS (
                  SELECT
                    c.storno_date,
                    c.order_id,
                    c.product_id,
                    (c.storno_qty - COALESCE(a.already_qty, 0)) AS delta_qty
                  FROM cancelled c
                  LEFT JOIN already a
                    ON a.order_id = c.order_id
                   AND a.product_id = c.product_id
                )
                INSERT INTO storno (storno_date, order_id, product_id, quantity)
                SELECT
                  storno_date,
                  order_id,
                  product_id,
                  delta_qty
                FROM to_insert
                WHERE delta_qty <> 0
                """)) {
            return s.executeUpdate();
        }
    }

    private static boolean computeGMV(Connection db) throws SQLException {
        var products = getProductCodes(db);
        for (String productCode : products) {
            var ordersWithProduct = getOrderDataByProduct(db, productCode);
            computeAndStoreGMVForProduct(db, productCode, ordersWithProduct);
        }
        return true;
    }

    private List<EmployeeSheetData> getOrderDataByProductAndTime(Connection db, String pnk, LocalDateTime startTime, LocalDateTime endTime) throws SQLException {
        var list = new ArrayList<EmployeeSheetData>();
        try (var s = db.prepareStatement(
                //language=postgres-sql
                """
                        SELECT
                          o.id,
                          p.quantity,
                          p.sale_price,
                          c.legal_entity,
                          o.date,
                          pi.name AS product_name,
                          p.part_number_key,
                          c.name,
                          c.billing_name,
                          c.billing_phone,
                          CONCAT_WS(', ', c.billing_locality_id, c.billing_street, c.billing_country, c.billing_postal_code, c.billing_suburb, c.billing_city) AS billing_address,
                          c.name AS customer_name,
                          c.shipping_phone,
                          CONCAT_WS(', ', c.shipping_locality_id, c.shipping_street, c.shipping_country, c.shipping_postal_code, c.shipping_suburb, c.shipping_city) AS shipping_address,
                          o.delivery_mode,
                          p.currency,
                          p.vat,
                          o.status,
                          v.vendor_name,
                          c.shipping_suburb,
                          c.shipping_city
                        FROM emag_order as o
                        LEFT JOIN customer as c
                        ON o.customer_id = c.id
                        LEFT JOIN vendor as v
                        ON o.vendor_id = v.id
                        INNER JOIN product_in_order as p
                        ON p.emag_order_surrogate_id = o.surrogate_id
                        LEFT JOIN product as pi
                        ON p.part_number_key = pi.emag_pnk
                        WHERE (o.status = 4 OR o.status = 5) AND p.part_number_key = ? AND ? < o.date AND o.date < ?
                        ORDER BY o.date
                        """)) {
            s.setString(1, pnk);
            s.setTimestamp(2, toTimestamp(startTime));
            s.setTimestamp(3, toTimestamp(endTime));
            try (var rs = s.executeQuery()) {
                while (rs.next()) {
                    var priceWithoutVAT = rs.getBigDecimal("sale_price");
                    var vatRate = new BigDecimal(rs.getString("vat"));
                    var vat = priceWithoutVAT.multiply(vatRate);
                    var priceWithVAT = priceWithoutVAT.add(vat);
                    var data = new EmployeeSheetData(
                            rs.getString("id"),
                            rs.getString("vendor_name"),
                            rs.getInt("quantity"),
                            priceWithVAT,
                            rs.getInt("legal_entity") > 0,
                            toLocalDateTime(rs.getTimestamp("date")),
                            rs.getString("product_name"),
                            rs.getString("part_number_key"),
                            rs.getString("customer_name"),
                            rs.getString("billing_name"),
                            rs.getString("billing_phone"),
                            rs.getString("billing_address"),
                            rs.getString("shipping_suburb"),
                            rs.getString("shipping_city"),
                            rs.getString("customer_name"),
                            rs.getString("shipping_phone"),
                            rs.getString("shipping_address"),
                            rs.getString("delivery_mode"),
                            false
                    );
                    list.add(data);

                }
            }
        }
        return list;
    }

    private enum SalesTaxBasis { INCLUDING_VAT, EXCLUDING_VAT }

    private static Map<String, List<POInfo>> getOrderDataByProduct(Connection db, String productCode) throws SQLException {
        return getOrderDataByProduct(db, productCode, SalesTaxBasis.INCLUDING_VAT);
    }

    private static Map<String, List<POInfo>> getOrderDataByProduct(
            Connection db, String productCode, SalesTaxBasis taxBasis) throws SQLException {
        return getOrderDataByProduct(db, productCode, taxBasis, null);
    }

    private static Map<String, List<POInfo>> getOrderDataByProduct(
            Connection db, String productCode, SalesTaxBasis taxBasis, UUID vendorId) throws SQLException {
        var result = new HashMap<String, List<POInfo>>();
        try (var s = db.prepareStatement("""
                SELECT p.name AS productName,
                seller_voucher.total AS sellerVoucherTotal,
                seller_voucher.net_total AS sellerVoucherNetTotal,
                pio.quantity AS quantity,
                pio.initial_qty AS initialQuantity,
                pio.storno_qty AS stornoQuantity,
                pio.sale_price AS salePrice,
                pio.vat AS vat,
                pio.created, pio.modified,
                o.status AS orderStatus,
                o.date AS orderDate,
                o.modified,
                o.id AS orderId,
                o.surrogate_id AS orderSurrogateId,
                pio.id AS pioId
                FROM product_in_order AS pio
                INNER JOIN product AS p ON p.emag_pnk = pio.part_number_key
                INNER JOIN emag_order AS o ON pio.emag_order_surrogate_id = o.surrogate_id
                LEFT JOIN LATERAL (
                    SELECT SUM(COALESCE(v.value, 0) + COALESCE(v.vat_value, 0)) AS total,
                           SUM(COALESCE(v.value, 0)) AS net_total
                    FROM voucher_split AS v
                    WHERE v.product_id = pio.id AND v.emag_order_surrogate_id = pio.emag_order_surrogate_id
                      AND v.offered_by = 'seller'
                ) AS seller_voucher ON TRUE
                WHERE p.product_code = ? AND (o.status = 4 OR o.status = 5)
                """ + (vendorId == null ? "" : "AND o.vendor_id = ?\n") + """
                ORDER BY o.id, o.status
                """)) {
            s.setObject(1, productCode);
            if (vendorId != null) s.setObject(2, vendorId);
            try (var rs = s.executeQuery()) {
                while (rs.next()) {
                    var orderId = rs.getString("orderId");
                    var poInfos = result.getOrDefault(orderId, new ArrayList<>());
                    var quantity = rs.getInt("quantity");
                    var initialQuantity = rs.getInt("initialQuantity");
                    var stornoQuantity = rs.getInt("stornoQuantity");
                    var salePrice = rs.getBigDecimal("salePrice");
                    var price = salePrice;
                    if (taxBasis == SalesTaxBasis.INCLUDING_VAT) {
                        var vat = new BigDecimal(rs.getString("vat"));
                        price = vat.add(BigDecimal.ONE).multiply(salePrice).setScale(2, HALF_EVEN);
                    }
                    var poInfo = new POInfo(
                            orderId,
                            rs.getInt("orderSurrogateId"),
                            toLocalDate(rs.getTimestamp("orderDate")),
                            rs.getInt("orderStatus"),
                            rs.getInt("pioId"),
                            rs.getString("productName"),
                            quantity,
                            initialQuantity,
                            stornoQuantity,
                            price,
                            rs.getBigDecimal(taxBasis == SalesTaxBasis.INCLUDING_VAT
                                    ? "sellerVoucherTotal" : "sellerVoucherNetTotal")
                    );
                    poInfos.add(poInfo);
                    result.put(orderId, poInfos);
                }

            }
        }
        return result;
    }
}
