package ro.sellfluence.app;

import io.javalin.Javalin;
import io.javalin.rendering.template.JavalinJte;
import org.junit.jupiter.api.Test;
import ro.sellfluence.db.PassKey.Role;
import ro.sellfluence.db.PassKey.User;
import ro.sellfluence.db.SystemUsage;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ServerUsageTest {
    private static final String PAGE = "/admin/usage";
    private static final String HISTORY = PAGE + "/history";
    private static final Instant NOW = Instant.parse("2026-10-25T04:00:00Z");

    @Test
    void pageAndHistoryRequireAnAdmin() throws Exception {
        var app = app((from, to) -> {
            throw new AssertionError("Unauthorized requests must not read usage");
        });
        try (var client = HttpClient.newHttpClient()) {
            for (var route : List.of(PAGE, HISTORY)) {
                for (var role : new Role[]{null, Role.nobody, Role.user}) {
                    var response = get(client, app, route, role);
                    assertEquals(403, response.statusCode());
                    assertPrivateHeaders(response);
                    assertFalse(response.body().contains("usageDashboard"));
                }
            }
            var response = get(client, app, PAGE, Role.admin);
            assertEquals(200, response.statusCode());
            assertPrivateHeaders(response);
            assertTrue(response.body().contains("href=\"/admin/usage\">Usage</a>"));
            for (var range : List.of("24h", "7d", "30d")) {
                assertTrue(response.body().contains("value=\"" + range + "\""));
            }
            assertTrue(response.body().contains("value=\"7d\" selected"));
        } finally {
            app.stop();
        }
    }

    @Test
    void readsRollingPresetsAndReturnsLatestSeparatelyFromSamples() throws Exception {
        var calls = new ArrayList<Range>();
        var latestAt = NOW.minus(Duration.ofDays(60));
        var app = app((from, to) -> {
            calls.add(new Range(from, to));
            return new SystemUsage.Report(Map.of("ramUsedRatio", new SystemUsage.Reading(latestAt, 0)), List.of());
        });
        try (var client = HttpClient.newHttpClient()) {
            var mapper = JsonMapper.builder().build();
            for (var query : List.of("", "?range=24h", "?range=7d", "?range=30d")) {
                var response = get(client, app, HISTORY + query, Role.admin);
                assertEquals(200, response.statusCode());
                assertPrivateHeaders(response);
                var json = mapper.readTree(response.body());
                var call = calls.getLast();
                assertEquals(call.from().toString(), json.get("from").asString());
                assertEquals(call.to().toString(), json.get("to").asString());
                assertEquals(latestAt.toString(), json.get("latest").get("ramUsedRatio").get("sampledAt").asString());
                assertEquals(0, json.get("latest").get("ramUsedRatio").get("value").asInt());
                assertEquals(0, json.get("samples").size());
            }
            for (var query : List.of("?range=", "?range=15d", "?range=1h")) {
                assertEquals(400, get(client, app, HISTORY + query, Role.admin).statusCode());
            }
            assertEquals(List.of(range(7), range(1), range(7), range(30)), calls);
        } finally {
            app.stop();
        }
    }

    @Test
    void keepsDatabaseErrorsInTheServerLog() throws Exception {
        var app = app((from, to) -> {
            throw new SQLException("private database detail");
        });
        try (var client = HttpClient.newHttpClient()) {
            var response = get(client, app, HISTORY, Role.admin);
            assertEquals(500, response.statusCode());
            assertPrivateHeaders(response);
            assertTrue(response.body().contains("Could not load usage history."));
            assertFalse(response.body().contains("private database detail"));
        } finally {
            app.stop();
        }
    }

    private static Range range(int days) {
        return new Range(NOW.minus(Duration.ofDays(days)), NOW);
    }

    private record Range(Instant from, Instant to) {
    }

    private static Javalin app(Server.SystemUsageReader usage) {
        return Javalin.create(config -> {
            config.fileRenderer(new JavalinJte(Server.createJteEngine()));
            config.routes.before(ctx -> {
                var role = ctx.header("X-Test-Role");
                if (role != null) ctx.sessionAttribute("user", new User("Tester", Role.valueOf(role)));
            });
            Server.configureSystemUsageRoutes(config.routes, usage, Clock.fixed(NOW, ZoneOffset.UTC));
        }).start(0);
    }

    private static HttpResponse<String> get(HttpClient client, Javalin app, String path, Role role) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + path))
                .timeout(Duration.ofSeconds(10));
        if (role != null) request.header("X-Test-Role", role.name());
        return client.send(request.GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private static void assertPrivateHeaders(HttpResponse<?> response) {
        assertEquals("no-store, private", response.headers().firstValue("Cache-Control").orElseThrow());
        assertEquals("nosniff", response.headers().firstValue("X-Content-Type-Options").orElseThrow());
    }
}
