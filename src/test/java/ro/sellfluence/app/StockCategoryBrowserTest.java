package ro.sellfluence.app;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.microsoft.playwright.Dialog;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.Route;
import gg.jte.output.StringOutput;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.net.URI;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;

@EnabledIfSystemProperty(named = "stockCategories.browser", matches = "true")
class StockCategoryBrowserTest {
    private static final String PAGE = "/private/stocuri-categorii";
    private static final String REPORT = "/app/stocuri/S/categories/738816649";
    private static final String CATEGORIES = """
            [{"group":"S","id":738816649,"title":"Trimmers","position":2}]
            """;

    @Test
    void browserDistinguishesDatabaseSalesForecastsAndEditableObservations() {
        var html = new StringOutput();
        Server.createJteEngine().render("stocuri-categorii.jte", Map.of(
                "userName","Ana","userRole","user","pageTitle","Categorii de stocuri"), html);
        var saved = new AtomicReference<JsonObject>();
        var conflict = new AtomicBoolean();
        try (var playwright = Playwright.create(); var browser = playwright.chromium().launch()) {
            var page = browser.newPage();
            page.setDefaultTimeout(5000);
            page.route("**/*", route -> {
                var path = URI.create(route.request().url()).getPath();
                var response = new Route.FulfillOptions();
                if (path.equals(PAGE)) {
                    route.fulfill(response.setContentType("text/html").setBody(html.toString()));
                } else if (path.startsWith("/js/") || path.startsWith("/img/") || path.endsWith(".css")) {
                    route.fulfill(response.setPath(Path.of("src/main/resources/static").resolve(path.substring(1))));
                } else if (path.equals("/app/stocuri/categories")) {
                    route.fulfill(response.setContentType("application/json").setBody(CATEGORIES));
                } else if (path.equals(REPORT + "/observations")) {
                    assertEquals("PUT", route.request().method());
                    if (conflict.getAndSet(false)) {
                        route.fulfill(response.setStatus(409).setContentType("application/json")
                                .setBody("{\"error\":\"Valoarea a fost modificată între timp.\"}"));
                    } else {
                        saved.set(JsonParser.parseString(route.request().postData()).getAsJsonObject());
                        route.fulfill(response.setContentType("application/json").setBody("{\"revision\":1}"));
                    }
                } else if (path.equals(REPORT)) {
                    route.fulfill(response.setContentType("application/json").setBody(report(saved.get())));
                } else {
                    route.fulfill(response.setStatus(404).setBody(""));
                }
            });
            page.navigate("http://stock.test" + PAGE);
            page.waitForURL("**/private/stocuri-categorii?group=S&category=738816649&month=2026-12");
            var row = page.locator("#scProducts tbody tr");
            assertThat(row.locator("td").nth(0)).hasText("3");
            assertThat(row.locator("td").nth(1)).containsText("30");
            assertThat(row).containsText("Plan din foaie (comparativ) · 125");
            page.getByLabel("Valori reale pentru Trimmer").click();
            assertThat(page.locator("#scCountedStock")).isDisabled();
            var measured = page.locator("#scObservedSales");
            measured.fill("0");
            page.locator("#scSaveObservation").click();
            assertThat(row.locator("td").nth(0)).containsText("Verificat la 3 decembrie · 0");
            assertEquals("PNK1", saved.get().get("pnk").getAsString());
            assertEquals("2026-12", saved.get().get("month").getAsString());
            assertEquals(0, saved.get().get("revision").getAsInt());
            assertEquals(0, saved.get().get("observedSales").getAsInt());
            page.getByLabel("Valori reale pentru Trimmer").click();
            conflict.set(true);
            measured.fill("4");
            page.locator("#scSaveObservation").click();
            assertThat(page.locator("#scObservationMessage")).containsText("modificată între timp");
            assertThat(measured).hasValue("4");
            assertThat(page.locator("#scSaveObservation")).isDisabled();
            page.locator("#scReloadObservation").click();
            page.getByLabel("Valori reale pentru Trimmer").click();
            assertThat(measured).hasValue("0");
            page.onDialog(Dialog::accept);
            page.locator("#scClearObservation").click();
            assertThat(row.locator("td").nth(0)).hasText("3");
            assertEquals(1, saved.get().get("revision").getAsInt());
            assertEquals(true, saved.get().get("observedSales").isJsonNull());
            assertEquals(true, saved.get().get("observedClosingStock").isJsonNull());
            page.getByLabel("Luna precedentă").click();
            assertThat(row.locator("td").nth(1)).containsText("Comenzi finalizate");
            page.getByLabel("Valori reale pentru Trimmer").click();
            assertThat(page.locator("#scCountedStock")).isEnabled();
            page.locator("#scCancelObservation").click();
            page.getByLabel("Luna următoare").click();
            page.getByLabel("Luna următoare").click();
            assertThat(page.locator("#scHeading")).hasText("Trimmers · ianuarie 2027");
            assertThat(page.getByLabel("Valori reale pentru Trimmer")).hasCount(0);
            assertThat(row.locator("td").nth(0)).hasText("—");
            page.setViewportSize(390, 844);
            assertEquals(true, page.evaluate("document.documentElement.scrollWidth <= window.innerWidth"));
        }
    }

    private static String report(JsonObject saved) {
        var measurement = saved == null ? "null" : saved.get("observedSales").toString();
        return """
                {"group":"S","id":738816649,"title":"Trimmers","firstMonth":"2026-11","lastMonth":"2027-01",
                "from":"2026-11","to":"2027-01","asOf":"2026-12-03","coverageStart":"2026-01-01",
                "months":[{"month":"2026-11","marketUnits":100},{"month":"2026-12","marketUnits":102},
                          {"month":"2027-01","marketUnits":105}],
                "products":[{"name":"Trimmer","company":"Sellfusion","pnk":"PNK1","withdrawn":false,"months":[
                    {"month":"2026-11","salesBasis":"finalized","actualSales":27,"observationRevision":0},
                    {"month":"2026-12","salesBasis":"market_trend","actualSales":3,"projectedSales":30,"manualSales":125,
                     "observedSales":%s,"observationSalesDate":"2026-12-03","observationRevision":%d,
                     "imports":4,"withdrawals":0,"offset":0,"stockEom":105,"stockBasis":"estimated"},
                    {"month":"2027-01","salesBasis":"unavailable","actualSales":null,"projectedSales":null}
                ]}]}
                """.formatted(measurement, saved == null ? 0 : saved.get("revision").getAsInt() + 1);
    }
}
