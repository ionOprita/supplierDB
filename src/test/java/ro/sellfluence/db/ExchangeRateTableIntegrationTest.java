package ro.sellfluence.db;

import ch.claudio.db.DB;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import ro.sellfluence.db.ExchangeRateTable.Rate;
import ro.sellfluence.db.versions.SetupDB;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.Properties;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class ExchangeRateTableIntegrationTest {
    private static final LocalDate FRIDAY = LocalDate.of(2026, 12, 18);
    private static final LocalDate MONDAY = FRIDAY.plusDays(3);
    private static final BigDecimal TWO_HUNDRED = new BigDecimal("200");

    private final String schema = "exchange_rate_test_" + UUID.randomUUID().toString().replace("-", "");
    private Connection sql;
    private HikariDataSource pool;
    private ExchangeRateTable rates;

    @BeforeEach
    void migrateFromVersion73() throws SQLException {
        String url = System.getenv("ADS_TEST_DB_URL");
        assumeTrue(url != null && !url.isBlank(), "ADS_TEST_DB_URL must refer to a disposable PostgreSQL database");
        var properties = new Properties();
        String user = System.getenv("ADS_TEST_DB_USER");
        String password = System.getenv("ADS_TEST_DB_PASSWORD");
        if (user != null) properties.setProperty("user", user);
        if (password != null) properties.setProperty("password", password);

        sql = DriverManager.getConnection(url, properties);
        try (var statement = sql.createStatement()) {
            statement.execute("CREATE SCHEMA " + schema);
            sql.setSchema(schema);
            statement.execute("""
                    CREATE TABLE version_info (version INTEGER PRIMARY KEY, date TIMESTAMPTZ);
                    INSERT INTO version_info VALUES (73, CURRENT_TIMESTAMP);
                    CREATE TABLE product_performance_sale_event (id BIGINT);
                    """);
        }

        var config = new HikariConfig();
        config.setJdbcUrl(url);
        config.setDataSourceProperties(properties);
        config.addDataSourceProperty("options", "-c search_path=" + schema);
        config.setAutoCommit(false);
        config.setMaximumPoolSize(2);
        pool = new HikariDataSource(config);
        var database = new DB(pool);
        SetupDB.setupAndUpdateDB(database);
        rates = new EmagMirrorDB(database).exchangeRates();
    }

    @AfterEach
    void dropSchema() throws SQLException {
        if (pool != null) pool.close();
        if (sql != null) {
            try (var connection = sql; var statement = connection.createStatement()) {
                statement.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
            }
        }
    }

    @Test
    void selectsTheLatestRatePerCurrencyAndFallsBackAcrossNonBankingDays() throws SQLException {
        rates.upsertRates(List.of(rate(FRIDAY, "EUR", "5.3490"), rate(FRIDAY, "HUF", "0.014614"),
                rate(MONDAY, "EUR", "5.4000"), rate(MONDAY, "GBP", "3")));

        assertAmount("1080", rates.convertToRon(TWO_HUNDRED, "eur"));
        assertAmount("1080", rates.convertToRon(TWO_HUNDRED, "EUR", MONDAY));
        assertAmount("1069.80", rates.convertToRon(TWO_HUNDRED, "EUR", FRIDAY.plusDays(1)));
        assertAmount("2.9228", rates.convertToRon(TWO_HUNDRED, "HUF"));

        assertAmount("200", rates.convertFromRon(new BigDecimal("2.9228"), "HUF"));
        assertAmount("200", rates.convertFromRon(new BigDecimal("1069.80"), "eUr", FRIDAY.plusDays(2)));
        assertAmount("0.3333333333333333333333333333333333", rates.convertFromRon(BigDecimal.ONE, "GBP"));
    }

    @Test
    void reportsMissingRatesAndPreservesRonAmountsExactly() throws SQLException {
        rates.upsertRates(List.of(rate(FRIDAY, "EUR", "5.3490")));

        assertEquals(Optional.empty(), rates.convertToRon(TWO_HUNDRED, "USD"));
        assertEquals(Optional.empty(), rates.convertFromRon(TWO_HUNDRED, "USD"));
        assertEquals(Optional.empty(), rates.convertToRon(TWO_HUNDRED, "EUR", FRIDAY.minusDays(1)));
        assertEquals(Optional.empty(), rates.convertFromRon(TWO_HUNDRED, "EUR", FRIDAY.minusDays(1)));

        var amount = new BigDecimal("1234567890123456789012345678901234567890.00");
        assertEquals(Optional.of(amount), rates.convertToRon(amount, "ron"));
        assertEquals(Optional.of(amount), rates.convertFromRon(amount, "RON", LocalDate.of(1990, 1, 1)));
    }

    @Test
    void overlappingBatchesUpdateCorrectionsAndRetainHistory() throws SQLException {
        var original = List.of(rate(FRIDAY, "EUR", "5.3490"), rate(FRIDAY, "HUF", "0.014614"));
        rates.upsertRates(original);
        rates.upsertRates(original);
        var newer = List.of(rate(FRIDAY, "eur", "5.3500"), rate(MONDAY, "EUR", "5.4000"));
        rates.upsertRates(newer);
        rates.upsertRates(newer);

        assertAmount("1070", rates.convertToRon(TWO_HUNDRED, "EUR", FRIDAY));
        assertAmount("1080", rates.convertToRon(TWO_HUNDRED, "EUR"));
        assertAmount("2.9228", rates.convertToRon(TWO_HUNDRED, "HUF"));
        try (var statement = sql.createStatement(); var rows = statement.executeQuery("SELECT count(*) FROM exchange_rate")) {
            rows.next();
            assertEquals(3, rows.getInt(1));
        }
    }

    @Test
    void aRejectedRowRollsBackTheWholeBatch() throws SQLException {
        rates.upsertRates(List.of(rate(FRIDAY, "EUR", "5.3490")));
        assertThrows(SQLException.class, () -> rates.upsertRates(List.of(rate(FRIDAY, "EUR", "5.3500"),
                rate(MONDAY, "HUF", "0.014614"), rate(MONDAY, "GBP", "0"))));

        assertAmount("1069.80", rates.convertToRon(TWO_HUNDRED, "EUR"));
        assertEquals(Optional.empty(), rates.convertFromRon(TWO_HUNDRED, "HUF"));
    }

    private static Rate rate(LocalDate date, String currency, String value) {
        return new Rate(date, currency, new BigDecimal(value));
    }

    private static void assertAmount(String expected, Optional<BigDecimal> actual) {
        var converted = actual.orElseThrow();
        assertEquals(0, new BigDecimal(expected).compareTo(converted), () -> "Converted amount was " + converted);
    }
}
