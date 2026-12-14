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
import ro.sellfluence.db.versions.EmagMirrorDBVersion64;
import ro.sellfluence.db.versions.EmagMirrorDBVersion65;
import ro.sellfluence.db.versions.EmagMirrorDBVersion66;
import ro.sellfluence.db.versions.EmagMirrorDBVersion67;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Instant;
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
    void categoryPreservesHistoricalStockAndSupportsSalesAndImportEdits() throws Exception {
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
                        INSERT INTO vendor VALUES (1,'S','Firma S'),(2,'K','Firma K'),(3,'Z','Firma Z');
                        CREATE TABLE product(vendor INT, emag_pnk TEXT, continue_to_sell BOOLEAN NOT NULL);
                        INSERT INTO product VALUES (1,'P',TRUE),(1,'P2',FALSE),(2,'P4',TRUE);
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
                         "transportSettings":{"airMonths":3,"seaMonths":6,"airDays":12,"railDays":42,"seaDays":90},
                         "sheetMarketShare":{"%s":0.0721},"marketUnits":{"%s":10,"%s":15,"%s":15,"%s":30},"products":[
                           {"name":"M1","company":"S","pnk":"P","withdrawn":false,"months":{
                              "%s":{"openingStock":60},"%s":{"manualSales":999,"imports":5,"offset":-3},
                              "%s":{"imports":15}}},{"name":"M2","pnk":"P2","withdrawn":false,"months":{}},
                              {"name":"M3","pnk":"P3","withdrawn":false,"months":{"%s":{"openingStock":812}}}]}
                        """.formatted(previous, month.plusMonths(8), following, previous, month, following, month.plusMonths(2),
                                previous, month, following, previous);
                try (var insert = db.prepareStatement("INSERT INTO stock_category VALUES ('S',9,'Trimmers',1,?::jsonb)")) {
                    insert.setString(1, source);
                    insert.executeUpdate();
                }
                sql.execute("""
                        INSERT INTO stock_category VALUES ('S',19,'Accessories',2,
                            '{"firstMonth":"%s","lastMonth":"%s","startAfterDays":5,"delayDays":0,"marketUnits":{},"products":[
                             {"name":"Case","pnk":"P4","months":{}},{"name":"Old case","pnk":"OLD","withdrawn":true,"months":{}}]}')
                        """.formatted(month, month.plusMonths(8)));
                sql.execute("""
                        INSERT INTO stock_category_observation (vendor_group, sheet_id, pnk, month, revision,
                            observed_by, observed_sales, sales_measured_on, db_sales_at_measurement, observed_closing_stock,
                            offset_override, offset_by, offset_at)
                        VALUES ('S',9,'P','%s',1,'Ana',NULL,NULL,NULL,47,-2,'Ana',CURRENT_TIMESTAMP),
                               ('S',9,'P','%s',2,'Ana',10,'%s',6,NULL,-2,'Ana',CURRENT_TIMESTAMP),
                               ('S',9,'P2','%s',1,'Ana',19,'%s',NULL,22,NULL,NULL,NULL)
                        """.formatted(previous.atDay(1), month.atDay(1), today, previous.atDay(1), previous.atEndOfMonth()));
                EmagMirrorDBVersion64.version64(db);
                EmagMirrorDBVersion65.version65(db);
                EmagMirrorDBVersion66.version66(db);
                seedLegacyDossiers(sql, month);
                EmagMirrorDBVersion67.version67(db);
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
                        assertEquals(previous.toString(), overview.get("from").asString());
                        assertEquals(month.plusMonths(6).toString(), overview.get("to").asString());
                        assertEquals(8, overview.get("months").size());
                        assertEquals(0.0721, overview.at("/months/2/sheetMarketShare").asDouble());
                        var lastMonth = month.plusMonths(8);
                        assertEquals(1, call(client, report + "?from=" + lastMonth, null, 200, false).get("months").size());
                        var current = report + "?from=" + month + "&to=" + month;
                        verifyCentralizer(client, base, current, month);
                        var point = "/products/0/months/0/";
                        assertEquals(6, call(client, current, null, 200, false).at(point + "actualSales").asInt());
                        verifyHistoricalStockIsReadOnly(client, report, previous, month);
                        addOrder(sql, 5, 1, 5, 4, today, 3);
                        var updated = call(client, current, null, 200, false).at("/products/0/months/0");
                        assertEquals(9, updated.get("actualSales").asInt());
                        assertEquals(10, updated.get("observedSales").asInt());
                        assertEquals(13, updated.get("effectiveSales").asInt());
                        assertEquals(999, updated.get("manualSales").asInt());
                        assertEquals("Ana", updated.get("observedBy").asString());
                        verifyImportPlan(client, report, month);
                        verifyShipments(client, report, base, month);
                        verifyLegacyDossiers(client, base, month);
                        verifySalesCorrections(client, report, month, sql);
                        call(client, report + "/sales-forecast", forecast(previous, 0, "37"), 400, true);
                        verifyForecast(client, report, month, 37);
                        verifyForecast(client, report, following, 74);
                        verifyClosingStock(client, report, month, sql);
                        verifyHistoricalImportPlan(client, report, previous, sql);
                        verifyCentralizer(client, base, current, month);
                        if (Boolean.getBoolean("stockCategories.browser"))
                            StockCategoryBrowserTest.verifyClosingStockInBrowser("http://127.0.0.1:" + app.port(), month, sql);
                    } finally {
                        app.stop();
                    }
                }
            } finally {
                sql.execute("DROP SCHEMA " + schema + " CASCADE");
            }
        }
    }

    private static void verifyCentralizer(HttpClient client, String base, String current, YearMonth month) throws Exception {
        var overview = call(client, base + "/S/centralizator", null, 200, false);
        assertEquals(month.toString(), overview.get("asOf").asString().substring(0, 7));
        var end = month.plusMonths(8).withMonth(12);
        int monthCount = Math.toIntExact(month.until(end, java.time.temporal.ChronoUnit.MONTHS) + 1);
        assertEquals(monthCount, overview.get("months").size());
        assertEquals(end.toString(), overview.get("months").get(monthCount - 1).asString());
        assertTrue(overview.get("markers").get(month.plusMonths(6).toString()).toString().contains("\"SEA\""));
        assertEquals(4, overview.get("products").size());
        var category = call(client, current, null, 200, false);
        boolean foundTrimmer = false;
        for (var row : overview.get("products")) {
            assertEquals(monthCount, row.get("balances").size());
            assertEquals(monthCount, row.get("scenarios").size());
            assertNotEquals("OLD", row.get("pnk").asString());
            if (row.get("pnk").asString().equals("P")) {
                foundTrimmer = true;
                assertTrue(row.get("continueToSell").asBoolean());
                assertEquals("Trimmers", row.get("category").asString());
                var point = category.at("/products/0/months/0");
                assertEquals(point.get("stockEom"), row.at("/balances/0"));
                assertEquals(point.get("forecast"), row.at("/scenarios/0/forecast"));
                assertEquals(point.get("usedMonthlySales"), row.at("/scenarios/0/demand"));
                assertEquals(point.get("prudentStockEom"), row.at("/scenarios/0/prudent"));
                assertEquals(point.get("optimisticStockEom"), row.at("/scenarios/0/optimistic"));
                assertEquals(point.get("imports"), row.at("/scenarios/0/imports"));
                assertEquals(point.get("withdrawals"), row.at("/scenarios/0/withdrawals"));
            }
            if (row.get("pnk").asString().equals("P2")) assertFalse(row.get("attention").asBoolean());
            if (row.get("pnk").asString().equals("P4")) {
                assertTrue(row.get("continueToSell").isNull());
                assertTrue(row.get("attention").isNull());
                assertTrue(row.at("/balances/0").isNull());
                assertEquals("unknown", row.at("/depletion/status").asString());
            }
        }
        assertTrue(foundTrimmer);
    }

    private static void verifySalesCorrections(HttpClient client, String report, YearMonth month, Statement sql)
            throws Exception {
        var endpoint = report + "/sales-correction";
        var previous = month.minusMonths(1);
        var range = report + "?from=" + previous + "&to=" + month;
        var data = call(client, range, null, 200, false);
        var product = "/products/0/months/";
        var current = product + "1";
        var otherProduct = data.at("/products/1/months/0");
        assertEquals(19, otherProduct.get("usedMonthlySales").asInt());
        assertEquals(22, otherProduct.get("stockEom").asInt());
        var revision = data.at(current + "/observationRevision").asInt();

        call(client, endpoint, sales(month, revision, "set", "47"), 403, false);
        call(client, endpoint, sales(month, revision, "set", "-1"), 400, true);
        call(client, endpoint, sales(month, revision, "adjust", "1.5"), 400, true);
        call(client, endpoint, sales(month, revision, "adjust", "0"), 400, true);
        call(client, endpoint, sales(month.plusMonths(1), 0, "set", "47"), 400, true);
        call(client, endpoint, sales(month, revision, "clear", "3"), 400, true);
        call(client, report + "/planned-imports", plan(month, revision++, "7"), 200, true);
        call(client, endpoint, sales(month, revision++, "set", "47"), 200, true);
        addOrder(sql, 6, 1, 6, 4, month.atDay(1), 2);
        var fixed = call(client, range, null, 200, false).at(current);
        assertEquals(11, fixed.get("actualSales").asInt());
        assertEquals(47, fixed.get("usedMonthlySales").asInt());
        var plusThree = sales(month, revision++, "adjust", "3");
        call(client, endpoint, plusThree, 200, true);
        call(client, endpoint, plusThree, 409, true);
        assertEquals(50, call(client, range, null, 200, false).at(current + "/usedMonthlySales").asInt());
        call(client, endpoint, sales(month, revision++, "adjust", "2"), 200, true);
        var adjusted = call(client, range, null, 200, false).at(current);
        assertEquals(52, adjusted.get("usedMonthlySales").asInt());
        assertEquals(5, adjusted.get("salesAdjustment").asInt());
        assertEquals(0, fixed.get("stockEom").decimalValue().subtract(BigDecimal.valueOf(5))
                .compareTo(adjusted.get("stockEom").decimalValue()));
        call(client, endpoint, sales(month, revision, "adjust", "-53"), 400, true);
        call(client, endpoint, sales(month, revision++, "set", "0"), 200, true);
        assertEquals(0, call(client, range, null, 200, false).at(current + "/usedMonthlySales").asInt());

        call(client, endpoint, sales(month, revision++, "clear", "null"), 200, true);
        var cleared = call(client, range, null, 200, false).at(current);
        assertTrue(cleared.get("fixedMonthlySales").isNull());
        assertTrue(cleared.get("observedSales").isNull());
        assertEquals(0, cleared.get("salesAdjustment").asInt());
        assertEquals(7, cleared.get("plannedImports").asInt());
        assertEquals(-2, cleared.get("offsetOverride").asInt());
        call(client, endpoint, sales(month, revision++, "adjust", "3"), 200, true);
        var automatic = call(client, range, null, 200, false).at(current);
        assertEquals(11, automatic.get("actualSales").asInt());
        assertEquals(0, cleared.get("usedMonthlySales").decimalValue().add(BigDecimal.valueOf(3))
                .compareTo(automatic.get("usedMonthlySales").decimalValue()));

        var historical = data.at(product + "0");
        var pastRevision = historical.get("observationRevision").asInt();
        call(client, endpoint, sales(previous, pastRevision++, "set", "5"), 200, true);
        call(client, endpoint, sales(previous, pastRevision, "clear", "null"), 200, true);
        var restored = call(client, range, null, 200, false);
        assertEquals(historical.get("observedClosingStock"), restored.at(product + "0/observedClosingStock"));
        assertEquals(historical.get("offsetOverride"), restored.at(product + "0/offsetOverride"));
        assertEquals(automatic, restored.at(current));
        assertEquals(otherProduct, restored.at("/products/1/months/0"));

        // Two simultaneous first edits and a later retry can apply an adjustment only once.
        var firstEdit = sales(month, 0, "adjust", "1").replace("\"P\"", "\"P2\"");
        var request = HttpRequest.newBuilder(URI.create(endpoint)).header("Content-Type", "application/json")
                .header("X-Test-Role", "employee").PUT(HttpRequest.BodyPublishers.ofString(firstEdit)).build();
        var first = client.sendAsync(request, HttpResponse.BodyHandlers.ofString());
        var second = client.sendAsync(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(java.util.List.of(200, 409), java.util.stream.Stream.of(first, second)
                .map(response -> response.join().statusCode()).sorted().toList());
        call(client, endpoint, firstEdit, 409, true);
        assertEquals(1, call(client, range, null, 200, false).at("/products/1/months/1/salesAdjustment").asInt());
    }

    private static void verifyForecast(HttpClient client, String report, YearMonth month, int nextEstimate) throws Exception {
        var range = report + "?from=" + month + "&to=" + month.plusMonths(1);
        var endpoint = report + "/sales-forecast";
        var before = call(client, range, null, 200, false);
        var point = "/products/0/months/0/";
        var next = "/products/0/months/1/";
        int revision = before.at(point + "observationRevision").asInt();
        var set = forecast(month, revision, "37");
        call(client, endpoint, set, 403, false);
        call(client, endpoint, forecast(month, revision, "-1"), 400, true);
        call(client, endpoint, forecast(month, revision, "2.5"), 400, true);
        call(client, endpoint, set.replace(",\"quantity\":37", ""), 400, true);
        assertEquals(revision + 1, call(client, endpoint, set, 200, true).get("revision").asInt());
        call(client, endpoint, set, 409, true);
        var saved = call(client, range, null, 200, false);
        assertEquals(37, saved.at(point + "forecastOverride").asInt());
        assertEquals(37, saved.at(point + "projectedSales").asInt());
        assertEquals("manual_forecast", saved.at(point + "salesBasis").asString());
        assertEquals(before.at(point + "actualSales"), saved.at(point + "actualSales"));
        assertEquals(before.at(point + "salesAdjustment"), saved.at(point + "salesAdjustment"));
        assertEquals(before.at(point + "plannedImports"), saved.at(point + "plannedImports"));
        assertEquals(before.at("/months/0/sheetMarketShare"), saved.at("/months/0/sheetMarketShare"));
        assertEquals(before.at("/products/1"), saved.at("/products/1"));
        var expectedClosing = before.at(point + "stockEom").decimalValue()
                .add(before.at(point + "usedMonthlySales").decimalValue()).subtract(BigDecimal.valueOf(37));
        assertEquals(0, expectedClosing.compareTo(saved.at(point + "stockEom").decimalValue()));
        assertEquals(0, expectedClosing.compareTo(saved.at(next + "openingForCalculation").decimalValue()));
        assertEquals(nextEstimate, saved.at(next + "projectedSales").asInt());

        call(client, endpoint, forecast(month, ++revision, "0"), 200, true);
        var zero = call(client, range, null, 200, false);
        assertEquals(0, zero.at(point + "forecastOverride").asLong(-1));
        assertEquals(0, zero.at(point + "usedMonthlySales").asInt(-1));
        call(client, endpoint, forecast(month, ++revision, "null"), 200, true);
        var restored = call(client, range, null, 200, false);
        assertTrue(restored.at(point + "forecastOverride").isNull());
        assertEquals(before.at(point + "projectedSales"), restored.at(point + "projectedSales"));
        assertEquals(before.at(point + "stockEom"), restored.at(point + "stockEom"));
        assertEquals(before.at("/products/0/months/1"), restored.at("/products/0/months/1"));
    }

    private static String forecast(YearMonth month, int revision, String quantity) {
        return """
                {"pnk":"P","month":"%s","revision":%d,"quantity":%s}
                """.formatted(month, revision, quantity);
    }

    private static void verifyClosingStock(HttpClient client, String report, YearMonth month, Statement sql) throws Exception {
        var endpoint = report + "/closing-stock";
        var future = month.plusMonths(1);
        var futureReport = report + "?from=" + future + "&to=" + future;
        var point = "/products/2/months/0/";
        assertEquals(812, call(client, futureReport, null, 200, false).at(point + "stockEom").asInt());
        var firstEdit = closing("P3", future, 0, "812.0000", 800L);
        call(client, endpoint, firstEdit, 403, false);
        call(client, endpoint, firstEdit.replace(",\"quantity\":800", ""), 400, true);
        call(client, endpoint, closing("P3", future, 0, "bad", 800L), 400, true);
        call(client, endpoint, closing("P3", future, 0, "812.000000000000000001", 800L), 409, true);
        var request = HttpRequest.newBuilder(URI.create(endpoint)).header("Content-Type","application/json")
                .header("X-Test-Role", "employee").PUT(HttpRequest.BodyPublishers.ofString(firstEdit)).build();
        var first = client.sendAsync(request, HttpResponse.BodyHandlers.ofString());
        var second = client.sendAsync(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(java.util.List.of(200, 409), java.util.stream.Stream.of(first, second)
                .map(response -> response.join().statusCode()).sorted().toList());
        assertEquals(800, call(client, futureReport, null, 200, false).at(point + "stockEom").asInt());

        post(client, report + "/shipments", shipment(future, UUID.randomUUID(), 10).replace("\"P\"", "\"P3\""), 200, true);
        var moved = call(client, futureReport, null, 200, false);
        assertEquals(810, moved.at(point + "stockEom").asInt());
        assertEquals(1, moved.at(point + "observationRevision").asInt());
        call(client, endpoint, closing("P3", future, 1, "800", 805L), 409, true);
        call(client, endpoint, closing("P3", future, 1, "810", 805L), 200, true);
        assertEquals(805, call(client, futureReport, null, 200, false).at(point + "stockEom").asInt());
        call(client, endpoint, closing("P3", future, 2, "805", 0L), 200, true);
        assertEquals(0, call(client, futureReport, null, 200, false).at(point + "stockEom").asInt());
        call(client, endpoint, closing("P3", future, 3, "0", -1L), 200, true);
        call(client, endpoint, closing("P3", future, 4, "-1", null), 200, true);
        var restored = call(client, futureReport, null, 200, false);
        assertEquals(822, restored.at(point + "stockEom").asInt());
        assertTrue(restored.at(point + "closingAdjustment").isNull());

        var unknown = month.plusMonths(8);
        assertTrue(call(client, report + "?from=" + unknown + "&to=" + unknown, null, 200, false)
                .at(point + "stockEom").isNull());
        call(client, endpoint, closing("P3", unknown, 0, null, 100L), 400, true);

        var previous = month.minusMonths(1);
        var history = report + "?from=" + previous + "&to=" + month;
        var historical = "/products/0/months/0/";
        var data = call(client, history, null, 200, false);
        assertEquals(47, data.at(historical + "stockEom").asInt());
        int revision = data.at(historical + "observationRevision").asInt();
        call(client, endpoint, closing("P", previous, revision++, "47", 45L), 200, true);
        // A later worksheet refresh supplies a receipt for the already closed month.
        sql.execute("""
                UPDATE stock_category SET source = jsonb_set(source, ARRAY['products','0','months','%s','imports'], '10')
                WHERE vendor_group = 'S' AND sheet_id = 9
                """.formatted(previous));
        var updated = call(client, history, null, 200, false);
        assertEquals(55, updated.at(historical + "stockEom").asInt());
        assertEquals(55, updated.at("/products/0/months/1/openingForCalculation").asInt());
        call(client, endpoint, closing("P", previous, revision, "55", null), 200, true);
        var reset = call(client, history, null, 200, false);
        assertEquals(47, reset.at(historical + "stockEom").asInt());
        assertEquals(47, reset.at("/products/0/months/1/openingForCalculation").asInt());
        assertEquals(-2, reset.at(historical + "offset").asInt());
    }

    private static String closing(String pnk, YearMonth month, int revision, String expectedStock, Long quantity) {
        return """
                {"pnk":"%s","month":"%s","revision":%d,"expectedStock":%s,"quantity":%s}
                """.formatted(pnk, month, revision, expectedStock == null ? "null" : "\"" + expectedStock + "\"", quantity);
    }

    private static String sales(YearMonth month, int revision, String operation, String quantity) {
        return """
                {"pnk":"P","month":"%s","revision":%d,"operation":"%s","quantity":%s}
                """.formatted(month, revision, operation, quantity);
    }

    private static void verifyImportPlan(HttpClient client, String report, YearMonth month) throws Exception {
        var endpoint = report + "/planned-imports";
        var following = month.plusMonths(1);
        var range = report + "?from=" + month + "&to=" + following;
        var points = "/products/0/months/";
        var before = call(client, range, null, 200, false);
        int revision = before.at(points + "0/observationRevision").asInt();
        var nextClosing = before.at(points + "1/stockEom").decimalValue();
        call(client, endpoint, plan(month, revision, "12"), 403, false);
        call(client, endpoint, plan(month, revision, "-1"), 400, true);
        call(client, endpoint, plan(month, revision, "2.5"), 400, true);
        call(client, endpoint, plan(month, revision, "1").replace(",\"plannedImports\":1", ""), 400, true);
        call(client, endpoint, plan(month, revision, "12").replace("\"P\"", "\"missing\""), 404, true);

        assertEquals(revision + 1, call(client, endpoint, plan(month, revision, "12"), 200, true).get("revision").asInt());
        var after = call(client, range, null, 200, false);
        assertEquals(5, after.at(points + "0/sheetImports").asInt());
        assertEquals(12, after.at(points + "0/plannedImports").asInt());
        assertEquals(12, after.at(points + "0/imports").asInt());
        assertEquals("Ana", after.at(points + "0/plannedBy").asString());
        assertEquals(0, nextClosing.add(BigDecimal.valueOf(7)).compareTo(after.at(points + "1/stockEom").decimalValue()));
        assertEquals(before.at(points + "0/observedAt"), after.at(points + "0/observedAt"));
        call(client, report + "/sales-correction", sales(month, revision, "set", "4"), 409, true);
        call(client, report + "/sales-correction", sales(month, ++revision, "set", "4"), 200, true);
        call(client, endpoint, plan(month, revision, "0"), 409, true);
        call(client, endpoint, plan(month, ++revision, "0"), 200, true);
        var current = call(client, range, null, 200, false).at(points + "0");
        assertEquals(0, current.get("imports").asInt());
        assertEquals(4, current.get("fixedMonthlySales").asInt());
        assertEquals(10, current.get("observedSales").asInt());
        call(client, endpoint, plan(month, ++revision, "null"), 200, true);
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

    private static void verifyHistoricalImportPlan(HttpClient client, String report, YearMonth past, Statement sql)
            throws Exception {
        var endpoint = report + "/planned-imports";
        var range = report + "?from=" + past + "&to=" + past;
        var point = "/products/0/months/0/";
        int revision = call(client, range, null, 200, false).at(point + "observationRevision").asInt();
        var path = "'{products,0,months," + past + ",imports}'";
        sql.execute("UPDATE stock_category SET source=jsonb_set(source," + path + ",'504') WHERE vendor_group='S' AND sheet_id=9");
        call(client, endpoint, plan(past, revision, "500"), 403, false);
        call(client, endpoint, plan(past, revision++, "500"), 200, true);
        assertEquals(500, call(client, range, null, 200, false).at(point + "imports").asInt());
        call(client, endpoint, plan(past, revision - 1, "505"), 409, true);
        call(client, endpoint, plan(past, revision++, "null"), 200, true);
        assertEquals(504, call(client, range, null, 200, false).at(point + "imports").asInt());

        call(client, endpoint, plan(past, revision++, "0"), 200, true);
        sql.execute("UPDATE stock_category SET source=source #- " + path + " WHERE vendor_group='S' AND sheet_id=9");
        call(client, endpoint, plan(past, revision++, "2"), 200, true);
        call(client, endpoint, plan(past, revision++, "null"), 200, true);
        call(client, endpoint, plan(past, revision, "3"), 400, true);
    }

    private static void seedLegacyDossiers(Statement sql, YearMonth month) throws Exception {
        sql.execute("""
                INSERT INTO stock_category VALUES ('Z',21,'Legacy',1,
                    '{"firstMonth":"%s","lastMonth":"%s","startAfterDays":5,"delayDays":0,"marketUnits":{},
                      "products":[{"name":"Main","pnk":"ZA","months":{}},{"name":"Second","pnk":"ZB","months":{}},
                                  {"name":"New","pnk":"ZC","months":{}}]}');
                INSERT INTO stock_import(id, revision, vendor_group, fields) VALUES
                    (gen_random_uuid(),1,'Z','{"reference":"1"}'), (gen_random_uuid(),1,'Z','{"reference":"2"}'),
                    (gen_random_uuid(),1,'Z','{"reference":"3"}');
                INSERT INTO stock_import_line(import_id,position,model,pnk,quantity)
                    SELECT id,0,'Main','ZA',4 FROM stock_import WHERE vendor_group='Z' AND fields->>'reference' IN ('1','2');
                INSERT INTO stock_import_line(import_id,position,model,pnk,quantity)
                    SELECT id,1,'Main','ZA',1 FROM stock_import WHERE vendor_group='Z' AND fields->>'reference'='1';
                INSERT INTO stock_import_line(import_id,position,model,pnk,quantity)
                    SELECT id,2,'Second','ZB',6 FROM stock_import WHERE vendor_group='Z' AND fields->>'reference'='1';
                INSERT INTO stock_category_shipment(request_id,import_id,vendor_group,sheet_id,month,pnk,requested_quantity,created_by)
                    SELECT gen_random_uuid(),id,'Z',21,'%s','ZA',4,'Ana'
                    FROM stock_import WHERE vendor_group='Z' AND fields->>'reference' IN ('1','2')
                """.formatted(month, month, month.atDay(1)));
    }

    private static void verifyLegacyDossiers(HttpClient client, String base, YearMonth month) throws Exception {
        var report = base + "/Z/categories/21";
        var first = "/products/0/months/0";
        var second = "/products/1/months/0";
        var snapshot = call(client, report, null, 200, false);
        assertEquals(9, snapshot.at(first + "/imports").asInt());
        assertEquals(2, snapshot.at(first + "/shipments").size());
        assertEquals(6, snapshot.at(second + "/imports").asInt());
        var choices = call(client, report + "/shipments/options?pnk=ZC&month=" + month, null, 200, true);
        assertEquals(3, choices.size());
        for (var option : choices) {
            assertEquals(!option.get("reference").asString().equals("3"), option.get("createdToday").asBoolean());
        }
        var endpoint = report + "/shipments";
        var create = shipment(month, UUID.randomUUID(), 1).replace("\"P\"", "\"ZA\"");
        post(client, endpoint, create, 409, true);
        for (var shipment : snapshot.at(first + "/shipments")) {
            if (!shipment.get("title").asString().equals("1")) continue;
            post(client, endpoint + "/remove", removal("ZA", month, shipment.get("id").asString(),
                    shipment.get("revision").asLong()), 200, true);
        }
        var after = call(client, report, null, 200, false);
        assertEquals(4, after.at(first + "/imports").asInt());
        assertEquals(6, after.at(second + "/imports").asInt());
        post(client, endpoint, create, 409, true);
    }

    private static void verifyShipments(HttpClient client, String report, String base, YearMonth month) throws Exception {
        var endpoint = report + "/shipments";
        var register = base + "/S/imports";
        var firstAvailable = month.plusMonths(2);
        var range = report + "?from=" + firstAvailable + "&to=" + firstAvailable;
        var point = "/products/0/months/0";
        var secondPoint = "/products/1/months/0";
        var first = shipment(firstAvailable, UUID.randomUUID(), 350);
        post(client, endpoint, first, 403, false);
        post(client, endpoint, first.replace("\"P\"", "\"missing\""), 404, true);
        post(client, endpoint, shipment(month.minusMonths(1), UUID.randomUUID(), 1), 400, true);
        post(client, endpoint, shipment(firstAvailable, UUID.randomUUID(), 0), 400, true);
        // Both worksheet units in the current month and a manually entered plan in the next occupy the slot.
        post(client, endpoint, shipment(month, UUID.randomUUID(), 10), 409, true);
        post(client, endpoint, shipment(month.plusMonths(1), UUID.randomUUID(), 10), 409, true);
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
        post(client, endpoint, shipment(firstAvailable, UUID.randomUUID(), 50), 409, true);

        var path = register + "/" + id;
        var dossier = call(client, path, null, 200, false);
        assertEquals("incomplete", dossier.at("/calculation/workflow/state").asString());
        assertEquals(firstAvailable.toString(), dossier.get("plannedMonth").asString());
        assertEquals("P", dossier.at("/document/lines/0/pnk").asString());
        assertEquals("350", dossier.at("/document/lines/0/quantity").asString());
        assertFalse(dossier.at("/document/fields").has("arrivalDate"));
        assertTrue(call(client, base + "/K/imports", null, 200, false).isEmpty());
        var options = endpoint + "/options?pnk=P2&month=";
        var option = call(client, options + firstAvailable, null, 200, true).get(0);
        assertEquals(id, option.get("id").asString());
        assertTrue(option.get("createdToday").asBoolean());
        assertTrue(option.get("existingQuantity") == null || option.get("existingQuantity").isNull());
        assertTrue(call(client, options + month, null, 200, true).isEmpty());

        var attach = attach("P2", firstAvailable, id, option.get("revision").asLong(), "30");
        post(client, endpoint, attach, 200, true);
        post(client, endpoint, attach, 200, true);
        var before = call(client, range, null, 200, false);
        assertEquals(350, before.at(point + "/imports").asInt());
        assertEquals(30, before.at(secondPoint + "/imports").asInt());
        assertEquals(id, before.at(secondPoint + "/shipments/0/id").asString());
        assertEquals(1, call(client, register, null, 200, false).size());
        var doc = (ObjectNode) call(client, path, null, 200, true).get("document");
        assertEquals(2, doc.get("lines").size());
        // Editing in the register must be reflected in the report, and restoring must preserve line details.
        var line = (ObjectNode) doc.at("/lines/1");
        line.put("quantity", "28");
        line.put("unitUsd", "3.75");
        call(client, path, doc.toString(), 200, true);
        assertEquals(28, call(client, range, null, 200, false).at(secondPoint + "/imports").asInt());
        assertEquals(id, post(client, endpoint, first, 200, true).get("id").asString());

        var revision = call(client, path, null, 200, false).at("/document/revision").asLong();
        var remove = endpoint + "/remove";
        var removeProduct = removal("P2", firstAvailable, id, revision);
        post(client, remove, removeProduct, 403, false);
        post(client, remove, removal("P2", firstAvailable, id, revision - 1), 409, true);
        post(client, remove, removeProduct, 200, true);
        var after = call(client, range, null, 200, false);
        assertEquals(350, after.at(point + "/imports").asInt());
        assertEquals(0, after.at(secondPoint + "/imports").asInt());
        var history = register + "/deleted-products";
        var entry = call(client, history, null, 200, true).get(0);
        assertEquals("P2", entry.get("pnk").asString());
        assertEquals(id, entry.get("importId").asString());
        assertEquals(28, entry.get("quantity").asInt());
        assertEquals(firstAvailable.toString(), entry.get("month").asString());
        assertEquals(Instant.parse(entry.get("deletedAt").asString()).atZone(ZoneId.of("Europe/Bucharest"))
                .plusMonths(3).toInstant(), Instant.parse(entry.get("expiresAt").asString()));
        assertTrue(call(client, base + "/K/imports/deleted-products", null, 200, true).isEmpty());
        var restore = history + "/" + entry.get("id").asString() + "/restore";
        var replacement = shipment(firstAvailable, UUID.randomUUID(), 5).replace("\"P\"", "\"P2\"");
        var replacementDossier = post(client, endpoint, replacement, 200, true);
        var replacementId = replacementDossier.get("id").asString();
        assertTrue(post(client, restore, "{}", 409, true).get("error").asString()
                .contains(replacementDossier.get("reference").asString()));
        var replacementRevision = call(client, register + "/" + replacementId, null, 200, false)
                .at("/document/revision").asLong();
        post(client, remove, removal("P2", firstAvailable, replacementId, replacementRevision), 200, true);
        var deleted = call(client, register + "/deleted", null, 200, true).get(0);
        assertEquals(replacementId, deleted.get("id").asString());
        post(client, restore, "{}", 403, false);
        post(client, restore, "{}", 200, true);
        assertTrue(call(client, history, null, 200, true).isEmpty());
        var restored = call(client, path, null, 200, true).get("document");
        assertEquals(doc.get("lines"), restored.get("lines"));
        assertEquals(28, call(client, range, null, 200, false).at(secondPoint + "/imports").asInt());
        post(client, register + "/" + replacementId + "/restore", "{\"revision\":" + deleted.get("revision") + "}", 409, true);

        // A register-origin dossier with a priced line is adopted without duplicating its quantity.
        var existing = post(client, register, """
                {"revision":0,"fields":{"title":"Manual"},"lines":[{"model":"M2","pnk":"P2","quantity":"100","unitUsd":"2.32"}]}
                """, 201, true).get("document");
        var manualId = existing.get("id").asString();
        var later = firstAvailable.plusMonths(1);
        var choices = call(client, options + later, null, 200, true);
        assertEquals(1, choices.size());
        assertEquals(manualId, choices.at("/0/id").asString());
        assertEquals(100, choices.at("/0/existingQuantity").asInt());
        post(client, endpoint, attach("P2", later, manualId, existing.get("revision").asLong(), "null"), 200, true);
        var adopted = call(client, register + "/" + manualId, null, 200, false);
        assertEquals(existing.get("lines"), adopted.at("/document/lines"));
        assertEquals(later.toString(), adopted.get("plannedMonth").asString());
        assertEquals(100, call(client, report + "?from=" + later + "&to=" + later, null, 200, false)
                .at(secondPoint + "/imports").asInt());

        var accessories = base + "/S/categories/19";
        var choice = call(client, accessories + "/shipments/options?pnk=P4&month=" + later, null, 200, true).get(0);
        assertEquals(manualId, choice.get("id").asString());
        post(client, accessories + "/shipments", attach("P4", later, manualId, choice.get("revision").asLong(), "12"),
                200, true);
        assertEquals(12, call(client, accessories + "?from=" + later + "&to=" + later, null, 200, false)
                .at("/products/0/months/0/imports").asInt());
        assertEquals(100, call(client, report + "?from=" + later + "&to=" + later, null, 200, false)
                .at(secondPoint + "/imports").asInt());

        // Distinct requests racing for a previously empty slot cannot both create dossiers.
        var raceMonth = later.plusMonths(1);
        var one = client.sendAsync(HttpRequest.newBuilder(URI.create(endpoint)).header("Content-Type","application/json")
                .header("X-Test-Role","employee").POST(HttpRequest.BodyPublishers.ofString(shipment(raceMonth, UUID.randomUUID(), 7))).build(),
                HttpResponse.BodyHandlers.ofString());
        var two = client.sendAsync(HttpRequest.newBuilder(URI.create(endpoint)).header("Content-Type","application/json")
                .header("X-Test-Role","employee").POST(HttpRequest.BodyPublishers.ofString(shipment(raceMonth, UUID.randomUUID(), 9))).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(java.util.List.of(200,409), java.util.stream.Stream.of(one, two).map(f -> f.join().statusCode()).sorted().toList());
    }

    private static String attach(String pnk, YearMonth month, String id, long revision, String quantity) {
        return """
                {"pnk":"%s","month":"%s","importId":"%s","revision":%d,"quantity":%s,"requestId":"%s"}
                """.formatted(pnk, month, id, revision, quantity, UUID.randomUUID());
    }

    private static String removal(String pnk, YearMonth month, String id, long revision) {
        return """
                {"pnk":"%s","month":"%s","importId":"%s","revision":%d}
                """.formatted(pnk, month, id, revision);
    }

    private static String shipment(YearMonth month, UUID key, long quantity) {
        return """
                {"pnk":"P","month":"%s","quantity":%d,"requestId":"%s"}
                """.formatted(month, quantity, key);
    }

    private static void verifyHistoricalStockIsReadOnly(HttpClient client, String report, YearMonth previous,
                                                        YearMonth current) throws Exception {
        var range = report + "?from=" + previous + "&to=" + current;
        var before = call(client, range, null, 200, false);
        var saved = before.at("/products/0/months/0");
        assertEquals(50, saved.get("calculatedClosingStock").asInt());
        assertEquals(47, saved.get("stockEom").asInt());
        assertEquals("employee", saved.get("stockBasis").asString());
        assertEquals(-2, saved.get("offset").asInt());
        assertEquals("Ana", saved.get("offsetBy").asString());
        assertEquals(47, before.at("/products/0/months/1/openingStock").asInt());

        var stockChange = """
                {"pnk":"P","month":"%s","revision":1,"observedSales":null,"observedClosingStock":98}
                """.formatted(previous);
        var offsetChange = """
                {"pnk":"P","month":"%s","revision":1,"offsetOverride":15}
                """.formatted(previous);
        for (var edit : java.util.Map.of("/observations", stockChange, "/offset", offsetChange).entrySet()) {
            var request = HttpRequest.newBuilder(URI.create(report + edit.getKey()))
                    .header("Content-Type", "application/json").header("X-Test-Role", "employee")
                    .PUT(HttpRequest.BodyPublishers.ofString(edit.getValue())).build();
            assertEquals(404, client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode());
        }
        assertEquals(before, call(client, range, null, 200, false));
    }

    private static void addOrder(Statement sql, int row, int vendor, int order, int status,
                                 LocalDate date, int quantity) throws Exception {
        sql.execute("INSERT INTO emag_order VALUES (%d,%d,%d,%d,'%s',NULL,NULL)".formatted(row, vendor, order, status, date));
        sql.execute("INSERT INTO product_in_order VALUES (%d,'P',%d)".formatted(row, quantity));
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
