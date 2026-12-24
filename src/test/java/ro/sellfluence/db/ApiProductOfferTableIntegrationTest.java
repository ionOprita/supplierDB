package ro.sellfluence.db;

import ch.claudio.db.DB;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import ro.sellfluence.db.versions.SetupDB;
import ro.sellfluence.emagapi.CampaignRating;
import ro.sellfluence.emagapi.FetchProductOffers;
import ro.sellfluence.emagapi.ProductOfferPage;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.Objects;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Runs the migration and the real mirror transaction in a disposable, isolated schema. */
class ApiProductOfferTableIntegrationTest {
    private static final Instant FETCHED = Instant.parse("2026-10-14T19:15:00Z");
    private static final LocalDate DAY = LocalDate.of(2026, 10, 14);
    private static final String EMPTY = """
            {"isError":false,"messages":[],"results":[]}
            """;
    private final UUID first = UUID.randomUUID();
    private final UUID second = UUID.randomUUID();
    private final String schema = "api_offer_test_" + UUID.randomUUID().toString().replace("-", "");
    private Connection db;
    private HikariDataSource pool;
    private EmagMirrorDB mirror;

    @BeforeEach
    void migrateFromVersion71() throws SQLException {
        var url = System.getenv("ADS_TEST_DB_URL");
        assumeTrue(url != null && !url.isBlank(), "ADS_TEST_DB_URL is required for PostgreSQL integration tests");
        var properties = new Properties();
        if (System.getenv("ADS_TEST_DB_USER") != null) properties.setProperty("user", System.getenv("ADS_TEST_DB_USER"));
        if (System.getenv("ADS_TEST_DB_PASSWORD") != null) properties.setProperty("password", System.getenv("ADS_TEST_DB_PASSWORD"));
        db = DriverManager.getConnection(url, properties);
        try (var statement = db.createStatement()) {
            statement.execute("CREATE SCHEMA " + schema);
            db.setSchema(schema);
            statement.execute("""
                    CREATE TABLE version_info (version INTEGER PRIMARY KEY, date TIMESTAMPTZ);
                    INSERT INTO version_info VALUES (71, current_timestamp);
                    CREATE TABLE vendor (id UUID PRIMARY KEY, account TEXT);
                    CREATE TABLE product_performance_sale_event (id BIGINT);
                    CREATE TABLE offers_snapshot (vendor_id UUID, fetch_date DATE);
                    INSERT INTO offers_snapshot VALUES ('%s', '%s');
                    """.formatted(first, DAY));
        }
        try (var statement = db.prepareStatement("INSERT INTO vendor VALUES (?, ?), (?, ?)")) {
            statement.setObject(1, first);
            statement.setString(2, System.getProperty("productOffers.liveAccount", "first"));
            statement.setObject(3, second);
            statement.setString(4, "other-test-account");
            statement.executeUpdate();
        }
        var config = new HikariConfig();
        config.setJdbcUrl(url);
        config.setDataSourceProperties(properties);
        config.addDataSourceProperty("options", "-c search_path=" + schema);
        config.setMaximumPoolSize(2);
        config.setAutoCommit(false);
        pool = new HikariDataSource(config);
        var database = new DB(pool);
        SetupDB.setupAndUpdateDB(database);
        mirror = new EmagMirrorDB(database);
    }

    @AfterEach
    void dropSchema() throws SQLException {
        if (pool != null) pool.close();
        if (db != null) {
            try (var connection = db; var statement = connection.createStatement()) {
                statement.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
            }
        }
    }

    @Test
    void storesTypedFieldsAndAllOriginalPages() throws Exception {
        String body;
        try (var input = getClass().getResourceAsStream("/ro/sellfluence/emagapi/productOffer.json")) {
            body = new String(Objects.requireNonNull(input).readAllBytes(), StandardCharsets.UTF_8);
        }
        var pages = List.of(ProductOfferPage.parse(1, body), ProductOfferPage.parse(2, """
                {"isError":false,"results":[
                    {"id":1,"barcode":["00002","00001"],"sale_price":0.12345678901234567890,
                     "images":[{"url":"B"},{"url":"A"}],"stock":[{"value":2},{"value":3}]},
                    {"id":2,"name":"changed shape","sale_price":{"unexpected":123},"stock":false}
                ],"unknown":{"exact":0.0010}}
                """), ProductOfferPage.parse(3, EMPTY));
        assertEquals(3, mirror.storeApiProductOfferSnapshot(first, DAY, FETCHED, pages, () -> {}));
        try (var statement = db.createStatement();
             var rows = statement.executeQuery("SELECT page_number, body::text FROM api_product_offer_page ORDER BY page_number")) {
            for (var page : pages) {
                assertTrue(rows.next());
                assertEquals(page.pageNumber(), rows.getInt(1));
                assertEquals(page.body(), rows.getString(2));
            }
            assertFalse(rows.next());
        }
        assertEquals(1, count("""
                SELECT count(*) FROM api_product_offer_snapshot
                WHERE page_count = 3 AND offer_count = 3 AND fetched_at = '2026-10-14 19:15:00+00'
                """));
        assertEquals(1, count("""
                SELECT count(*) FROM api_product_offer
                WHERE id = 4294967295 AND offer_details_id = 4294967294 AND part_number_key = 'ES0NKBBBM'
                    AND campaign_id = 4294967295 AND campaign_object_id = 243409 AND family_id = 7001
                    AND currency = 'RON' AND currency_type = 'EUR' AND recycle_warranties = 0
                    AND supply_lead_time = 14 AND offer_details_supply_lead_time = 7
                    AND content_details_source_language = 'ro_RO' AND manufacturer IS FALSE
                    AND sale_price = 51.6477 AND best_offer_recommended_price = 74
                    AND ean[1] = '0001234567890' AND start_date[2] = DATE '2026-11-01'
                """));
        assertEquals(1, count("""
                SELECT count(*) FROM api_product_offer WHERE page_number = 2 AND position = 0 AND id = 1
                    AND sale_price = 0.12345678901234567890 AND barcode = ARRAY['00002','00001']
                """));
        assertEquals(1, count("SELECT count(*) FROM api_product_offer WHERE id = 2 AND sale_price IS NULL AND name = 'changed shape'"));
        assertEquals(1, count("SELECT count(*) FROM api_product_offer_image WHERE page_number = 2 AND position = 1 AND url = 'A'"));
        assertEquals(1, count("SELECT count(*) FROM api_product_offer_characteristic WHERE id = 22 AND tag = 'color' AND value = 'Gold'"));
        assertEquals(1, count("SELECT count(*) FROM api_product_offer_attachment WHERE id = 4294967295"));
        assertEquals(5, count("SELECT count(*) FROM api_product_offer_warehouse_value"));
        assertEquals(1, count("""
                SELECT count(*) FROM api_product_offer_warehouse_value
                WHERE kind = 'stock' AND position = 1 AND warehouse_id IS NULL AND value = 3
                """));
        assertEquals(1, count("SELECT count(*) FROM api_product_offer_stock_aging_band WHERE band = '365+' AND value = 2"));
        assertEquals(5, count("SELECT count(*) FROM api_product_offer_validation_status"));
        assertEquals(2, count("SELECT count(*) FROM api_product_offer_validation_issue"));
        assertEquals(1, count("""
                SELECT count(*) FROM api_product_offer_validation_message
                WHERE status_kind = 'validation_status' AND issue_kind = 'warnings'
                  AND language = 'ro_RO' AND message = 'Revizuire în curs.'
                """));
    }

    @Test
    void replacesOnlyTheRequestedVendorAndDayAndAcceptsAnEmptyCollection() throws SQLException {
        var pages = sample("original");
        store(first, DAY, pages);
        store(second, DAY, pages);
        store(first, DAY.plusDays(1), pages);
        store(first, DAY, sample("replacement"));
        assertEquals(1, count("SELECT count(*) FROM api_product_offer WHERE name = 'replacement'"));
        assertEquals(2, count("SELECT count(*) FROM api_product_offer WHERE name = 'original'"));
        store(first, DAY, List.of(ProductOfferPage.parse(1, EMPTY)));
        assertEquals(2, count("SELECT count(*) FROM api_product_offer"));
        assertEquals(2, count("SELECT count(*) FROM api_product_offer_image"));
        assertEquals(5, count("SELECT count(*) FROM api_product_offer_page"));
        assertEquals(1, count("""
                SELECT count(*) FROM api_product_offer_snapshot WHERE vendor_id = '%s'
                    AND fetch_date = '%s' AND offer_count = 0 AND page_count = 1
                """.formatted(first, DAY)));
        assertEquals(1, count("SELECT count(*) FROM offers_snapshot"));
    }

    @Test
    void failedRatingReadRetainsOnlySameDayRatingsForUnchangedActiveListings() throws SQLException {
        var pages = List.of(ProductOfferPage.parse(1, """
                {"isError":false,"results":[{"id":1,"part_number_key":"ONE","status":1},
                    {"id":2,"part_number_key":"TWO","status":1}]}
                """), ProductOfferPage.parse(2, EMPTY));
        var ratings = List.of(new CampaignRating(1, "ONE", 55, 1), new CampaignRating(2, "TWO", 55, 3));
        mirror.storeApiProductOfferSnapshot(first, DAY, FETCHED, pages, Optional.of(ratings), () -> {});
        assertEquals(2, count("SELECT count(*) FROM api_product_offer_rating WHERE campaign_id = 55"));
        assertEquals(1, count("SELECT count(*) FROM api_product_offer_snapshot WHERE campaign_ratings_enabled"));
        store(first, DAY.plusDays(1), pages);
        store(second, DAY, pages);
        store(first, DAY, List.of(ProductOfferPage.parse(1, """
                {"isError":false,"results":[{"id":1,"part_number_key":"ONE","status":1},
                    {"id":2,"part_number_key":"CHANGED","status":1}]}
                """), ProductOfferPage.parse(2, EMPTY)));
        assertEquals(1, count("SELECT count(*) FROM api_product_offer_rating"));
        assertEquals(1, count("SELECT performance FROM api_product_offer_rating WHERE pnk = 'ONE'"));
        mirror.storeApiProductOfferSnapshot(first, DAY, FETCHED, pages, Optional.of(List.of()), () -> {});
        assertEquals(0, count("SELECT count(*) FROM api_product_offer_rating"));
    }

    @Test
    void incompleteAndCancelledReplacementsLeavePreviousSnapshotIntact() throws SQLException {
        store(first, DAY, sample("original"));
        var pages = sample("new");
        assertThrows(IllegalArgumentException.class, () -> store(first, DAY, List.of(pages.getFirst())));
        assertThrows(IllegalArgumentException.class, () -> store(first, DAY, List.of(pages.getLast())));
        var checks = new AtomicInteger();
        assertThrows(CancellationException.class, () ->
                mirror.storeApiProductOfferSnapshot(first, DAY, FETCHED.plusSeconds(60), pages, () -> {
                    if (checks.incrementAndGet() == 2) throw new CancellationException();
                }));
        assertEquals(1, count("SELECT count(*) FROM api_product_offer_snapshot WHERE fetched_at = '2026-10-14 19:15:00+00'"));
        assertEquals(1, count("SELECT count(*) FROM api_product_offer_image WHERE url = 'original'"));
    }

    @Test
    void failedChildInsertRollsBackTheWholeReplacement() throws SQLException {
        store(first, DAY, sample("original"));
        try (var statement = db.createStatement()) {
            statement.execute("ALTER TABLE api_product_offer_image ADD CHECK (url <> 'reject')");
        }
        assertThrows(SQLException.class, () -> store(first, DAY, sample("reject")));
        assertEquals(1, count("SELECT count(*) FROM api_product_offer WHERE name = 'original'"));
        assertEquals(1, count("SELECT count(*) FROM api_product_offer_page WHERE body->'results'->0->>'name' = 'original'"));
        assertEquals(1, count("SELECT count(*) FROM api_product_offer_image WHERE url = 'original'"));
    }

    @Test
    @EnabledIfSystemProperty(named = "productOffers.liveAccount", matches = ".+")
    void reconcilesLiveCollectionWithArchivedPages() throws Exception {
        var account = System.getProperty("productOffers.liveAccount");
        int stored = FetchProductOffers.fetchProductOffers(account, mirror, Clock.systemUTC(), () -> {});
        int pages = count("SELECT count(*) FROM api_product_offer_page");
        assertTrue(pages >= 1);
        assertEquals(stored, count("SELECT offer_count FROM api_product_offer_snapshot"));
        assertEquals(stored, count("SELECT count(*) FROM api_product_offer"));
        assertEquals(stored, count("SELECT sum(json_array_length(body->'results')) FROM api_product_offer_page"));
        assertEquals(0, count("SELECT json_array_length(body->'results') FROM api_product_offer_page ORDER BY page_number DESC LIMIT 1"));
        assertEquals(0, count("""
                SELECT count(*) FROM api_product_offer o JOIN api_product_offer_page p USING (vendor_id, fetch_date, page_number)
                WHERE o.id::text IS DISTINCT FROM (p.body->'results'->o.position->>'id')
                   OR o.part_number_key IS DISTINCT FROM (p.body->'results'->o.position->>'part_number_key')
                """));
        int characteristics = count("SELECT count(*) FROM api_product_offer_characteristic");
        assertEquals(characteristics, count("""
                SELECT coalesce(sum(json_array_length(offer->'characteristics')), 0)
                FROM api_product_offer_page, json_array_elements(body->'results') AS offer
                WHERE json_typeof(offer->'characteristics') = 'array'
                """));
        int active = count("SELECT count(*) FROM api_product_offer WHERE status = 1");
        int ratings = count("SELECT count(*) FROM api_product_offer_rating");
        assertEquals(ratings, count("""
                SELECT count(*) FROM api_product_offer_rating r JOIN api_product_offer o USING (vendor_id, fetch_date)
                WHERE o.id = r.offer_id AND btrim(o.part_number_key) = r.pnk AND o.status = 1
                """));
        System.out.printf("Verified %d API offers, %d response pages and %d characteristics. Ratings for %d of %d active offers.%n",
                stored, pages, characteristics, ratings, active);
    }

    private static List<ProductOfferPage> sample(String name) {
        return List.of(ProductOfferPage.parse(1, """
                {"isError":false,"results":[{"id":1,"name":"%s","images":[{"url":"%s"}]}]}
                """.formatted(name, name)), ProductOfferPage.parse(2, EMPTY));
    }

    private void store(UUID vendorId, LocalDate day, List<ProductOfferPage> pages) throws SQLException {
        mirror.storeApiProductOfferSnapshot(vendorId, day, FETCHED, pages, () -> {});
    }

    private int count(String sql) throws SQLException {
        try (var statement = db.createStatement(); var rows = statement.executeQuery(sql)) {
            assertTrue(rows.next());
            return rows.getInt(1);
        }
    }
}
