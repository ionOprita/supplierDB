package ro.sellfluence.db;

import ch.claudio.db.DB;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import ro.sellfluence.api.API;
import ro.sellfluence.api.ProfitCalculatorSimulation;
import ro.sellfluence.db.versions.EmagMirrorDBVersion68;
import tools.jackson.databind.ObjectMapper;

import java.sql.DriverManager;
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
        for (var invalid : List.of("{\"netProfit\":2}", "{\"commissionRate\":101}", "{\"exchangeRate\":0}",
                "{\"monthlyUnits\":1.5}", "{\"regime\":\"Other\"}", "{\"daysPerMonth\":30}")) {
            assertThrows(IllegalArgumentException.class, () -> ProfitCalculatorSimulation.parseChanges(MAPPER, invalid));
        }
    }

    @Test
    void persistsOneSharedScenarioAndMergesIndependentEdits() throws Exception {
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
                sql.execute("""
                        UPDATE profit_calculator_simulation SET inputs = '{"daysPerMonth":30}' WHERE id = 1
                        """);
                var config = new HikariConfig();
                config.setJdbcUrl(url);
                config.setDataSourceProperties(properties);
                config.addDataSourceProperty("options", "-c search_path=" + schema);
                config.setAutoCommit(false);
                config.setMaximumPoolSize(2);
                try (var pool = new HikariDataSource(config); var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                    var api = new API(new EmagMirrorDB(new DB(pool)));
                    assertTrue(MAPPER.readTree(api.getProfitCalculatorSimulation()).isEmpty());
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
                    assertFalse(saved.has("commissionRate"));
                    assertFalse(saved.has("daysPerMonth"));
                }
            } finally {
                sql.execute("DROP SCHEMA " + schema + " CASCADE");
            }
        }
    }
}
