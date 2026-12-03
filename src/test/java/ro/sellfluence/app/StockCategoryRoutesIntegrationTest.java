package ro.sellfluence.app;

import ch.claudio.db.DB;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.javalin.Javalin;
import org.junit.jupiter.api.Test;
import ro.sellfluence.db.PassKey;
import ro.sellfluence.db.StockCategoryTable;
import ro.sellfluence.db.versions.EmagMirrorDBVersion57;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.Locale;
import java.util.Properties;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class StockCategoryRoutesIntegrationTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Test
    void categoryShowsFinalizedUnitsAndPreservesConcurrentEmployeeMeasurements() throws Exception {
        var url = System.getenv("ADS_TEST_DB_URL");
        assumeTrue(url != null && !url.isBlank(), "Requires a disposable PostgreSQL database");
        var credentials = new Properties();
        for (String key : new String[]{"user", "password"}) {
            var value = System.getenv("ADS_TEST_DB_" + key.toUpperCase(Locale.ROOT));
            if (value != null) credentials.setProperty(key, value);
        }
        var schema = "category_routes_" + UUID.randomUUID().toString().replace("-", "");
        var today = LocalDate.now(ZoneId.of("Europe/Bucharest"));
        var month = YearMonth.from(today);
        try (var db = DriverManager.getConnection(url, credentials); var sql = db.createStatement()) {
            sql.execute("CREATE SCHEMA " + schema);
            try {
                db.setSchema(schema);
                EmagMirrorDBVersion57.version57(db);
                sql.execute("""
                        CREATE TABLE vendor(id INT, vendor_group TEXT);
                        INSERT INTO vendor VALUES (1,'S'),(2,'K');
                        CREATE TABLE emag_order(surrogate_id INT, vendor_id INT, id INT, status INT,
                                                date TIMESTAMP, created TIMESTAMP, modified TIMESTAMP);
                        CREATE TABLE product_in_order(emag_order_surrogate_id INT, part_number_key TEXT, quantity INT);
                        """);
                addOrder(sql, 1, 1, 1, 4, month.minusMonths(1).atDay(1), 8);
                addOrder(sql, 2, 1, 2, 4, month.atDay(1), 6);
                addOrder(sql, 3, 1, 3, 0, month.atDay(1), 90);
                addOrder(sql, 4, 2, 4, 4, month.atDay(1), 300);
                var previous = month.minusMonths(1);
                var following = month.plusMonths(1);
                var source = """
                        {"firstMonth":"%s","lastMonth":"%s","startAfterDays":5,"delayDays":0.5,
                         "marketUnits":{"%s":10,"%s":15,"%s":15},"products":[
                           {"name":"M1","company":"S","pnk":"P","withdrawn":false,"months":{
                              "%s":{"openingStock":90},"%s":{"manualSales":999}}}]}
                        """.formatted(previous, following, previous, month, following, previous, month);
                try (var insert = db.prepareStatement("INSERT INTO stock_category VALUES ('S',9,'Trimmers',1,?::jsonb)")) {
                    insert.setString(1, source);
                    insert.executeUpdate();
                }
                var config = new HikariConfig();
                config.setJdbcUrl(url);
                config.setDataSourceProperties(credentials);
                config.setSchema(schema);
                config.setMaximumPoolSize(2);
                try (var pool = new HikariDataSource(config); var client = HttpClient.newHttpClient()) {
                    var app = Javalin.create(cfg -> {
                        cfg.routes.before(ctx -> {
                            if ("employee".equals(ctx.header("X-Test-Role")))
                                ctx.sessionAttribute("user", new PassKey.User("Ana", PassKey.Role.user));
                        });
                        StockCategoryRoutes.register(cfg.routes, new StockCategoryTable(new DB(pool)));
                    }).start("127.0.0.1", 0);
                    try {
                        var base = "http://127.0.0.1:" + app.port() + "/app/stocuri";
                        assertEquals("S", call(client, base + "/categories", null, 200, false).at("/0/group").asString());
                        call(client, base + "/K/categories/9", null, 404, false);
                        var report = base + "/S/categories/9";
                        var current = report + "?from=" + month + "&to=" + month;
                        var point = "/products/0/months/0/";
                        assertEquals(6, call(client, current, null, 200, false).at(point + "actualSales").asInt());
                        var write = report + "/observations";
                        var measured = body(month, 0, "10", "null");
                        call(client, write, measured, 403, false);
                        call(client, write, measured, 200, true);
                        call(client, write, measured, 409, true);
                        addOrder(sql, 5, 1, 5, 4, today, 3);
                        // Re-saving a stock-only edit must leave the original MTD baseline in place.
                        call(client, write, body(month, 1, "10", "null"), 200, true);
                        var updated = call(client, current, null, 200, false).at("/products/0/months/0");
                        assertEquals(9, updated.get("actualSales").asInt());
                        assertEquals(10, updated.get("observedSales").asInt());
                        assertEquals(13, updated.get("effectiveSales").asInt());
                        assertEquals(999, updated.get("manualSales").asInt());
                        assertEquals("Ana", updated.get("observedBy").asString());
                        call(client, write, body(month, 2, "null", "null"), 200, true);
                        assertEquals(9, call(client, current, null, 200, false).at(point + "effectiveSales").asInt());
                        call(client, write, measured, 409, true);
                        call(client, write, body(previous, 0, "null", "0"), 200, true);
                        assertEquals(0, call(client, current, null, 200, false).at(point + "openingStock").asInt());
                        call(client, write, body(following, 0, "1", "null"), 400, true);
                        call(client, write, body(month, 3, "-1", "null"), 400, true);
                        call(client, write, body(month, 3, "1.5", "null"), 400, true);
                        call(client, write, body(month, 3, "1", "null").replace(",\"observedClosingStock\":null", ""), 400, true);
                        if (today.isBefore(month.atEndOfMonth()))
                            call(client, write, body(month, 3, "null", "7"), 400, true);
                    } finally {
                        app.stop();
                    }
                }
            } finally {
                sql.execute("DROP SCHEMA " + schema + " CASCADE");
            }
        }
    }

    private static void addOrder(Statement sql, int row, int vendor, int order, int status,
                                 LocalDate date, int quantity) throws Exception {
        sql.execute("INSERT INTO emag_order VALUES (%d,%d,%d,%d,'%s',NULL,NULL)".formatted(row, vendor, order, status, date));
        sql.execute("INSERT INTO product_in_order VALUES (%d,'P',%d)".formatted(row, quantity));
    }

    private static String body(YearMonth month, int revision, String sales, String stock) {
        return """
                {"pnk":"P","month":"%s","revision":%d,"observedSales":%s,"observedClosingStock":%s}
                """.formatted(month, revision, sales, stock);
    }

    private static JsonNode call(HttpClient client, String url, String body, int expected, boolean employee)
            throws Exception {
        var request = HttpRequest.newBuilder(URI.create(url)).header("Content-Type", "application/json");
        if (employee) request.header("X-Test-Role", "employee");
        if (body != null) request.PUT(HttpRequest.BodyPublishers.ofString(body));
        var response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(expected, response.statusCode(), response::body);
        assertEquals("no-store", response.headers().firstValue("Cache-Control").orElseThrow());
        return JSON.readTree(response.body());
    }
}
