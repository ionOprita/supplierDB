package ro.sellfluence.app;

import ch.claudio.db.DB;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.javalin.Javalin;
import org.junit.jupiter.api.Test;
import ro.sellfluence.db.StockImportTable;
import ro.sellfluence.db.PassKey;
import ro.sellfluence.db.versions.EmagMirrorDBVersion55;
import ro.sellfluence.db.versions.EmagMirrorDBVersion56;
import ro.sellfluence.db.versions.EmagMirrorDBVersion57;
import ro.sellfluence.db.versions.EmagMirrorDBVersion59;
import ro.sellfluence.db.versions.EmagMirrorDBVersion62;
import ro.sellfluence.db.versions.EmagMirrorDBVersion63;
import ro.sellfluence.db.versions.EmagMirrorDBVersion67;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.DriverManager;
import java.util.Properties;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class StockImportRoutesIntegrationTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Test
    void employeeCanPreviewSaveEditAndSwitchGroupsWithoutLosingPrecision() throws Exception {
        String url = System.getenv("ADS_TEST_DB_URL");
        assumeTrue(url != null && !url.isBlank(), "Requires a disposable PostgreSQL database");
        var credentials = new Properties();
        for (String key : new String[]{"user", "password"}) {
            var value = System.getenv("ADS_TEST_DB_" + key.toUpperCase(java.util.Locale.ROOT));
            if (value != null) credentials.setProperty(key, value);
        }
        var schema = "stock_routes_" + UUID.randomUUID().toString().replace("-", "");
        try (var db = DriverManager.getConnection(url, credentials); var sql = db.createStatement()) {
            sql.execute("CREATE SCHEMA " + schema);
            try {
                db.setSchema(schema);
                sql.execute("""
                        CREATE TABLE vendor(id UUID PRIMARY KEY, vendor_group TEXT, company_name TEXT);
                        INSERT INTO vendor VALUES (gen_random_uuid(), 'S', 'Company S'), (gen_random_uuid(), 'K', 'Company K');
                        CREATE TABLE product(product_code TEXT PRIMARY KEY, name TEXT, model TEXT, emag_pnk TEXT, import_tax NUMERIC, vendor UUID);
                        INSERT INTO product SELECT 'SKU-' || vendor_group, 'Sample', 'Standard', 'PNK-' || vendor_group, 0.022, id FROM vendor;
                        """);
                for (String transport : new String[]{"air", "rail", "sea", "truck"}) {
                    String prefix = transport + "_transport_";
                    sql.execute("ALTER TABLE product ADD COLUMN " + prefix + "pcs_per_carton NUMERIC, ADD COLUMN "
                            + prefix + "kg_per_carton NUMERIC, ADD COLUMN " + prefix + "volume_m3_per_carton NUMERIC");
                }
                EmagMirrorDBVersion55.version55(db);
                EmagMirrorDBVersion56.version56(db);
                EmagMirrorDBVersion57.version57(db);
                EmagMirrorDBVersion59.version59(db);
                EmagMirrorDBVersion62.version62(db);
                EmagMirrorDBVersion63.version63(db);
                EmagMirrorDBVersion67.version67(db);
                var config = new HikariConfig();
                config.setJdbcUrl(url);
                config.setDataSourceProperties(credentials);
                config.setSchema(schema);
                config.setMaximumPoolSize(2);
                try (var pool = new HikariDataSource(config);
                     var http = HttpClient.newHttpClient()) {
                    var app = Javalin.create(cfg -> {
                        cfg.routes.before(ctx -> {
                            if ("employee".equals(ctx.header("X-Test-Principal")))
                                ctx.sessionAttribute("user", new PassKey.User("Ana", PassKey.Role.user));
                        });
                        StockImportRoutes.register(cfg.routes, new StockImportTable(new DB(pool)));
                    })
                            .start("127.0.0.1", 0);
                    try {
                        checkRegister(http, "http://127.0.0.1:" + app.port() + "/app/stocuri");
                    } finally {
                        app.stop();
                    }
                }
            } finally {
                sql.execute("DROP SCHEMA " + schema + " CASCADE");
            }
        }
    }

    private static void checkRegister(HttpClient client, String base) throws Exception {
        String input = """
                {"id":null,"revision":0,"fields":{"reference":"49A","sellingCompany":"Company S"},
                 "lines":[{"model":"Manual sample","quantity":"2","unitUsd":"11.957900000000000001"}]}
                """;
        assertEquals(2, JSON.readTree(call(client, base + "/groups", "GET", null, 200)).size());
        String catalog = base + "/S/products";
        var found = JSON.readTree(call(client, catalog + "?q=pnk-s", "GET", null, 200));
        assertEquals("SKU-S", found.get(0).get("productCode").asString());
        assertTrue(JSON.readTree(call(client, catalog + "?q=sku-k", "GET", null, 200)).isEmpty());
        String imports = base + "/S/imports";
        call(client, imports, "POST", "{", 400);
        call(client, imports, "POST", input.replace("\"model\":", "\"productCode\":\"SKU-K\",\"model\":"), 400);
        var preview = JSON.readTree(call(client, base + "/S/calculate", "POST", input, 200));
        assertEquals("23.915800000000000002", preview.get("totals").get("purchaseUsd").asString());
        assertTrue(JSON.readTree(call(client, imports, "GET", null, 200)).isEmpty());

        var first = JSON.readTree(call(client, imports, "POST", input, 201)).get("document");
        String id = first.get("id").asString();
        String record = imports + "/" + id;
        var loaded = JSON.readTree(call(client, record, "GET", null, 200)).get("document");
        assertEquals("11.957900000000000001", loaded.get("lines").get(0).get("unitUsd").asString());
        assertEquals(first, loaded);
        assertEquals(1, JSON.readTree(call(client, imports + "?q=49a", "GET", null, 200)).size());
        assertTrue(JSON.readTree(call(client, base + "/K/imports", "GET", null, 200)).isEmpty());
        call(client, base + "/K/imports/" + id, "GET", null, 404);
        call(client, base + "/K/imports/" + id, "PUT", loaded.toString(), 404);
        call(client, base + "/K/calculate", "POST", loaded.toString(), 404);

        var edited = loaded.toString().replace("Manual sample", "Updated sample");
        call(client, imports, "POST", edited, 400);
        call(client, record, "PUT", edited, 200);
        call(client, record, "PUT", loaded.toString(), 409);
        assertTrue(call(client, record, "GET", null, 200).contains("Updated sample"));
        var transition = record + "/finalize";
        call(client, transition, "POST", "{\"revision\":2}", 403, false);
        call(client, transition, "POST", "{\"revision\":2,\"employee\":\"intrus\"}", 400);
        call(client, transition, "POST", "{\"revision\":2}", 400);
        String complete = """
                {"id":"%s","revision":2,
                 "fields":{"reference":"49A","sellingCompany":"Company S","orderDate":"2026-04-02","status":"Livrat",
                           "arrivalDate":"2026-04-12","nir":"12","purchaseRate":"5","freightRon":"0","vatRate":"0.21"},
                 "lines":[{"model":"Standard","quantity":"1","unitUsd":"2","dutyRate":"0"}]}
                """.formatted(id);
        var ready = JSON.readTree(call(client, record, "PUT", complete, 200));
        assertEquals("ready", ready.at("/calculation/workflow/state").asString());
        var closed = JSON.readTree(call(client, transition, "POST", "{\"revision\":3}", 200));
        assertEquals("Ana", closed.at("/calculation/workflow/finalizedBy").asString());
        assertEquals("finalized", closed.at("/calculation/workflow/state").asString());
        call(client, record, "PUT", closed.get("document").toString(), 409);
        call(client, record+"/reopen", "POST", "{\"revision\":3}", 409);
        var reopened = JSON.readTree(call(client, record+"/reopen", "POST", "{\"revision\":4}", 200));
        assertEquals("ready", reopened.at("/calculation/workflow/state").asString());

        String pilot = """
                {"fields":{"reference":"Pilot","tracking":"001234567890","carrier":"FedEx","trackingPilot":"true"}}
                """;
        call(client, imports, "POST", pilot.replace("001234567890", "HBL 12345"), 400);
        call(client, base + "/S/calculate", "POST", pilot, 200);
        var tracked = JSON.readTree(call(client, imports, "POST", pilot, 201));
        assertEquals("17TRACK", tracked.at("/tracking/provider").asString());
        assertEquals("001234567890", tracked.at("/tracking/number").asString());
        assertEquals("AWB", tracked.at("/tracking/kind").asString());
        assertEquals(1, JSON.readTree(call(client, imports + "?q=001234567890", "GET", null, 200)).size());
        String pilotPath = imports + "/" + tracked.at("/document/id").asString();
        assertEquals(tracked.get("tracking"), JSON.readTree(call(client, imports + "?q=Pilot", "GET", null, 200))
                .get(0).get("tracking"));
        var savedAgain = JSON.readTree(call(client, pilotPath, "PUT", tracked.get("document").toString(), 200));
        assertEquals(tracked.get("tracking"), savedAgain.get("tracking"));
        var removed = JSON.readTree(call(client, pilotPath, "PUT", savedAgain.get("document").toString()
                .replace("\"trackingPilot\":\"true\"", "\"trackingPilot\":\"false\""), 200));
        assertTrue(removed.path("tracking").isNull());
        verifyNumbering(client,imports);
    }

    private static void verifyNumbering(HttpClient client, String imports) throws Exception {
        var next = imports + "/next-reference";
        call(client, imports, "POST", "{\"fields\":{\"reference\":\"49B\"}}", 201);
        assertEquals("50", JSON.readTree(call(client,next,"GET",null,200)).get("reference").asString());
        String create = "{\"fields\":{\"title\":\"Transport\"}}";
        var firstKey = UUID.randomUUID().toString();
        var request = newRequest(imports,create,firstKey);
        var other = newRequest(imports,create,UUID.randomUUID().toString());
        var first = client.sendAsync(request,HttpResponse.BodyHandlers.ofString());
        var replay = client.sendAsync(request,HttpResponse.BodyHandlers.ofString());
        var another = client.sendAsync(other,HttpResponse.BodyHandlers.ofString());
        var one = first.join();
        var two = another.join();
        assertEquals(201,one.statusCode(),one::body);
        assertEquals(201,two.statusCode(),two::body);
        assertEquals(201,replay.join().statusCode(),replay.join()::body);
        var doc = JSON.readTree(one.body()).get("document");
        assertEquals(doc,JSON.readTree(replay.join().body()).get("document"));
        var doc2 = JSON.readTree(two.body()).get("document");
        assertEquals(java.util.Set.of("50","51"),java.util.Set.of(doc.at("/fields/reference").asString(),
                doc2.at("/fields/reference").asString()));
        assertEquals("52", JSON.readTree(call(client,next,"GET",null,200)).get("reference").asString());

        var latest = doc.at("/fields/reference").asString().equals("51") ? doc : doc2;
        String edit = latest.toString().replace("\"reference\":\"51\"", "\"reference\":\"49C\"");
        call(client,imports + "/" + latest.get("id").asString(),"PUT",edit,200);
        // 50 still exists, so the allocator skips it. A preview never consumes 51.
        assertEquals("51", JSON.readTree(call(client,next,"GET",null,200)).get("reference").asString());
        var mismatched = newRequest(imports,create.replace("Transport","Alt dosar"),firstKey);
        assertEquals(409,client.send(mismatched,HttpResponse.BodyHandlers.ofString()).statusCode());
    }

    private static HttpRequest newRequest(String imports,String body,String key) {
        return HttpRequest.newBuilder(URI.create(imports)).header("Content-Type","application/json")
                .header("X-Test-Principal","employee").header("Idempotency-Key",key)
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
    }

    private static String call(HttpClient client, String url, String method, String body, int expected) throws Exception {
        return call(client,url,method,body,expected,true);
    }

    private static String call(HttpClient client, String url, String method, String body, int expected, boolean authenticated)
            throws Exception {
        var builder = HttpRequest.newBuilder(URI.create(url)).header("Content-Type", "application/json");
        if (authenticated) builder.header("X-Test-Principal", "employee");
        var request = builder
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        var response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(expected, response.statusCode(), response::body);
        assertEquals("no-store", response.headers().firstValue("Cache-Control").orElseThrow());
        return response.body();
    }
}
