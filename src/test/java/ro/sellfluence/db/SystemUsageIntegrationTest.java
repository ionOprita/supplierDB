package ro.sellfluence.db;

import ch.claudio.db.DB;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import ro.sellfluence.db.versions.SetupDB;

import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class SystemUsageIntegrationTest {
    private static final Instant FIRST = Instant.parse("2026-10-25T00:35:00Z");
    private static final Instant NEXT = Instant.parse("2026-10-25T01:05:00Z");
    private static final Instant END = Instant.parse("2026-10-25T02:00:00Z");
    private final Properties properties = new Properties();
    private String url;
    private String schema;
    private HikariDataSource pool;
    private EmagMirrorDB mirror;

    @BeforeEach
    void migrateFromVersion69() throws SQLException {
        url = System.getenv("ADS_TEST_DB_URL");
        assumeTrue(url != null && !url.isBlank(), "ADS_TEST_DB_URL is required for PostgreSQL integration tests");
        var user = System.getenv("ADS_TEST_DB_USER");
        var password = System.getenv("ADS_TEST_DB_PASSWORD");
        if (user != null) properties.setProperty("user", user);
        if (password != null) properties.setProperty("password", password);
        schema = "system_usage_test_" + UUID.randomUUID().toString().replace("-", "");
        try (var db = DriverManager.getConnection(url, properties); var statement = db.createStatement()) {
            statement.execute("CREATE SCHEMA " + schema);
            db.setSchema(schema);
            statement.execute("""
                    CREATE TABLE version_info (version INTEGER PRIMARY KEY, date TIMESTAMPTZ);
                    INSERT INTO version_info VALUES (69, current_timestamp);
                    CREATE TABLE vendor (id UUID PRIMARY KEY);
                    CREATE TABLE product_performance_sale_event (id BIGINT);
                    """);
        }
        var config = new HikariConfig();
        config.setJdbcUrl(url);
        config.setDataSourceProperties(properties);
        config.addDataSourceProperty("options", "-c search_path=" + schema + " -c TimeZone=Europe/Bucharest");
        config.setAutoCommit(false);
        config.setMinimumIdle(0);
        config.setMaximumPoolSize(2);
        pool = new HikariDataSource(config);
        var database = new DB(pool);
        SetupDB.setupAndUpdateDB(database);
        mirror = new EmagMirrorDB(database);
    }

    @AfterEach
    void dropFixture() throws SQLException {
        if (pool != null) pool.close();
        if (schema != null) {
            try (var db = DriverManager.getConnection(url, properties); var statement = db.createStatement()) {
                statement.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
            }
        }
    }

    @Test
    void keepsFirstSnapshotAndReportsLatestPerMetricAcrossRanges() throws SQLException {
        var empty = mirror.getSystemUsage(FIRST, END);
        assertTrue(empty.samples().isEmpty());
        assertTrue(empty.latest().isEmpty());
        assertFalse(mirror.hasSystemUsageSample(FIRST));

        var earlier = new SystemUsage.Sample(FIRST, 1.25, 0.4988, 0.8418, 120L, 256L, 1024L, 2048L,
                4096L, 8192L, 12_000_000_000L);
        var newer = loadSample(NEXT, 0.0);
        assertTrue(mirror.saveSystemUsage(earlier));
        assertTrue(mirror.hasSystemUsageSample(FIRST.plusSeconds(60)));
        assertFalse(mirror.saveSystemUsage(loadSample(FIRST.plusSeconds(60), 99.0)));
        assertTrue(mirror.saveSystemUsage(newer));

        var report = mirror.getSystemUsage(FIRST, END);
        assertEquals(List.of(earlier, newer), report.samples());
        assertEquals(10, report.latest().size());
        assertEquals(new SystemUsage.Reading(NEXT, 0.0), report.latest().get("load1"));
        assertEquals(new SystemUsage.Reading(FIRST, 0.4988), report.latest().get("ramUsedRatio"));
        assertEquals(new SystemUsage.Reading(FIRST, 12_000_000_000L), report.latest().get("postgresDirectoryBytes"));

        var oldRange = mirror.getSystemUsage(FIRST, NEXT);
        assertEquals(List.of(earlier), oldRange.samples());
        assertEquals(report.latest(), oldRange.latest());
        var newestRange = mirror.getSystemUsage(NEXT, END);
        assertEquals(List.of(newer), newestRange.samples());
        assertEquals(report.latest(), newestRange.latest());
    }

    @Test
    void rejectsEmptySamplesAndDeduplicatesConcurrentWriters() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> mirror.saveSystemUsage(loadSample(FIRST, null)));
        var first = loadSample(FIRST, 1.0);
        var competing = loadSample(FIRST.plusSeconds(60), 2.0);
        var start = new CyclicBarrier(2);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var firstResult = executor.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return mirror.saveSystemUsage(first);
            });
            var competingResult = executor.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return mirror.saveSystemUsage(competing);
            });
            boolean firstSaved = firstResult.get(5, TimeUnit.SECONDS);
            assertEquals(!firstSaved, competingResult.get(5, TimeUnit.SECONDS));
            assertEquals(List.of(firstSaved ? first : competing), mirror.getSystemUsage(FIRST, END).samples());
        }
    }

    private static SystemUsage.Sample loadSample(Instant at, Double load) {
        return new SystemUsage.Sample(at, load, null, null, null, null, null, null, null, null, null);
    }
}
