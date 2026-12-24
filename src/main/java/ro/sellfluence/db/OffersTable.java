package ro.sellfluence.db;

import com.fasterxml.jackson.annotation.JsonFormat;
import ro.sellfluence.emagdashboard.Offer;
import ro.sellfluence.emagdashboard.OffersData;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** Writes the complete record graph of one vendor's daily offers snapshot. */
public class OffersTable {
    private OffersTable() {
    }

    // A vendor's downloaded snapshot can contain offers from other sellers, including its non-FBE account.
    static final String REPORT_SELLER_MATCH = """
            lower(regexp_replace(o.seller_name, '^[[:space:]]+|[[:space:]]+$', '', 'g'))
                = nullif(lower(regexp_replace(v.vendor_name, '^[[:space:]]+|[[:space:]]+$', '', 'g')), '')
            """;

    static final String REPORT_API_MATCH = """
            a.status IN (0, 1) AND regexp_replace(a.part_number_key, '^[[:space:]]+|[[:space:]]+$', '', 'g') = ?
            """;

    /**
     * Select the account's offer once per captured day. A complete snapshot without that seller's
     * listing is an observation too: it clears a previously displayed quantity without inventing zero.
     */
    private static String reportOfferDays(String dates) {
        return """
                WITH report_days AS (
                    SELECT s.vendor_id, s.fetch_date, s.visits_fetched_at,
                           COUNT(o.offer_id) AS matching_offers,
                           CASE WHEN COUNT(o.offer_id) = 1 THEN MIN(o.offer_id) END AS offer_id
                    FROM offers_snapshot AS s
                    JOIN vendor AS v ON v.id = s.vendor_id
                    LEFT JOIN offers_offer AS o ON o.vendor_id = s.vendor_id AND o.fetch_date = s.fetch_date
                        AND regexp_replace(o.doc_product_part_number_key,
                            '^[[:space:]]+|[[:space:]]+$', '', 'g') = ?
                        AND %s
                    WHERE s.vendor_id = ? AND %s
                    GROUP BY s.vendor_id, s.fetch_date, s.visits_fetched_at
                )
                """.formatted(REPORT_SELLER_MATCH, dates);
    }

    /**
     * An API snapshot owns the whole day, even if the product was absent or ambiguous. Retain
     * dashboard days before API collection and during gaps. Older API snapshots had no ratings.
     */
    private static String hybridReportDays(String dates, boolean ratings) {
        return reportOfferDays(dates) + """
                , api_days AS (
                    SELECT s.vendor_id, s.fetch_date, COUNT(a.position) AS matching_offers,
                           CASE WHEN COUNT(a.position) = 1 THEN MIN(a.page_number) END AS page_number,
                           CASE WHEN COUNT(a.position) = 1 THEN MIN(a.position) END AS position
                    FROM api_product_offer_snapshot s
                    LEFT JOIN api_product_offer a ON a.vendor_id = s.vendor_id AND a.fetch_date = s.fetch_date
                        AND %s
                    WHERE s.vendor_id = ? AND %s %s
                    GROUP BY s.vendor_id, s.fetch_date
                ), dashboard_days AS (
                    SELECT d.* FROM report_days d
                    WHERE NOT EXISTS (
                        SELECT 1 FROM api_days a WHERE a.vendor_id = d.vendor_id AND a.fetch_date = d.fetch_date
                    )
                )
                """.formatted(REPORT_API_MATCH, dates, ratings ? "AND s.campaign_ratings_enabled" : "");
    }

    /** One captured day with this seller's offer count; salesPrice includes VAT and has two decimals. */
    public record DailyProductOffer(LocalDate fetchDate, long matchingOffers, Integer stock, BigDecimal salesPrice) {
    }

    /** Observed rolling counters; snapshot date is the collection date, not a verified metric period end. */
    public record ProductVisits(String status, Long visits14, Long visits30,
                                @JsonFormat(shape = JsonFormat.Shape.STRING) LocalDate snapshotDate,
                                @JsonFormat(shape = JsonFormat.Shape.STRING) OffsetDateTime fetchedAt, boolean stale) {
    }

    /** eMAG classification observed on one day; it is not an aggregate over the report interval. */
    public record ProductHotness(String status, String hotnessType, String hotnessName,
                                 @JsonFormat(shape = JsonFormat.Shape.STRING) LocalDate snapshotDate, boolean fromApi) {
        public ProductHotness(String status, String hotnessType, String hotnessName, LocalDate snapshotDate) {
            this(status, hotnessType, hotnessName, snapshotDate, false);
        }

        static ProductHotness campaign(LocalDate date, int code) {
            return switch (code) {
                case 1 -> new ProductHotness("available", "super_hot", "Super Hot", date, true);
                case 2 -> new ProductHotness("available", "hot", "Hot", date, true);
                case 3 -> new ProductHotness("available", "regular", "Regular", date, true);
                case 4 -> new ProductHotness("available", "cold", "Cold", date, true);
                case 5 -> new ProductHotness("available", "super_cold", "Super Cold", date, true);
                default -> new ProductHotness("missing", null, null, date, true);
            };
        }
    }

    static ProductVisits getLatestProductVisits(Connection db, UUID vendorId, String pnk, LocalDate today)
            throws SQLException {
        Objects.requireNonNull(db, "db");
        Objects.requireNonNull(vendorId, "vendorId");
        Objects.requireNonNull(today, "today");
        if (pnk == null || pnk.isBlank()) return new ProductVisits("missing", null, null, null, null, false);
        try (var statement = db.prepareStatement("""
                WITH latest AS (
                    SELECT fetch_date, visits_fetched_at
                    FROM offers_snapshot
                    WHERE vendor_id = ? AND visits_fetched_at IS NOT NULL AND fetch_date <= ?
                    ORDER BY fetch_date DESC LIMIT 1
                )
                SELECT s.fetch_date, s.visits_fetched_at,
                       COUNT(o.offer_id) AS matching_offers,
                       COUNT(o.offer_id) FILTER (WHERE o.ext_stock <> 0) AS preferred_offers,
                       MAX(o.product_performance_visits_last14) AS visits14,
                       MAX(o.product_performance_visits) AS visits30,
                       MAX(o.product_performance_visits_last14) FILTER (WHERE o.ext_stock <> 0) AS preferred_visits14,
                       MAX(o.product_performance_visits) FILTER (WHERE o.ext_stock <> 0) AS preferred_visits30
                FROM latest AS s
                LEFT JOIN offers_offer AS o ON o.vendor_id = ? AND o.fetch_date = s.fetch_date
                    AND regexp_replace(o.doc_product_part_number_key,
                        '^[[:space:]]+|[[:space:]]+$', '', 'g') = ?
                GROUP BY s.fetch_date, s.visits_fetched_at
                """)) {
            statement.setObject(1, vendorId);
            statement.setObject(2, today);
            statement.setObject(3, vendorId);
            statement.setString(4, pnk.strip());
            try (var rows = statement.executeQuery()) {
                if (!rows.next()) return new ProductVisits("missing", null, null, null, null, false);
                long preferred = rows.getLong("preferred_offers");
                long matching = preferred == 0 ? rows.getLong("matching_offers") : preferred;
                return readProductVisits(rows, matching, preferred == 0 ? "" : "preferred_",
                        rows.getObject("fetch_date", LocalDate.class).isBefore(today));
            }
        }
    }

    /**
     * Read exact closing-day observations in one query. Every requested date has an entry; missing
     * dates never borrow a neighbouring rolling counter. Historical observations are not stale merely
     * because their closing date is in the past, and imported snapshots have no live provenance.
     */
    static Map<LocalDate, ProductVisits> getProductVisitsForDates(
            Connection db, UUID vendorId, String pnk, Collection<LocalDate> dates) throws SQLException {
        Objects.requireNonNull(db, "db");
        Objects.requireNonNull(vendorId, "vendorId");
        var requestedDates = Set.copyOf(Objects.requireNonNull(dates, "dates"));
        if (requestedDates.isEmpty()) return Map.of();
        var result = new HashMap<LocalDate, ProductVisits>();
        requestedDates.forEach(date -> result.put(date, new ProductVisits("missing", null, null, null, null, false)));
        if (pnk == null || pnk.isBlank()) return Map.copyOf(result);

        var sqlDates = db.createArrayOf("date", requestedDates.stream().map(java.sql.Date::valueOf).toArray());
        var days = reportOfferDays("s.fetch_date = ANY (?) AND s.visits_fetched_at IS NOT NULL");
        try (var statement = db.prepareStatement(days + """
                SELECT d.fetch_date, d.visits_fetched_at, d.matching_offers,
                       o.product_performance_visits_last14 AS visits14, o.product_performance_visits AS visits30
                FROM report_days AS d
                LEFT JOIN offers_offer AS o USING (vendor_id, fetch_date, offer_id)
                """)) {
            statement.setString(1, pnk.strip());
            statement.setObject(2, vendorId);
            statement.setArray(3, sqlDates);
            try (var rows = statement.executeQuery()) {
                while (rows.next()) {
                    var visits = readProductVisits(rows, rows.getLong("matching_offers"), "", false);
                    result.put(visits.snapshotDate(), visits);
                }
            }
        } finally {
            sqlDates.free();
        }
        return Map.copyOf(result);
    }

    /**
     * Match a rating by both seller product ID and PNK. Dashboard-only history retains the
     * classification from the unique seller's offer, even before visits provenance was recorded.
     */
    static Map<LocalDate, ProductHotness> getProductHotnessForDates(
            Connection db, UUID vendorId, String pnk, Collection<LocalDate> dates) throws SQLException {
        Objects.requireNonNull(db, "db");
        Objects.requireNonNull(vendorId, "vendorId");
        var requestedDates = Set.copyOf(Objects.requireNonNull(dates, "dates"));
        if (requestedDates.isEmpty()) return Map.of();
        var result = new HashMap<LocalDate, ProductHotness>();
        requestedDates.forEach(date -> result.put(date, new ProductHotness("missing", null, null, null)));
        if (pnk == null || pnk.isBlank()) return Map.copyOf(result);

        var sqlDates = db.createArrayOf("date", requestedDates.stream().map(java.sql.Date::valueOf).toArray());
        try (var statement = db.prepareStatement(hybridReportDays("s.fetch_date = ANY (?)", true) + """
                SELECT d.fetch_date, d.matching_offers, stock.hotness_type, stock.hotness_name,
                       false AS from_api, NULL AS performance
                FROM dashboard_days AS d
                LEFT JOIN offers_stock AS stock USING (vendor_id, fetch_date, offer_id)
                UNION ALL
                SELECT d.fetch_date, d.matching_offers, NULL, NULL, true, r.performance
                FROM api_days d
                LEFT JOIN api_product_offer a USING (vendor_id, fetch_date, page_number, position)
                LEFT JOIN api_product_offer_rating r ON r.vendor_id = d.vendor_id AND r.fetch_date = d.fetch_date
                    AND a.status = 1 AND r.offer_id = a.id AND r.pnk = ?
                """)) {
            for (int offset : new int[]{0, 3}) {
                statement.setString(offset + 1, pnk.strip());
                statement.setObject(offset + 2, vendorId);
                statement.setArray(offset + 3, sqlDates);
            }
            statement.setString(7, pnk.strip());
            try (var rows = statement.executeQuery()) {
                while (rows.next()) {
                    var date = rows.getObject("fetch_date", LocalDate.class);
                    boolean fromApi = rows.getBoolean("from_api");
                    if (rows.getLong("matching_offers") > 1) {
                        result.put(date, new ProductHotness("ambiguous", null, null, date, fromApi));
                    } else if (fromApi) {
                        result.put(date, ProductHotness.campaign(date, rows.getInt("performance")));
                    } else {
                        var type = rows.getString("hotness_type");
                        var name = rows.getString("hotness_name");
                        if (type != null && type.isBlank()) type = null;
                        if (name != null && name.isBlank()) name = null;
                        var status = type == null && name == null ? "missing" : "available";
                        result.put(date, new ProductHotness(status, type, name, date));
                    }
                }
            }
        } finally {
            sqlDates.free();
        }
        return Map.copyOf(result);
    }

    private static ProductVisits readProductVisits(ResultSet rows, long matching, String prefix, boolean stale)
            throws SQLException {
        var date = rows.getObject("fetch_date", LocalDate.class);
        var fetchedAt = rows.getObject("visits_fetched_at", OffsetDateTime.class);
        if (matching > 1) {
            return new ProductVisits("ambiguous", null, null, date, fetchedAt, stale);
        }
        var visits14 = rows.getObject(prefix + "visits14", Long.class);
        var visits30 = rows.getObject(prefix + "visits30", Long.class);
        var status = visits14 == null && visits30 == null ? "missing" : "available";
        return new ProductVisits(status, visits14, visits30, date, fetchedAt, stale);
    }


    static List<DailyProductOffer> getDailyProductOffers(Connection db, UUID vendorId, String pnk,
                                                         LocalDate firstDate, LocalDate lastDate) throws SQLException {
        Objects.requireNonNull(db, "db");
        Objects.requireNonNull(vendorId, "vendorId");
        if (pnk == null || pnk.isBlank()) return List.of();

        var result = new ArrayList<DailyProductOffer>();
        try (var statement = db.prepareStatement(hybridReportDays("s.fetch_date BETWEEN ? AND ?", false) + """
                SELECT d.fetch_date, d.matching_offers, o.ext_stock AS stock,
                       o.ext_sale_price AS net_sales_price, os.vat_id
                FROM dashboard_days AS d
                LEFT JOIN offers_offer AS o USING (vendor_id, fetch_date, offer_id)
                LEFT JOIN offers_stock AS os USING (vendor_id, fetch_date, offer_id)
                UNION ALL
                SELECT d.fetch_date, d.matching_offers, COALESCE(a.general_stock, (
                           SELECT CASE WHEN COUNT(*) = COUNT(w.value) THEN SUM(w.value) END
                           FROM api_product_offer_warehouse_value w
                           WHERE w.vendor_id = a.vendor_id AND w.fetch_date = a.fetch_date
                               AND w.page_number = a.page_number AND w.offer_position = a.position AND w.kind = 'stock'
                       )), a.sale_price, a.vat_id
                FROM api_days d
                LEFT JOIN api_product_offer a USING (vendor_id, fetch_date, page_number, position)
                ORDER BY fetch_date
                """)) {
            for (int offset : new int[]{0, 4}) {
                statement.setString(offset + 1, pnk.strip());
                statement.setObject(offset + 2, vendorId);
                statement.setObject(offset + 3, firstDate);
                statement.setObject(offset + 4, lastDate);
            }
            try (var rows = statement.executeQuery()) {
                while (rows.next()) {
                    result.add(new DailyProductOffer(rows.getObject("fetch_date", LocalDate.class),
                            rows.getLong("matching_offers"), reportInteger(rows, "stock"),
                            EmagRomaniaVat.grossPrice(rows.getBigDecimal("net_sales_price"),
                                    reportInteger(rows, "vat_id"))));
                }
            }
        }
        return List.copyOf(result);
    }

    // Warehouse sums and API identifiers are BIGINT. Values outside the report range are unknown.
    private static Integer reportInteger(ResultSet rows, String column) throws SQLException {
        long value = rows.getLong(column);
        return rows.wasNull() || value < Integer.MIN_VALUE || value > Integer.MAX_VALUE ? null : (int) value;
    }

    /** The caller owns the transaction so a failed replacement preserves the previous snapshot. */
    static int storeSnapshot(Connection db, UUID vendorId, LocalDate fetchDate, OffersData data)
            throws SQLException {
        return storeSnapshot(db, vendorId, fetchDate, data, null);
    }

    /** A nonnull fetchedAt is reserved for complete live fetches that requested both visits fields. */
    static int storeSnapshot(Connection db, UUID vendorId, LocalDate fetchDate, OffersData data, Instant fetchedAt)
            throws SQLException {
        Objects.requireNonNull(db, "db");
        Objects.requireNonNull(vendorId, "vendorId");
        Objects.requireNonNull(fetchDate, "fetchDate");
        var offers = validateSnapshot(data);
        if (db.getAutoCommit()) {
            throw new SQLException("Storing an offers snapshot requires an active transaction");
        }

        // Upserting the parent locks this vendor/date until commit, serializing concurrent replacements.
        try (var statement = db.prepareStatement("""
                INSERT INTO offers_snapshot (vendor_id, fetch_date, total_number_of_items, visits_fetched_at)
                VALUES (?, ?, ?, ?)
                ON CONFLICT (vendor_id, fetch_date) DO UPDATE
                    SET total_number_of_items = EXCLUDED.total_number_of_items,
                        visits_fetched_at = EXCLUDED.visits_fetched_at
                """)) {
            statement.setObject(1, vendorId);
            statement.setObject(2, fetchDate);
            statement.setInt(3, offers.size());
            statement.setObject(4, fetchedAt == null ? null : fetchedAt.atOffset(ZoneOffset.UTC));
            statement.executeUpdate();
        }
        try (var statement = db.prepareStatement("""
                DELETE FROM offers_offer WHERE vendor_id = ? AND fetch_date = ?
                """)) {
            statement.setObject(1, vendorId);
            statement.setObject(2, fetchDate);
            statement.executeUpdate();
        }

        insertOffers(db, vendorId, fetchDate, offers);
        insertStocks(db, vendorId, fetchDate, offers);
        insertPrices(db, vendorId, fetchDate, offers);
        insertLinks(db, vendorId, fetchDate, offers);
        insertSupplyRecommendations(db, vendorId, fetchDate, offers);
        insertMeasurements(db, vendorId, fetchDate, offers);
        return offers.size();
    }

    private static List<Offer> validateSnapshot(OffersData data) {
        Objects.requireNonNull(data, "data");
        var envelope = Objects.requireNonNull(data.offers(), "data.offers");
        var items = Objects.requireNonNull(envelope.items(), "data.offers.items");
        if (envelope.totalNumberOfItems() == null || envelope.totalNumberOfItems() != items.size()) {
            throw new IllegalArgumentException("The offers snapshot must contain all reported items");
        }
        var ids = new HashSet<String>();
        for (var offer : items) {
            if (offer == null || offer.id() == null || offer.id().isBlank()) {
                throw new IllegalArgumentException("Every offer must have a nonblank ID");
            }
            if (!ids.add(offer.id())) {
                throw new IllegalArgumentException("Duplicate offer ID in snapshot: " + offer.id());
            }
            if (offer.measurements() != null && offer.measurements().stream().anyMatch(Objects::isNull)) {
                throw new IllegalArgumentException("Offer measurements must not contain null entries: " + offer.id());
            }
        }
        return List.copyOf(items);
    }

    private static void insertOffers(Connection db, UUID vendorId, LocalDate fetchDate,
                                      List<Offer> offers) throws SQLException {
        try (var statement = prepareInsert(db, "offers_offer", """
                vendor_id, fetch_date, offer_id, is_unsafe_for_site, seller_id, seller_name, eans, category_doc_id,
                category_id, ext_id, valid, inactivation_criticalities, ext_stock, stock2p, stock3p, ext_sale_price,
                ext_original_sale_price, invalidation_reason, ext_status, ext_handling_time, fullfilled_by_emag,
                ext_url, ext_part_number, brand_name, mkt_id, type, offer_properties, min_price, max_price,
                ext_warranty, offer_details_unfair_price, offer_details_locker_eligibility,
                offer_details_supply_lead_time, offer_details_emag_club, offer_details_emag_club_type,
                offer_details_emag_club_merged, green_tax, product_performance_suggested_price,
                product_performance_buy_button_rank, product_performance_visits, product_performance_visits_last14,
                product_performance_needed_stock_next7,
                product_performance_needed_stock_next30, product_performance_depletion_days,
                product_performance_multioffer_offers_count, product_performance_order_value2, rrp, rrp_emag,
                rrp_emag_type, rrp_seller, rrp_type, rrp_badge, is_stock_supply_needed, platform_id, currency,
                doc_product_part_number_key, doc_product_part_number, doc_product_name, doc_product_id,
                doc_product_brand_name, doc_product_brand_mkt_id, product_performance_multioffer_best_price,
                product_performance_multioffer_no_of_reviews, product_performance_multioffer_review_score,
                recycle_warranties_quantity, product_performance_lost_order_value,
                product_performance_days_without_stock, offers_out_of_stock_day, product_performance_order_value1,
                invalidation_reason_date, invalidation_reason_name, invalidation_sub_reason,
                invalidation_sub_reason_name, has_supply_recommendation, measurements_present
                """)) {
            for (var offer : offers) {
                int index = bindOfferKey(statement, vendorId, fetchDate, offer.id());
                statement.setObject(index++, offer.isUnsafeForSite());
                statement.setObject(index++, offer.sellerId());
                statement.setString(index++, offer.sellerName());
                setStrings(statement, index++, offer.eans());
                statement.setObject(index++, offer.categoryDocId());
                statement.setObject(index++, offer.categoryId());
                statement.setString(index++, offer.extId());
                statement.setObject(index++, offer.valid());
                setStrings(statement, index++, offer.inactivationCriticalities());
                statement.setObject(index++, offer.extStock());
                statement.setObject(index++, offer.stock2p());
                statement.setObject(index++, offer.stock3p());
                statement.setBigDecimal(index++, offer.extSalePrice());
                statement.setBigDecimal(index++, offer.extOriginalSalePrice());
                statement.setString(index++, offer.invalidationReason());
                statement.setObject(index++, offer.extStatus());
                statement.setObject(index++, offer.extHandlingTime());
                statement.setObject(index++, offer.fullfilledByEmag());
                statement.setString(index++, offer.extUrl());
                statement.setString(index++, offer.extPartNumber());
                statement.setString(index++, offer.brandName());
                statement.setString(index++, offer.mktId());
                statement.setObject(index++, offer.type());
                setStrings(statement, index++, offer.offerProperties());
                statement.setBigDecimal(index++, offer.minPrice());
                statement.setBigDecimal(index++, offer.maxPrice());
                statement.setObject(index++, offer.extWarranty());
                statement.setBigDecimal(index++, offer.offerDetailsUnfairPrice());
                statement.setObject(index++, offer.offerDetailsLockerEligibility());
                statement.setObject(index++, offer.offerDetailsSupplyLeadTime());
                statement.setObject(index++, offer.offerDetailsEmagClub());
                statement.setObject(index++, offer.offerDetailsEmagClubType());
                statement.setObject(index++, offer.offerDetailsEmagClubMerged());
                statement.setBigDecimal(index++, offer.greenTax());
                statement.setBigDecimal(index++, offer.productPerformanceSuggestedPrice());
                statement.setObject(index++, offer.productPerformanceBuyButtonRank());
                statement.setObject(index++, offer.productPerformanceVisits());
                statement.setObject(index++, offer.productPerformanceVisitsLast14());
                statement.setObject(index++, offer.productPerformanceNeededStockNext7());
                statement.setObject(index++, offer.productPerformanceNeededStockNext30());
                statement.setObject(index++, offer.productPerformanceDepletionDays());
                statement.setObject(index++, offer.productPerformanceMultiofferOffersCount());
                statement.setBigDecimal(index++, offer.productPerformanceOrderValue2());
                statement.setBigDecimal(index++, offer.rrp());
                statement.setBigDecimal(index++, offer.rrpEmag());
                statement.setObject(index++, offer.rrpEmagType());
                statement.setBigDecimal(index++, offer.rrpSeller());
                statement.setObject(index++, offer.rrpType());
                statement.setObject(index++, offer.rrpBadge());
                statement.setObject(index++, offer.isStockSupplyNeeded());
                statement.setObject(index++, offer.platformId());
                statement.setString(index++, offer.currency());
                statement.setString(index++, offer.docProductPartNumberKey());
                statement.setString(index++, offer.docProductPartNumber());
                statement.setString(index++, offer.docProductName());
                statement.setObject(index++, offer.docProductId());
                statement.setString(index++, offer.docProductBrandName());
                statement.setObject(index++, offer.docProductBrandMktId());
                statement.setBigDecimal(index++, offer.productPerformanceMultiofferBestPrice());
                statement.setObject(index++, offer.productPerformanceMultiofferNoOfReviews());
                statement.setBigDecimal(index++, offer.productPerformanceMultiofferReviewScore());
                statement.setObject(index++, offer.recycleWarrantiesQuantity());
                statement.setBigDecimal(index++, offer.productPerformanceLostOrderValue());
                statement.setObject(index++, offer.productPerformanceDaysWithoutStock());
                statement.setObject(index++, offer.offersOutOfStockDay());
                statement.setBigDecimal(index++, offer.productPerformanceOrderValue1());
                statement.setObject(index++, offer.invalidationReasonDate());
                statement.setString(index++, offer.invalidationReasonName());
                statement.setString(index++, offer.invalidationSubReason());
                statement.setString(index++, offer.invalidationSubReasonName());
                statement.setObject(index++, offer.hasSupplyRecommendation());
                statement.setBoolean(index, offer.measurements() != null);
                statement.addBatch();
            }
            statement.executeBatch();
        }
    }

    private static void insertStocks(Connection db, UUID vendorId, LocalDate fetchDate,
                                      List<Offer> offers) throws SQLException {
        try (var statement = prepareInsert(db, "offers_stock", """
                vendor_id, fetch_date, offer_id, category, status_type, status_name, inactivation_reason, hotness_type,
                hotness_name, rrp_badge_color, rrp_guideline, rrp_value, vat_id, start_date, property_types,
                place_order_to_supplier_until, invalidation_reason_label
                """)) {
            for (var offer : offers) {
                var details = offer.offerStock();
                if (details == null) continue;
                int index = bindOfferKey(statement, vendorId, fetchDate, offer.id());
                statement.setString(index++, details.category());
                statement.setString(index++, details.statusType());
                statement.setString(index++, details.statusName());
                statement.setString(index++, details.inactivationReason());
                statement.setString(index++, details.hotnessType());
                statement.setString(index++, details.hotnessName());
                statement.setString(index++, details.rrpBadgeColor());
                statement.setString(index++, details.rrpGuideline());
                statement.setBigDecimal(index++, details.rrpValue());
                statement.setObject(index++, details.vatId());
                statement.setObject(index++, details.startDate());
                setStrings(statement, index++, details.propertyTypes());
                statement.setObject(index++, details.placeOrderToSupplierUntil());
                statement.setString(index++, details.invalidationReasonLabel());
                statement.addBatch();
            }
            statement.executeBatch();
        }
    }

    private static void insertPrices(Connection db, UUID vendorId, LocalDate fetchDate,
                                      List<Offer> offers) throws SQLException {
        try (var statement = prepareInsert(db, "offers_price", """
                vendor_id, fetch_date, offer_id, is_ean_mandatory, is_emag_club_eligible, status_details
                """)) {
            for (var offer : offers) {
                var details = offer.offerPrice();
                if (details == null) continue;
                int index = bindOfferKey(statement, vendorId, fetchDate, offer.id());
                statement.setObject(index++, details.isEanMandatory());
                statement.setObject(index++, details.isEmagClubEligible());
                statement.setString(index++, details.statusDetails());
                statement.addBatch();
            }
            statement.executeBatch();
        }
    }

    private static void insertLinks(Connection db, UUID vendorId, LocalDate fetchDate,
                                      List<Offer> offers) throws SQLException {
        try (var statement = prepareInsert(db, "offers_links", """
                vendor_id, fetch_date, offer_id, edit, seller, details
                """)) {
            for (var offer : offers) {
                var details = offer.links();
                if (details == null) continue;
                int index = bindOfferKey(statement, vendorId, fetchDate, offer.id());
                statement.setString(index++, details.edit());
                statement.setString(index++, details.seller());
                statement.setString(index++, details.details());
                statement.addBatch();
            }
            statement.executeBatch();
        }
    }

    private static void insertSupplyRecommendations(Connection db, UUID vendorId, LocalDate fetchDate,
                                      List<Offer> offers) throws SQLException {
        try (var statement = prepareInsert(db, "offers_supply_recommendation", """
                vendor_id, fetch_date, offer_id, recommended_qty_replenish, replenishment_period, days_until_oos,
                estimated_days_until_oos, days_in_stock_l35, units_sold_l35, units_forecast_n35, units_in_transit,
                stock_in_current_day
                """)) {
            for (var offer : offers) {
                var details = offer.supplyRecommendationData();
                if (details == null) continue;
                int index = bindOfferKey(statement, vendorId, fetchDate, offer.id());
                statement.setObject(index++, details.recommendedQtyReplenish());
                statement.setObject(index++, details.replenishmentPeriod());
                statement.setObject(index++, details.daysUntilOos());
                statement.setObject(index++, details.estimatedDaysUntilOos());
                statement.setObject(index++, details.daysInStockL35());
                statement.setObject(index++, details.unitsSoldL35());
                statement.setObject(index++, details.unitsForecastN35());
                statement.setObject(index++, details.unitsInTransit());
                statement.setObject(index++, details.stockInCurrentDay());
                statement.addBatch();
            }
            statement.executeBatch();
        }
    }

    private static void insertMeasurements(Connection db, UUID vendorId, LocalDate fetchDate,
                                      List<Offer> offers) throws SQLException {
        try (var statement = prepareInsert(db, "offers_measurement", """
                vendor_id, fetch_date, offer_id, position, weight, height, length, width
                """)) {
            for (var offer : offers) {
                if (offer.measurements() == null) continue;
                for (int position = 0; position < offer.measurements().size(); position++) {
                    var measurement = offer.measurements().get(position);
                    int index = bindOfferKey(statement, vendorId, fetchDate, offer.id());
                    statement.setInt(index++, position);
                    statement.setBigDecimal(index++, measurement.weight());
                    statement.setBigDecimal(index++, measurement.height());
                    statement.setBigDecimal(index++, measurement.length());
                    statement.setBigDecimal(index++, measurement.width());
                    statement.addBatch();
                }
            }
            statement.executeBatch();
        }
    }

    private static PreparedStatement prepareInsert(Connection db, String table, String columns) throws SQLException {
        var placeholders = String.join(", ", Collections.nCopies(columns.split(",").length, "?"));
        return db.prepareStatement("INSERT INTO " + table + " (" + columns + ") VALUES (" + placeholders + ")");
    }

    private static int bindOfferKey(PreparedStatement statement, UUID vendorId, LocalDate fetchDate, String offerId)
            throws SQLException {
        statement.setObject(1, vendorId);
        statement.setObject(2, fetchDate);
        statement.setString(3, offerId);
        return 4;
    }

    private static void setStrings(PreparedStatement statement, int index, List<String> values) throws SQLException {
        if (values == null) {
            statement.setNull(index, Types.ARRAY);
        } else {
            statement.setArray(index, statement.getConnection().createArrayOf("text", values.toArray(String[]::new)));
        }
    }
}
