package ro.sellfluence.app;

import io.javalin.Javalin;
import io.javalin.rendering.template.JavalinJte;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ro.sellfluence.db.PassKey.Role;
import ro.sellfluence.db.PassKey.User;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ServerDeveloperDocsTest {
    @TempDir
    Path temp;

    private Path docs;
    private Javalin app;
    private HttpClient client;

    @BeforeEach
    void start() throws IOException {
        docs = Files.createDirectory(temp.resolve("doc"));
        Files.writeString(docs.resolve("Overview.md"), "# SupplierDB");
        Files.writeString(docs.resolve("Guide.md"), """
                # Å guide

                ## Section heading

                | Name | Value |
                | --- | --- |
                | Example | 42 |

                ```java
                int value = 42;
                ```

                A note.[^example]

                [^example]: Footnote content.

                [Overview](./Overview.md#supplierdb)
                [Section](#section-heading)
                [Source](../src/main/java/Example.java#L5)
                [External](https://example.com/help)
                [Unsafe](javascript:alert%281%29)

                <script>alert(1)</script>
                """);
        client = HttpClient.newHttpClient();
        app = Javalin.create(config -> {
            config.fileRenderer(new JavalinJte(Server.createJteEngine()));
            config.staticFiles.add("/static");
            config.routes.before(ctx -> {
                String role = ctx.header("X-Test-Role");
                if (role != null) {
                    ctx.sessionAttribute("user", new User("Test", Role.valueOf(role)));
                }
            });
            Server.configureDeveloperDocsRoutes(config.routes, new DeveloperDocs(docs));
            config.routes.get("/admin/{page}", ctx -> ctx.status(404));
        }).start(0);
    }

    @AfterEach
    void stop() {
        if (app != null) {
            app.stop();
        }
        if (client != null) {
            client.close();
        }
    }

    @Test
    void protectsTheIndexAndDirectDocumentLinks() throws Exception {
        for (String path : List.of("/admin/docs", "/admin/docs/Guide.md")) {
            for (Role role : new Role[]{null, Role.nobody, Role.user}) {
                var response = get(path, role);
                assertEquals(403, response.statusCode(), path + " role=" + role);
                assertPrivate(response);
                assertFalse(response.body().contains("Å guide"));
            }
        }
    }

    @Test
    void indexesAndRendersMarkdownWithSafeLinksAndNoSharedCache() throws Exception {
        var index = get("/admin/docs", Role.admin);
        assertEquals(200, index.statusCode());
        assertPrivate(index);
        String overview = "<a href=\"/admin/docs/Overview.md\">Overview</a>";
        String guide = "<a href=\"/admin/docs/Guide.md\">Å guide</a>";
        assertTrue(index.body().contains(overview));
        assertTrue(index.body().indexOf(guide) > index.body().indexOf(overview));

        var response = get("/admin/docs/Guide.md", Role.admin);
        assertEquals(200, response.statusCode());
        assertPrivate(response);
        assertTrue(response.headers().firstValue("Content-Type").orElseThrow().startsWith("text/html"));
        String html = response.body();
        for (String expected : List.of("<title>Å guide</title>", "<h1 id=\"å-guide\">Å guide</h1>",
                "<h2 id=\"section-heading\">Section heading</h2>", "<table>", "<td>42</td>",
                "<code class=\"language-java\">int value = 42;", "Footnote content.",
                "href=\"/admin/docs/Overview.md#supplierdb\"", "href=\"#section-heading\"",
                "href=\"https://github.com/ionOprita/supplierDB/blob/master/src/main/java/Example.java#L5\"",
                "href=\"https://example.com/help\"", "&lt;script&gt;alert(1)&lt;/script&gt;")) {
            assertTrue(html.contains(expected), expected);
        }
        assertFalse(html.contains("<h1 id=\"title\">"));
        assertFalse(html.contains("href=\"javascript:"));

        Files.writeString(docs.resolve("Guide.md"), "# Updated guide");
        assertTrue(get("/admin/docs/Guide.md", Role.admin).body().contains("Updated guide"));
    }

    @Test
    void keepsFilesOutsideTheViewerAndNestedFilesUnreachable() throws Exception {
        Files.writeString(temp.resolve("Private.md"), "outside the docs");
        Files.writeString(docs.resolve("Notes.txt"), "unsupported file");
        Files.writeString(Files.createDirectory(docs.resolve("nested")).resolve("Nested.md"), "nested doc");

        for (String path : List.of("/admin/docs/Missing.md", "/admin/docs/Notes.txt",
                "/admin/docs/nested/Nested.md", "/doc/Guide.md", "/Guide.md")) {
            assertEquals(404, get(path, Role.admin).statusCode(), path);
        }
        var traversal = get("/admin/docs/%2e%2e%2fPrivate.md", Role.admin);
        assertTrue(traversal.statusCode() == 400 || traversal.statusCode() == 404);
        assertFalse(traversal.body().contains("outside the docs"));
    }

    @Test
    void excludesSymbolicLinks() throws Exception {
        var target = Files.writeString(temp.resolve("Private.md"), "outside the docs");
        try {
            Files.createSymbolicLink(docs.resolve("Linked.md"), target);
        } catch (UnsupportedOperationException | IOException | SecurityException e) {
            Assumptions.abort("Symbolic links are unavailable: " + e.getMessage());
        }
        assertFalse(get("/admin/docs", Role.admin).body().contains("Linked.md"));
        assertEquals(404, get("/admin/docs/Linked.md", Role.admin).statusCode());
    }

    private HttpResponse<String> get(String path, Role role) throws IOException, InterruptedException {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + path))
                .timeout(Duration.ofSeconds(10));
        if (role != null) {
            request.header("X-Test-Role", role.name());
        }
        return client.send(request.GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private static void assertPrivate(HttpResponse<?> response) {
        assertEquals("no-store, private", response.headers().firstValue("Cache-Control").orElseThrow());
        assertEquals("nosniff", response.headers().firstValue("X-Content-Type-Options").orElseThrow());
    }
}
