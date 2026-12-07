package ro.sellfluence.app;

import ch.claudio.db.DB;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.javalin.Javalin;
import org.junit.jupiter.api.Test;
import ro.sellfluence.db.PassKey;
import ro.sellfluence.db.StockCategoryTable;
import ro.sellfluence.db.StockImportTable;
import ro.sellfluence.db.versions.EmagMirrorDBVersion55;
import ro.sellfluence.db.versions.EmagMirrorDBVersion56;
import ro.sellfluence.db.versions.EmagMirrorDBVersion57;
import ro.sellfluence.db.versions.EmagMirrorDBVersion59;
import ro.sellfluence.db.versions.EmagMirrorDBVersion60;
import ro.sellfluence.db.versions.EmagMirrorDBVersion61;
import ro.sellfluence.db.versions.EmagMirrorDBVersion62;
import ro.sellfluence.db.versions.EmagMirrorDBVersion63;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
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
                EmagMirrorDBVersion55.version55(db);
                EmagMirrorDBVersion56.version56(db);
                EmagMirrorDBVersion57.version57(db);
                EmagMirrorDBVersion59.version59(db);
                EmagMirrorDBVersion61.installImportPlans(db);
                EmagMirrorDBVersion60.version60(db);
                EmagMirrorDBVersion62.version62(db);
                EmagMirrorDBVersion63.version63(db);
                sql.execute("""
                        CREATE TABLE vendor(id INT, vendor_group TEXT, company_name TEXT);
                        INSERT INTO vendor VALUES (1,'S','Firma S'),(2,'K','Firma K');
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
                              "%s":{"openingStock":90},"%s":{"manualSales":999,"imports":5,"offset":-3},
                              "%s":{"imports":15}}}]}
                        """.formatted(previous, month.plusMonths(8), previous, month, following, previous, month, following);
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
                        StockImportRoutes.register(cfg.routes, new StockImportTable(new DB(pool)));
                    }).start("127.0.0.1", 0);
                    try {
                        var base = "http://127.0.0.1:" + app.port() + "/app/stocuri";
                        assertEquals("S", call(client, base + "/categories", null, 200, false).at("/0/group").asString());
                        call(client, base + "/K/categories/9", null, 404, false);
                        var report = base + "/S/categories/9";
                        var overview = call(client, report, null, 200, false);
                        assertEquals(month.toString(), overview.get("from").asString());
                        assertEquals(month.plusMonths(6).toString(), overview.get("to").asString());
                        assertEquals(7, overview.get("months").size());
                        var lastMonth = month.plusMonths(8);
                        assertEquals(1, call(client, report + "?from=" + lastMonth, null, 200, false).get("months").size());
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
                        call(client, report + "/offset", offset(previous, 0, "-2"), 200, true);
                        var historical = call(client, report + "?from=" + previous + "&to=" + previous, null, 200, false);
                        assertEquals(-2, historical.at(point + "offset").asInt());
                        assertTrue(historical.at(point + "observedAt").isNull());
                        assertTrue(historical.at(point + "plannedAt").isNull());
                        call(client, write, body(previous, 1, "null", "0"), 200, true);
                        assertEquals(0, call(client, current, null, 200, false).at(point + "openingStock").asInt());
                        call(client, write, body(following, 0, "1", "null"), 400, true);
                        call(client, write, body(month, 3, "-1", "null"), 400, true);
                        call(client, write, body(month, 3, "1.5", "null"), 400, true);
                        call(client, write, body(month, 3, "1", "null").replace(",\"observedClosingStock\":null", ""), 400, true);
                        if (today.isBefore(month.atEndOfMonth()))
                            call(client, write, body(month, 3, "null", "7"), 400, true);
                        verifyImportPlan(client, report, month);
                        verifyOffset(client, report, month);
                        verifyShipments(client, report, base, month);
                    } finally {
                        app.stop();
                    }
                }
            } finally {
                sql.execute("DROP SCHEMA " + schema + " CASCADE");
            }
        }
    }

    private static void verifyImportPlan(HttpClient client, String report, YearMonth month) throws Exception {
        var endpoint = report + "/planned-imports";
        var following = month.plusMonths(1);
        var range = report + "?from=" + month + "&to=" + following;
        var points = "/products/0/months/";
        var before = call(client, range, null, 200, false);
        var nextClosing = before.at(points + "1/stockEom").decimalValue();
        call(client, endpoint, plan(month, 3, "12"), 403, false);
        call(client, endpoint, plan(month.minusMonths(1), 0, "12"), 400, true);
        call(client, endpoint, plan(month, 3, "-1"), 400, true);
        call(client, endpoint, plan(month, 3, "2.5"), 400, true);
        call(client, endpoint, plan(month, 3, "1").replace(",\"plannedImports\":1", ""), 400, true);
        call(client, endpoint, plan(month, 3, "12").replace("\"P\"", "\"missing\""), 404, true);

        assertEquals(4, call(client, endpoint, plan(month, 3, "12"), 200, true).get("revision").asInt());
        var after = call(client, range, null, 200, false);
        assertEquals(5, after.at(points + "0/sheetImports").asInt());
        assertEquals(12, after.at(points + "0/plannedImports").asInt());
        assertEquals(12, after.at(points + "0/imports").asInt());
        assertEquals("Ana", after.at(points + "0/plannedBy").asString());
        assertEquals(0, nextClosing.add(BigDecimal.valueOf(7)).compareTo(after.at(points + "1/stockEom").decimalValue()));
        assertEquals(before.at(points + "0/observedAt"), after.at(points + "0/observedAt"));
        call(client, report + "/observations", body(month, 3, "4", "null"), 409, true);
        call(client, report + "/observations", body(month, 4, "4", "null"), 200, true);
        call(client, endpoint, plan(month, 4, "0"), 409, true);
        call(client, endpoint, plan(month, 5, "0"), 200, true);
        var current = call(client, range, null, 200, false).at(points + "0");
        assertEquals(0, current.get("imports").asInt());
        assertEquals(4, current.get("observedSales").asInt());
        call(client, endpoint, plan(month, 6, "null"), 200, true);
        current = call(client, range, null, 200, false).at(points + "0");
        assertTrue(current.get("plannedImports").isNull());
        assertEquals(5, current.get("imports").asInt());

        // A plan entered before any measurement must keep the observation date and author empty.
        call(client, endpoint, plan(following, 0, "120"), 200, true);
        call(client, endpoint, plan(following, 0, "2"), 409, true);
        var future = call(client, range, null, 200, false).at(points + "1");
        assertEquals(120, future.get("imports").asInt());
        assertEquals(15, future.get("sheetImports").asInt());
        assertTrue(future.get("observedBy").isNull());
        assertTrue(future.get("observedAt").isNull());
    }

    private static String plan(YearMonth month, int revision, String units) {
        return """
                {"pnk":"P","month":"%s","revision":%d,"plannedImports":%s}
                """.formatted(month, revision, units);
    }

    private static void verifyShipments(HttpClient client, String report, String base, YearMonth month) throws Exception {
        var endpoint = report + "/shipments";
        var register = base + "/S/imports";
        var range = report + "?from=" + month + "&to=" + month.plusMonths(1);
        var point = "/products/0/months/0";
        var first = shipment(month, UUID.randomUUID(), 350);
        post(client, endpoint, first, 403, false);
        post(client, endpoint, first.replace("\"P\"", "\"missing\""), 404, true);
        post(client, endpoint, shipment(month.minusMonths(1), UUID.randomUUID(), 1), 400, true);
        post(client, endpoint, shipment(month, UUID.randomUUID(), 0), 400, true);
        assertTrue(call(client, register, null, 200, false).isEmpty());

        var request = HttpRequest.newBuilder(URI.create(endpoint)).header("Content-Type", "application/json")
                .header("X-Test-Role", "employee").POST(HttpRequest.BodyPublishers.ofString(first)).build();
        var a = client.sendAsync(request, HttpResponse.BodyHandlers.ofString());
        var b = client.sendAsync(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, a.join().statusCode(), a.join()::body);
        assertEquals(200, b.join().statusCode(), b.join()::body);
        var id = JSON.readTree(a.join().body()).get("id").asString();
        assertEquals(id, JSON.readTree(b.join().body()).get("id").asString());
        post(client, endpoint, first.replace("\"quantity\":350", "\"quantity\":351"), 409, true);
        var second = post(client, endpoint, shipment(month, UUID.randomUUID(), 50), 200, true).get("id").asString();
        assertNotEquals(id, second);

        var dossier = call(client, register + "/" + id, null, 200, false);
        assertEquals("incomplete", dossier.at("/calculation/workflow/state").asString());
        assertEquals(month.toString(), dossier.get("plannedMonth").asString());
        assertEquals("M1", dossier.at("/document/lines/0/model").asString());
        assertEquals("P", dossier.at("/document/lines/0/pnk").asString());
        assertEquals("350", dossier.at("/document/lines/0/quantity").asString());
        assertFalse(dossier.at("/document/fields").has("arrivalDate"));
        var records = call(client, register, null, 200, false);
        assertEquals(2, records.size());
        for (var record : records) assertEquals(month.toString(), record.get("plannedMonth").asString());
        assertTrue(call(client, base + "/K/imports", null, 200, false).isEmpty());
        var before = call(client, range, null, 200, false);
        assertEquals(5, before.at(point + "/baseImports").asInt());
        assertEquals(405, before.at(point + "/imports").asInt());
        assertEquals(2, before.at(point + "/shipments").size());
        var corrected = dossier.get("document").toString().replace("\"quantity\":\"350\"", "\"quantity\":\"340\"");
        assertEquals(month.toString(), call(client, register + "/" + id, corrected, 200, true).get("plannedMonth").asString());
        assertEquals(id, post(client, endpoint, first, 200, true).get("id").asString());
        var after = call(client, range, null, 200, false);
        assertEquals(395, after.at(point + "/imports").asInt());
        assertEquals(340, after.at(point + "/shipments/0/quantity").asInt());
        assertEquals(id, after.at(point + "/shipments/0/id").asString());
        assertEquals(before.at("/products/0/months/1/imports"), after.at("/products/0/months/1/imports"));
        assertEquals(before.at(point + "/observationRevision"), after.at(point + "/observationRevision"));

        var hundred = shipment(month, UUID.randomUUID(), 100);
        var created = post(client, endpoint, hundred, 200, true);
        var importId = created.get("id").asString();
        var reference = created.get("reference").asString();
        var path = register + "/" + importId;
        var registerTop = call(client, register, null, 200, false).get(0);
        assertEquals(importId, registerTop.get("id").asString());
        assertEquals(reference, registerTop.get("reference").asString());
        assertEquals(495, call(client, range, null, 200, false).at(point + "/imports").asInt());
        var revision = "{\"revision\":" + registerTop.get("revision").asLong() + "}";
        post(client, path + "/delete", revision, 403, false);
        var removed = post(client, path + "/delete", revision, 200, true);
        assertEquals("Ana", removed.get("deletedBy").asString());
        assertEquals(reference, removed.get("reference").asString());
        call(client, path, null, 404, true);
        assertEquals(2, call(client, register, null, 200, false).size());
        assertEquals(importId, call(client, register + "/deleted", null, 200, true).at("/0/id").asString());
        assertEquals(395, call(client, range, null, 200, false).at(point + "/imports").asInt());
        var restored = post(client, path + "/restore", "{\"revision\":" + removed.get("revision").asLong() + "}", 200, true);
        assertEquals(importId, restored.at("/document/id").asString());
        assertEquals(reference, restored.at("/document/fields/reference").asString());
        assertEquals(month.toString(), restored.get("plannedMonth").asString());
        assertEquals(495, call(client, range, null, 200, false).at(point + "/imports").asInt());
        assertTrue(call(client, register + "/deleted", null, 200, true).isEmpty());
    }

    private static String shipment(YearMonth month, UUID key, long quantity) {
        return """
                {"pnk":"P","month":"%s","quantity":%d,"requestId":"%s"}
                """.formatted(month, quantity, key);
    }

    private static void verifyOffset(HttpClient client, String report, YearMonth month) throws Exception {
        var endpoint = report + "/offset";
        var range = report + "?from=" + month + "&to=" + month.plusMonths(1);
        var before = call(client, range, null, 200, false);
        var first = "/products/0/months/0";
        var next = "/products/0/months/1/stockEom";
        var revision = before.at(first + "/observationRevision").asInt();
        var nextClosing = before.at(next).decimalValue();
        assertEquals(-3, before.at(first + "/sheetOffset").asInt());
        assertTrue(before.at(first + "/offsetOverride").isNull());

        var negative = offset(month, revision, "-8");
        call(client, endpoint, negative, 403, false);
        call(client, endpoint, negative.replace("-8}", "-2.5}"), 400, true);
        call(client, endpoint, negative.replace(",\"offsetOverride\":-8", ""), 400, true);
        call(client, endpoint, offset(month.plusMonths(1), 0, "9"), 400, true);
        call(client, endpoint, negative, 200, true);
        call(client, endpoint, negative, 409, true);
        call(client, report + "/planned-imports", plan(month, revision, "11"), 409, true);
        var after = call(client, range, null, 200, false);
        assertEquals(-8, after.at(first + "/offset").asInt());
        assertEquals(-8, after.at(first + "/offsetOverride").asInt());
        assertEquals("Ana", after.at(first + "/offsetBy").asString());
        assertEquals(before.at(first + "/plannedAt"), after.at(first + "/plannedAt"));
        assertEquals(before.at(first + "/observedAt"), after.at(first + "/observedAt"));
        assertEquals(0, nextClosing.subtract(BigDecimal.valueOf(5)).compareTo(after.at(next).decimalValue()));

        call(client, endpoint, offset(month, ++revision, "2"), 200, true);
        assertEquals(2, call(client, range, null, 200, false).at(first + "/offset").asInt());
        call(client, endpoint, offset(month, ++revision, "0"), 200, true);
        var zero = call(client, range, null, 200, false).at(first + "/offsetOverride");
        assertTrue(zero.isIntegralNumber());
        assertEquals(0, zero.asInt());
        call(client, endpoint, offset(month, ++revision, "null"), 200, true);
        var reset = call(client, range, null, 200, false);
        assertTrue(reset.at(first + "/offsetOverride").isNull());
        assertEquals(-3, reset.at(first + "/offset").asInt());
        assertEquals(0, nextClosing.compareTo(reset.at(next).decimalValue()));
    }

    private static String offset(YearMonth month, int revision, String units) {
        return """
                {"pnk":"P","month":"%s","revision":%d,"offsetOverride":%s}
                """.formatted(month, revision, units);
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
        return call(client, url, body == null ? "GET" : "PUT", body, expected, employee);
    }

    private static JsonNode post(HttpClient client, String url, String body, int expected, boolean employee)
            throws Exception {
        return call(client, url, "POST", body, expected, employee);
    }

    private static JsonNode call(HttpClient client, String url, String method, String body, int expected, boolean employee)
            throws Exception {
        var request = HttpRequest.newBuilder(URI.create(url)).header("Content-Type", "application/json");
        if (employee) request.header("X-Test-Role", "employee");
        if (body != null) request.method(method, HttpRequest.BodyPublishers.ofString(body));
        var response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(expected, response.statusCode(), response::body);
        assertEquals("no-store", response.headers().firstValue("Cache-Control").orElseThrow());
        return JSON.readTree(response.body());
    }
}
