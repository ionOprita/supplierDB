package ro.sellfluence.app;

import io.javalin.Javalin;
import org.junit.jupiter.api.Test;
import ro.sellfluence.db.PassKey.Role;
import ro.sellfluence.db.PassKey.User;

import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ServerAdminStopTest {
    @Test
    void bothStopActionsRequireAnAdministratorAndAValidPasskeyRequestId() throws Exception {
        var app = Javalin.create(config -> {
            Server.configureAdminStopRoutes(config.routes, null, null, null);
            config.routes.post("/test/session/{role}", ctx -> {
                ctx.sessionAttribute("user", new User("test-user", Role.valueOf(ctx.pathParam("role"))));
                ctx.status(204);
            });
        }).start(0);
        var base = URI.create("http://127.0.0.1:" + app.port());
        var actions = List.of("/admin/server-stop", "/admin/tasks/stop-all");
        try (var client = HttpClient.newBuilder().cookieHandler(new CookieManager()).build()) {
            for (var action : actions) {
                assertEquals(403, post(client, base, action + "/options").statusCode());
                assertEquals(403, post(client, base, action + "/verify").statusCode());
            }

            assertEquals(204, post(client, base, "/test/session/user").statusCode());
            for (var action : actions) {
                assertEquals(403, post(client, base, action + "/options").statusCode());
                assertEquals(403, post(client, base, action + "/verify").statusCode());
            }

            assertEquals(204, post(client, base, "/test/session/admin").statusCode());
            for (var action : actions) {
                var result = post(client, base, action + "/verify?requestId=invalid");
                assertEquals(400, result.statusCode());
                assertEquals("Invalid passkey request id.", result.body());
            }
        } finally {
            app.stop();
        }
    }

    private static HttpResponse<String> post(HttpClient client, URI base, String path) throws Exception {
        return client.send(HttpRequest.newBuilder(base.resolve(path))
                .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
    }
}
