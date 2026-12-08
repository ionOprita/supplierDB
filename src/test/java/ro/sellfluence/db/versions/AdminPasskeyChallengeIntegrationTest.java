package ro.sellfluence.db.versions;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import ro.sellfluence.db.PassKey;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class AdminPasskeyChallengeIntegrationTest {
    private static final String RP_ID = "supplier.test";
    private static final String ORIGIN = "https://" + RP_ID;
    private static final String REQUEST_JSON = "{\"challenge\": \"one\"}";
    private static final String SERVER_STOP = "server-stop";
    private static final String STOP_ALL_TASKS = "stop-all-tasks";
    private final String schema = "passkey_test_" + UUID.randomUUID().toString().replace("-", "");
    private final Properties credentials = new Properties();
    private String url;
    private Connection db;

    @BeforeEach
    void createSchema() throws SQLException {
        url = System.getenv("ADS_TEST_DB_URL");
        assumeTrue(url != null && !url.isBlank(), "Requires a disposable PostgreSQL database");
        var user = System.getenv("ADS_TEST_DB_USER");
        var password = System.getenv("ADS_TEST_DB_PASSWORD");
        if (user != null) credentials.setProperty("user", user);
        if (password != null) credentials.setProperty("password", password);
        db = DriverManager.getConnection(url, credentials);
        try (var statement = db.createStatement()) {
            statement.execute("CREATE SCHEMA " + schema);
        }
        db.setSchema(schema);
        EmagMirrorDBVersion30.version30(db);
    }

    @AfterEach
    void dropSchema() throws SQLException {
        if (db != null) {
            try (var connection = db; var statement = connection.createStatement()) {
                statement.execute("DROP SCHEMA " + schema + " CASCADE");
            }
        }
    }

    @Test
    void scopesAdminChallengesByPurposeOwnerAndExpiryAndExcludesThemFromOrdinaryAuthentication() throws SQLException {
        var owner = PassKey.insertUser(db, "owner").orElseThrow();
        var otherUser = PassKey.insertUser(db, "other").orElseThrow();
        var expires = Instant.now().plusSeconds(300);
        var ordinary = PassKey.insertAssertionRequest(db, owner, RP_ID, ORIGIN, REQUEST_JSON, expires);
        var stopAll = PassKey.insertAdminAssertionRequest(db, owner, RP_ID, ORIGIN, REQUEST_JSON, expires, STOP_ALL_TASKS);
        var serverStop = PassKey.insertAdminAssertionRequest(db, owner, RP_ID, ORIGIN, REQUEST_JSON, expires, SERVER_STOP);
        var expired = PassKey.insertAdminAssertionRequest(db, owner, RP_ID, ORIGIN, REQUEST_JSON,
                Instant.now().minusSeconds(60), STOP_ALL_TASKS);

        assertEquals(REQUEST_JSON, PassKey.findOptionsJson(db, ordinary, "authentication").orElseThrow());
        assertTrue(PassKey.findOptionsJson(db, stopAll, "authentication").isEmpty());
        assertTrue(PassKey.findOptionsJson(db, serverStop, "authentication").isEmpty());
        assertEquals(0, PassKey.markUsed(db, stopAll));

        assertTrue(PassKey.findAdminAssertionRequest(db, ordinary, owner, STOP_ALL_TASKS).isEmpty());
        assertTrue(PassKey.findAdminAssertionRequest(db, stopAll, owner, SERVER_STOP).isEmpty());
        assertTrue(PassKey.findAdminAssertionRequest(db, stopAll, otherUser, STOP_ALL_TASKS).isEmpty());
        assertTrue(PassKey.findAdminAssertionRequest(db, expired, owner, STOP_ALL_TASKS).isEmpty());
        assertFalse(PassKey.consumeAdminAssertionRequest(db, ordinary, owner, STOP_ALL_TASKS));
        assertFalse(PassKey.consumeAdminAssertionRequest(db, serverStop, owner, STOP_ALL_TASKS));
        assertFalse(PassKey.consumeAdminAssertionRequest(db, stopAll, otherUser, STOP_ALL_TASKS));
        assertFalse(PassKey.consumeAdminAssertionRequest(db, expired, owner, STOP_ALL_TASKS));

        assertEquals(REQUEST_JSON, PassKey.findAdminAssertionRequest(db, stopAll, owner, STOP_ALL_TASKS).orElseThrow());
        assertTrue(PassKey.consumeAdminAssertionRequest(db, stopAll, owner, STOP_ALL_TASKS));
        assertTrue(PassKey.findAdminAssertionRequest(db, stopAll, owner, STOP_ALL_TASKS).isEmpty());
        assertFalse(PassKey.consumeAdminAssertionRequest(db, stopAll, owner, STOP_ALL_TASKS));
        assertTrue(PassKey.consumeAdminAssertionRequest(db, serverStop, owner, SERVER_STOP));
    }

    @Test
    void concurrentConsumersCanUseTheSameChallengeOnlyOnce() throws Exception {
        var owner = PassKey.insertUser(db, "owner").orElseThrow();
        var request = PassKey.insertAdminAssertionRequest(db, owner, RP_ID, ORIGIN, REQUEST_JSON,
                Instant.now().plusSeconds(300), STOP_ALL_TASKS);
        var ready = new CyclicBarrier(2);
        try (var firstConnection = DriverManager.getConnection(url, credentials);
             var secondConnection = DriverManager.getConnection(url, credentials);
             var workers = Executors.newFixedThreadPool(2)) {
            firstConnection.setSchema(schema);
            secondConnection.setSchema(schema);
            var first = workers.submit(() -> {
                ready.await(10, TimeUnit.SECONDS);
                return PassKey.consumeAdminAssertionRequest(firstConnection, request, owner, STOP_ALL_TASKS);
            });
            var second = workers.submit(() -> {
                ready.await(10, TimeUnit.SECONDS);
                return PassKey.consumeAdminAssertionRequest(secondConnection, request, owner, STOP_ALL_TASKS);
            });

            assertNotEquals(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS));
        }
    }
}
