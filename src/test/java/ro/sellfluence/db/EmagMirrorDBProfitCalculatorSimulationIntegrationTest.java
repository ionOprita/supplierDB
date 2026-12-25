package ro.sellfluence.db;

import ch.claudio.db.DB;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import ro.sellfluence.api.API;
import ro.sellfluence.api.ProfitCalculatorSimulation;
import ro.sellfluence.db.ExchangeRateTable.Rate;
import ro.sellfluence.db.versions.EmagMirrorDBVersion68;
import ro.sellfluence.db.versions.EmagMirrorDBVersion74;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.sql.DriverManager;
import java.time.LocalDate;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class EmagMirrorDBProfitCalculatorSimulationIntegrationTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void rejectsInvalidEdits() {
        for (var invalid : List.of("{\"netProfit\":2}", "{\"commissionRate\":101}",
                "{\"exchangeRate\":4.5}", "{\"exchangeRate\":null}",
                "{\"usdToRonRate\":4.5}", "{\"usdToRonRate\":null}",
                "{\"monthlyUnits\":1.5}", "{\"regime\":\"Other\"}", "{\"daysPerMonth\":30}")) {
            assertThrows(IllegalArgumentException.class, () -> ProfitCalculatorSimulation.parseChanges(MAPPER, invalid));
        }
    }

    @Test
    void loadsTheLatestBnrUsdRateAndMergesIndependentEdits() throws Exception {
        var url = System.getenv("ADS_TEST_DB_URL");
        assumeTrue(url != null && !url.isBlank(), "ADS_TEST_DB_URL is required for PostgreSQL integration tests");
        var properties = new Properties();
        var user = System.getenv("ADS_TEST_DB_USER");
        var password = System.getenv("ADS_TEST_DB_PASSWORD");
        if (user != null) properties.setProperty("user", user);
        if (password != null) properties.setProperty("password", password);
        var schema = "simulation_test_" + UUID.randomUUID().toString().replace("-", "");

        try (var db = DriverManager.getConnection(url, properties); var sql = db.createStatement()) {
            sql.execute("CREATE SCHEMA " + schema);
            try {
                db.setSchema(schema);
                EmagMirrorDBVersion68.version68(db);
                EmagMirrorDBVersion74.version74(db);
                sql.execute("""
                        UPDATE profit_calculator_simulation
                        SET inputs = '{"daysPerMonth":30,"exchangeRate":8.0}'
                        WHERE id = 1
                        """);
                var config = new HikariConfig();
                config.setJdbcUrl(url);
                config.setDataSourceProperties(properties);
                config.addDataSourceProperty("options", "-c search_path=" + schema);
                config.setAutoCommit(false);
                config.setMaximumPoolSize(2);
                try (var pool = new HikariDataSource(config); var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                    var mirror = new EmagMirrorDB(new DB(pool));
                    var api = new API(mirror);
                    var latestUsdDate = LocalDate.of(2026, 12, 21);
                    mirror.exchangeRates().upsertRates(List.of(
                            new Rate(latestUsdDate.plusDays(1), "EUR", new BigDecimal("5.3490"))));
                    var noUsd = MAPPER.readTree(api.getProfitCalculatorSimulation());
                    assertTrue(noUsd.path("usdToRonRate").isNull());
                    assertFalse(noUsd.has("exchangeRate"));
                    assertFalse(noUsd.has("daysPerMonth"));

                    mirror.exchangeRates().upsertRates(List.of(
                            new Rate(latestUsdDate, "USD", new BigDecimal("4.3648")),
                            new Rate(latestUsdDate.minusDays(3), "USD", new BigDecimal("4.2500"))));
                    var first = executor.submit(() -> {
                        api.updateProfitCalculatorSimulation(ProfitCalculatorSimulation.parseChanges(MAPPER, """
                                {"salePrice":120,"commissionRate":14,"dutyRate":0}
                                """));
                        return null;
                    });
                    var second = executor.submit(() -> {
                        api.updateProfitCalculatorSimulation(ProfitCalculatorSimulation.parseChanges(MAPPER, """
                                {"regime":"Profit","monthlyUnits":25}
                                """));
                        return null;
                    });
                    first.get();
                    second.get();
                    api.updateProfitCalculatorSimulation(ProfitCalculatorSimulation.parseChanges(MAPPER,
                            "{\"commissionRate\":null}"));
                    var saved = MAPPER.readTree(api.getProfitCalculatorSimulation());
                    assertEquals(120, saved.get("salePrice").asInt());
                    assertEquals(25, saved.get("monthlyUnits").asInt());
                    assertEquals("Profit", saved.get("regime").asString());
                    assertEquals(0, saved.get("dutyRate").asInt());
                    assertTrue(saved.path("usdToRonRate").isNumber());
                    assertEquals(0, new BigDecimal("4.3648").compareTo(saved.get("usdToRonRate").decimalValue()));
                    assertFalse(saved.has("commissionRate"));
                    assertFalse(saved.has("daysPerMonth"));
                    assertFalse(saved.has("exchangeRate"));
                }
            } finally {
                sql.execute("DROP SCHEMA " + schema + " CASCADE");
            }
        }
    }
}
