package ro.sellfluence.app;

import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.Route;
import gg.jte.output.StringOutput;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.net.URI;
import java.nio.file.Path;
import java.util.Map;

import static com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;

@EnabledIfSystemProperty(named = "systemUsage.browser", matches = "true")
class SystemUsageBrowserTest {
    private static final String PAGE = "/admin/usage";
    private static final String HISTORY = PAGE + "/history";
    private static final String LATEST = """
            "latest": {
              "ramUsedRatio": {"sampledAt": "2026-11-01T10:00:00Z", "value": 0},
              "diskUsedRatio": {"sampledAt": "2026-11-01T12:00:00Z", "value": 0.8418}
            }
            """;

    @Test
    void rendersActualZeroesAndGapsAndKeepsLatestReadingsOnRangeChanges() {
        var html = new StringOutput();
        Server.createJteEngine().render("usage.jte", Map.of(
                "userName", "Ana", "userRole", "admin", "pageTitle", "Usage"), html);

        try (var playwright = Playwright.create(); var browser = playwright.chromium().launch()) {
            var page = browser.newPage();
            page.setDefaultTimeout(5000);
            page.route("**/*", route -> respond(route, html.toString()));
            page.navigate("http://usage.test" + PAGE);

            var status = page.locator("#usageStatus");
            var range = page.locator("#usageRange");
            assertThat(status).hasAttribute("data-state", "ready");
            assertThat(range).hasValue("7d");
            var zero = page.locator("#usageLatest tr").filter(new Locator.FilterOptions()
                    .setHasText("RAM used"));
            assertThat(zero.locator("td").first()).hasText("0%");
            assertThat(zero.locator("time")).hasAttribute("datetime", "2026-11-01T10:00:00Z");
            assertThat(zero.locator("time")).containsText("12:00:00");
            assertThat(page.locator("#usageLatest").getByText("84.18%")).isVisible();
            assertThat(page.locator("#usageLatest").getByText("Unavailable").first()).isVisible();
            assertEquals(4, page.locator("#usageCharts canvas").count());
            assertEquals("[0,null,null]", page.evalOnSelector("#usageRatios",
                    "canvas => JSON.stringify(Chart.getChart(canvas).data.datasets[0].data.map(point => point.y))"));

            page.waitForResponse(response -> response.url().endsWith(HISTORY + "?range=24h"),
                    () -> range.selectOption("24h"));
            assertThat(status).hasAttribute("data-state", "empty");
            assertThat(status).hasText("No usage samples in this range.");
            assertThat(page.locator("#usageCharts")).isHidden();
            assertThat(zero.locator("td").first()).hasText("0%");

            page.waitForResponse(response -> response.url().endsWith(HISTORY + "?range=30d"),
                    () -> range.selectOption("30d"));
            assertThat(status).hasAttribute("data-state", "error");
            assertThat(page.locator("#usageCharts")).isHidden();
        }
    }

    private static void respond(Route route, String html) {
        var uri = URI.create(route.request().url());
        var path = uri.getPath();
        var response = new Route.FulfillOptions();
        if (path.equals(PAGE)) {
            route.fulfill(response.setContentType("text/html").setBody(html));
        } else if (path.equals(HISTORY)) {
            var query = uri.getQuery();
            String body = switch (query) {
                case "range=7d" -> """
                        {
                          "from": "2026-10-26T13:00:00Z", "to": "2026-11-02T13:00:00Z",
                          "samples": [
                            {"sampledAt": "2026-11-01T10:00:00Z", "load1": 0.4, "ramUsedRatio": 0},
                            {"sampledAt": "2026-11-01T12:00:00Z", "load1": 0.8, "diskUsedRatio": 0.8418}
                          ],
                          %s
                        }
                        """.formatted(LATEST);
                case "range=24h" -> """
                        {
                          "from": "2026-11-01T13:00:00Z", "to": "2026-11-02T13:00:00Z",
                          "samples": [],
                          %s
                        }
                        """.formatted(LATEST);
                default -> null;
            };
            if (body == null) {
                route.fulfill(response.setStatus(500).setBody(""));
            } else {
                route.fulfill(response.setContentType("application/json").setBody(body));
            }
        } else if (path.startsWith("/js/") || path.startsWith("/img/") || path.endsWith(".css")) {
            route.fulfill(response.setPath(Path.of("src/main/resources/static").resolve(path.substring(1))));
        } else {
            route.fulfill(response.setStatus(404).setBody(""));
        }
    }
}
