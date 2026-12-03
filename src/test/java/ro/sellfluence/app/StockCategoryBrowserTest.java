package ro.sellfluence.app;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.microsoft.playwright.Dialog;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.Route;
import gg.jte.output.StringOutput;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.net.URI;
import java.nio.file.Path;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
        var planned = new AtomicReference<JsonObject>();
        var conflict = new AtomicBoolean();
        try (var playwright = Playwright.create(); var browser = playwright.chromium().launch()) {
            var page = browser.newPage();
            page.setDefaultTimeout(5000);
            page.route("**/*", route -> {
                var uri = URI.create(route.request().url());
                var path = uri.getPath();
                var response = new Route.FulfillOptions();
                if (route.request().method().equals("PUT") && conflict.getAndSet(false)) {
                    route.fulfill(response.setStatus(409).setContentType("application/json")
                            .setBody("{\"error\":\"Valoarea a fost modificată între timp.\"}"));
                    return;
                }
                if (path.equals(PAGE)) {
                    route.fulfill(response.setContentType("text/html").setBody(html.toString()));
                } else if (path.startsWith("/js/") || path.startsWith("/img/") || path.endsWith(".css")) {
                    route.fulfill(response.setPath(Path.of("src/main/resources/static").resolve(path.substring(1))));
                } else if (path.equals("/app/stocuri/categories")) {
                    route.fulfill(response.setContentType("application/json").setBody(CATEGORIES));
                } else if (path.equals(REPORT + "/observations")) {
                    assertEquals("PUT", route.request().method());
                    saved.set(JsonParser.parseString(route.request().postData()).getAsJsonObject());
                    long revision = saved.get().get("revision").getAsLong() + 1;
                    route.fulfill(response.setContentType("application/json").setBody("{\"revision\":" + revision + "}"));
                } else if (path.equals(REPORT + "/planned-imports")) {
                    assertEquals("PUT", route.request().method());
                    var payload = JsonParser.parseString(route.request().postData()).getAsJsonObject();
                    var previous = planned.get();
                    long revision = previous == null ? 0 : previous.get("revision").getAsLong() + 1;
                    assertEquals(revision, payload.get("revision").getAsLong());
                    planned.set(payload);
                    route.fulfill(response.setContentType("application/json").setBody("{\"revision\":" + (revision + 1) + "}"));
                } else if (path.equals(REPORT)) {
                    route.fulfill(response.setContentType("application/json").setBody(report(uri, saved.get(), planned.get())));
                } else {
                    route.fulfill(response.setStatus(404).setBody(""));
                }
            });
            page.navigate("http://stock.test" + PAGE);
            page.waitForURL("**/private/stocuri-categorii?group=S&category=738816649&month=2026-12");
            assertThat(page.locator("#scView")).hasValue("summary");
            assertThat(cell(page, "PNK1", "2027-06", "stockEom")).isVisible();
            var incoming = cell(page, "PNK1", "2027-05", "stockEom");
            assertThat(incoming).hasAttribute("data-import", "true");
            assertThat(incoming).containsText("Import +50");
            assertThat(page.locator("th[scope='colgroup'][data-month]")).hasCount(7);
            var arrivalMonth = page.locator("th[scope='colgroup'][data-month='2027-05']");
            assertThat(arrivalMonth).containsText("Import");
            assertEquals(true, arrivalMonth.evaluate("""
                    header => {
                      const [red, green, blue] = getComputedStyle(header).color.match(/[0-9.]+/g).map(Number);
                      return red > green && red > blue;
                    }
                    """));
            assertNull(cell(page, "PNK2", "2027-05", "stockEom").getAttribute("data-import"));
            assertThat(cell(page, "PNK1", "2027-02", "stockEom")).hasAttribute("data-stock-state", "depleted");
            assertThat(cell(page, "PNK1", "2027-03", "stockEom")).hasAttribute("data-stock-state", "deficit");
            assertThat(cell(page, "PNK1", "2027-04", "stockEom")).hasAttribute("data-stock-state", "unknown");
            assertThat(cell(page, "PNK2", "2027-02", "stockEom")).hasAttribute("data-stock-state", "available");
            assertThat(edit(page, "PNK1", "2027-01")).hasCount(0);

            page.locator("#scView").selectOption("sheet");
            var receipt = cell(page, "PNK1", "2027-05", "imports");
            assertThat(receipt).containsText("50");
            assertThat(receipt).hasAttribute("data-import", "true");
            var importButton = receipt.locator(".sc-edit-import");
            importButton.click();
            assertThat(page.locator("#scImportQty")).hasValue("50");
            page.locator("#scImportQty").fill("0");
            page.locator("#scImportSave").click();
            assertThat(incoming).hasAttribute("data-stock-state", "deficit");
            assertEquals("PNK1", planned.get().get("pnk").getAsString());
            assertEquals("2027-05", planned.get().get("month").getAsString());
            assertEquals(0, planned.get().get("plannedImports").getAsInt());
            assertNull(receipt.getAttribute("data-import"));
            assertThat(cell(page, "PNK1", "2027-06", "stockEom")).hasAttribute("data-stock-state", "deficit");
            assertThat(cell(page, "PNK2", "2027-05", "stockEom")).hasAttribute("data-stock-state", "available");
            importButton.click();
            assertThat(page.locator("#scImportQty")).hasValue("0");
            conflict.set(true);
            page.locator("#scImportQty").fill("28");
            page.locator("#scImportSave").click();
            assertThat(page.locator("#scImportMessage")).containsText("modificată între timp");
            assertThat(page.locator("#scImportQty")).hasValue("28");
            assertThat(page.locator("#scImportSave")).isDisabled();
            page.locator("#scImportReload").click();
            importButton.click();
            assertThat(page.locator("#scImportQty")).hasValue("0");
            page.onDialog(Dialog::accept);
            page.locator("#scImportReset").click();
            assertThat(receipt).hasAttribute("data-import", "true");
            assertTrue(planned.get().get("plannedImports").isJsonNull());
            assertThat(cell(page, "PNK1", "2027-06", "stockEom")).hasAttribute("data-stock-state", "available");
            var sales = cell(page, "PNK1", "2026-12", "usedSales");
            assertThat(sales.locator("strong")).hasText("30");
            assertThat(sales).containsText("Finalizate · 3");
            assertThat(sales).containsText("Plan din foaie (comparativ) · 125");
            page.locator("#scPrevious").click();
            assertThat(page.locator("#scMonth")).hasValue("2026-11");
            assertThat(edit(page, "PNK1", "2026-11")).isVisible();
            edit(page, "PNK1", "2026-11").click();
            assertThat(page.locator("#scCountedStock")).isEnabled();
            page.locator("#scCancelObservation").click();

            // Edit December while the grid begins in November so using the selected anchor
            // instead of the clicked cell would update the wrong month.
            edit(page, "PNK1", "2026-12").click();
            assertThat(page.locator("#scObservationContext")).containsText("decembrie");
            assertThat(page.locator("#scCountedStock")).isDisabled();
            var measured = page.locator("#scObservedSales");
            measured.fill("0");
            page.locator("#scSaveObservation").click();
            assertThat(sales).containsText("Verificat la 3 decembrie · 0");
            assertEquals("PNK1", saved.get().get("pnk").getAsString());
            assertEquals("2026-12", saved.get().get("month").getAsString());
            assertEquals(0, saved.get().get("revision").getAsInt());
            assertEquals(0, saved.get().get("observedSales").getAsInt());
            edit(page, "PNK1", "2026-12").click();
            conflict.set(true);
            measured.fill("4");
            page.locator("#scSaveObservation").click();
            assertThat(page.locator("#scObservationMessage")).containsText("modificată între timp");
            assertThat(measured).hasValue("4");
            assertThat(page.locator("#scSaveObservation")).isDisabled();
            page.locator("#scReloadObservation").click();
            edit(page, "PNK1", "2026-12").click();
            assertThat(measured).hasValue("0");
            page.locator("#scClearObservation").click();
            assertThat(page.locator("#scObservation")).isHidden();
            assertEquals(1, saved.get().get("revision").getAsInt());
            assertTrue(saved.get().get("observedSales").isJsonNull());
            assertTrue(saved.get().get("observedClosingStock").isJsonNull());

            page.locator("#scMonth").fill("2027-10");
            page.locator("#scMonth").dispatchEvent("change");
            assertThat(cell(page, "PNK1", "2027-10", "stockEom")).isVisible();
            assertThat(page.locator("#scNext")).isDisabled();
            assertThat(edit(page, "PNK1", "2027-10")).hasCount(0);
            page.locator("#scMonth").fill("2026-12");
            page.locator("#scMonth").dispatchEvent("change");
            assertThat(cell(page, "PNK1", "2027-06", "stockEom")).isVisible();
            page.setViewportSize(390, 844);
            assertEquals(true, page.evaluate("document.documentElement.scrollWidth <= window.innerWidth"));
            assertEquals(true, page.locator(".sc-table-wrap").evaluate("el => el.scrollWidth > el.clientWidth"));
        }
    }

    private static Locator cell(Page page, String pnk, String month, String metric) {
        return page.locator("td[data-pnk='%s'][data-month='%s'][data-metric='%s']".formatted(pnk, month, metric));
    }

    private static Locator edit(Page page, String pnk, String month) {
        return page.locator(".sc-edit[data-pnk='%s'][data-month='%s']".formatted(pnk, month));
    }

    private static String report(URI request, JsonObject saved, JsonObject planned) {
        var query = new LinkedHashMap<String, String>();
        if (request.getQuery() != null) {
            for (var pair : request.getQuery().split("&")) {
                var parts = pair.split("=", 2);
                query.put(parts[0], parts[1]);
            }
        }
        var first = YearMonth.parse("2026-11");
        var last = YearMonth.parse("2027-10");
        var from = YearMonth.parse(query.getOrDefault("from", "2026-12"));
        var end = from.plusMonths(6);
        var to = YearMonth.parse(query.getOrDefault("to", (end.isAfter(last) ? last : end).toString()));
        if (from.isBefore(first) || to.isAfter(last) || from.isAfter(to)) {
            throw new IllegalArgumentException("Invalid requested range " + from + " through " + to);
        }
        var months = new ArrayList<Map<String, Object>>();
        var trimmer = new ArrayList<Map<String, Object>>();
        var shaver = new ArrayList<Map<String, Object>>();
        for (var month = from; !month.isAfter(to); month = month.plusMonths(1)) {
            var key = month.toString();
            months.add(Map.of("month", key, "marketUnits", 100));
            var point = new LinkedHashMap<String, Object>();
            point.put("month", key);
            point.put("salesBasis", month.equals(first) ? "finalized" : "market_trend");
            point.put("projectedSales", 30);
            point.put("stockBasis", "estimated");
            if (key.equals("2026-11")) point.put("actualSales", 27);
            if (key.equals("2026-12")) {
                point.put("actualSales", 3);
                point.put("manualSales", 125);
            }
            int sheetImports = key.equals("2027-05") ? 50 : 0;
            point.put("sheetImports", sheetImports);
            point.put("imports", sheetImports);
            int mayImports = 50;
            if (planned != null && !planned.get("plannedImports").isJsonNull()) {
                mayImports = planned.get("plannedImports").getAsInt();
            }
            if (key.equals("2027-05") && planned != null) {
                point.put("plannedImports", planned.get("plannedImports"));
                point.put("imports", mayImports);
                point.put("observationRevision", planned.get("revision").getAsInt() + 1);
            }
            point.put("withdrawals", 0);
            point.put("offset", 0);
            switch (key) {
                case "2027-02" -> point.put("stockEom", 0);
                case "2027-03" -> point.put("stockEom", -3);
                case "2027-04" -> point.put("stockBasis", "unavailable");
                case "2027-05" -> point.put("stockEom", mayImports - 5);
                case "2027-06" -> point.put("stockEom", mayImports - 35);
                default -> point.put("stockEom", 45);
            }
            if (saved != null && key.equals(saved.get("month").getAsString())
                    && saved.get("pnk").getAsString().equals("PNK1")) {
                point.put("observedSales", saved.get("observedSales"));
                point.put("observedClosingStock", saved.get("observedClosingStock"));
                point.put("observationRevision", saved.get("revision").getAsInt() + 1);
                point.put("observationSalesDate", "2026-12-03");
            }
            trimmer.add(point);
            shaver.add(Map.of("month", key, "imports", 0, "stockEom", 40, "stockBasis", "estimated"));
        }
        var products = List.of(
                Map.of("name", "Trimmer", "company", "Sellfusion", "pnk", "PNK1", "months", trimmer),
                Map.of("name", "Shaver", "company", "Sellfusion", "pnk", "PNK2", "months", shaver));
        return new Gson().toJson(Map.ofEntries(
                Map.entry("group", "S"), Map.entry("id", 738816649), Map.entry("title", "Trimmers"),
                Map.entry("firstMonth", first.toString()), Map.entry("lastMonth", last.toString()),
                Map.entry("from", from.toString()), Map.entry("to", to.toString()),
                Map.entry("asOf", "2026-12-03"), Map.entry("coverageStart", "2026-01-01"),
                Map.entry("months", months), Map.entry("products", products)));
    }
}
