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
import java.sql.Statement;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
    void browserDistinguishesDatabaseSalesForecastsAndProductCorrections() {
        var html = new StringOutput();
        Server.createJteEngine().render("stocuri-categorii.jte", Map.of(
                "userName","Ana","userRole","user","pageTitle","Categorii de stocuri"), html);
        var salesState = new SalesState();
        var planned = new AtomicReference<JsonObject>();
        var conflict = new AtomicBoolean();
        var shipments = new LinkedHashMap<UUID, JsonObject>();
        var loseFirstResponse = new AtomicBoolean(true);
        try (var playwright = Playwright.create(); var browser = playwright.chromium().launch()) {
            var page = browser.newPage();
            page.setDefaultTimeout(5000);
            page.onDialog(Dialog::accept);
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
                } else if (path.equals("/app/stocuri/S/imports/next-reference")) {
                    route.fulfill(response.setContentType("application/json").setBody("{\"reference\":\"56\"}"));
                } else if (path.equals(REPORT + "/sales-correction")) {
                    salesState.save(route);
                } else if (path.equals(REPORT + "/planned-imports")) {
                    assertEquals("PUT", route.request().method());
                    var payload = JsonParser.parseString(route.request().postData()).getAsJsonObject();
                    var previous = planned.get();
                    long revision = previous == null ? 0 : previous.get("revision").getAsLong() + 1;
                    assertEquals(revision, payload.get("revision").getAsLong());
                    planned.set(payload);
                    route.fulfill(response.setContentType("application/json").setBody("{\"revision\":" + (revision + 1) + "}"));
                } else if (path.equals(REPORT + "/shipments")) {
                    assertEquals("POST", route.request().method());
                    var payload = JsonParser.parseString(route.request().postData()).getAsJsonObject();
                    var key = UUID.fromString(payload.get("requestId").getAsString());
                    assertEquals("PNK1", payload.get("pnk").getAsString());
                    assertEquals("2027-05", payload.get("month").getAsString());
                    var previous = shipments.putIfAbsent(key, payload);
                    if (previous != null) assertEquals(previous, payload);
                    if (loseFirstResponse.getAndSet(false)) {
                        route.abort("connectionreset");
                    } else {
                        var reference = payload.has("reference") ? payload.get("reference").getAsString() : "56";
                        route.fulfill(response.setContentType("application/json").setBody(
                                new Gson().toJson(Map.of("id", key, "reference", reference))));
                    }
                } else if (path.equals(REPORT)) {
                    route.fulfill(response.setContentType("application/json")
                            .setBody(report(uri, salesState, planned.get(), shipments)));
                } else {
                    route.fulfill(response.setStatus(404).setBody(""));
                }
            });
            page.navigate("https://stock.test" + PAGE);
            page.waitForURL("**/private/stocuri-categorii?group=S&category=738816649&month=2026-12");
            assertThat(page.locator("#scView")).hasValue("summary");
            assertThat(cell(page, "PNK1", "2027-06", "stockEom")).isVisible();
            var incoming = cell(page, "PNK1", "2027-05", "stockEom");
            assertThat(incoming).hasAttribute("data-import", "true");
            assertThat(incoming).containsText("Intrări 50 buc.");
            assertThat(page.locator("th[scope='colgroup'][data-month]")).hasCount(7);
            var arrivalMonth = page.locator("th[scope='colgroup'][data-month='2027-05']");
            assertThat(arrivalMonth).containsText("Import");
            assertStockColours(page, arrivalMonth);
            assertNull(cell(page, "PNK2", "2027-05", "stockEom").getAttribute("data-import"));
            assertThat(cell(page, "PNK1", "2027-02", "stockEom")).hasAttribute("data-stock-state", "depleted");
            assertThat(cell(page, "PNK1", "2027-03", "stockEom")).hasAttribute("data-stock-state", "deficit");
            assertThat(cell(page, "PNK1", "2027-04", "stockEom")).hasAttribute("data-stock-state", "unknown");
            assertThat(cell(page, "PNK1", "2027-04", "stockEom").locator("button.sc-edit-closing")).hasCount(0);
            assertThat(cell(page, "PNK2", "2027-02", "stockEom")).hasAttribute("data-stock-state", "available");
            assertThat(edit(page, "PNK1", "2027-01")).hasCount(0);

            assertSalesOnlyEditor(page, "2026-12");
            page.locator("#scView").selectOption("sheet");
            assertThat(cell(page, "PNK2", "2026-12", "stockEom")).containsText("Inventar la început · 47");
            var oldOffset = cell(page, "PNK2", "2026-12", "offset");
            assertThat(oldOffset).hasText("+3");
            assertThat(oldOffset.locator("button, input")).hasCount(0);
            var receipt = cell(page, "PNK1", "2027-05", "imports");
            assertThat(receipt).containsText("50");
            assertThat(receipt).hasAttribute("data-import", "true");
            receipt.locator("summary").click();
            var importButton = receipt.locator(".sc-edit-base");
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
            page.locator("#scImportReset").click();
            assertThat(receipt).hasAttribute("data-import", "true");
            assertTrue(planned.get().get("plannedImports").isJsonNull());
            assertThat(cell(page, "PNK1", "2027-06", "stockEom")).hasAttribute("data-stock-state", "low");
            assertShipments(page, receipt, shipments);
            var sales = cell(page, "PNK1", "2026-12", "usedSales");
            assertThat(sales.locator("strong")).hasText("60");
            assertThat(sales).containsText("20");
            assertThat(sales).containsText("Plan din foaie (comparativ) · 125");
            page.locator("#scPrevious").click();
            assertThat(page.locator("#scMonth")).hasValue("2026-11");
            var closing = cell(page, "PNK2", "2026-11", "stockEom");
            assertThat(closing.locator(".sc-stock-value")).hasText("47");
            assertThat(closing).containsText("Inventar verificat");
            assertThat(closing).containsText("Calculat · 50");
            assertSalesOnlyEditor(page, "2026-11");

            // Edit December while the grid begins in November so using the selected anchor
            // instead of the clicked cell would update the wrong month.
            assertSalesCorrections(page, sales, salesState);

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

    // Called with the live local HTTP routes and isolated PostgreSQL schema from the integration suite.
    static void verifyClosingStockInBrowser(String origin, YearMonth current, Statement sql) throws Exception {
        var past = current.minusMonths(1);
        var future = current.plusMonths(1);
        var following = current.plusMonths(2);
        var source = """
                {"firstMonth":"%s","lastMonth":"%s","startAfterDays":5,"delayDays":0,
                 "marketUnits":{"%s":100,"%s":100,"%s":100,"%s":100},"products":[
                 {"name":"Trimmer","pnk":"B1","months":{"%s":{"openingStock":812}}},
                 {"name":"Shaver","pnk":"B2","months":{"%s":{"openingStock":50}}},
                 {"name":"Comb","pnk":"B3","months":{"%s":{"openingStock":0}}}]}
                """.formatted(past, following, past, current, future, following, past, past, past);
        try (var insert = sql.getConnection().prepareStatement("INSERT INTO stock_category VALUES ('S',90,'Stoc',2,?::jsonb)")) {
            insert.setString(1, source);
            insert.executeUpdate();
        }
        sql.execute("""
                INSERT INTO stock_category_observation (vendor_group,sheet_id,pnk,month,revision,observed_by,observed_closing_stock)
                VALUES ('S',90,'B2','%s',1,'Ana',47)
                """.formatted(past.atDay(1)));
        var html = new StringOutput();
        Server.createJteEngine().render("stocuri-categorii.jte", Map.of(
                "userName","Ana","userRole","user","pageTitle","Categorii de stocuri"), html);
        try (var playwright = Playwright.create(); var browser = playwright.chromium().launch()) {
            var page = browser.newPage();
            page.setDefaultTimeout(5000);
            page.onDialog(Dialog::accept);
            page.setExtraHTTPHeaders(Map.of("X-Test-Role", "employee"));
            page.route("**/*", route -> {
                var path = URI.create(route.request().url()).getPath();
                if (path.equals(PAGE)) {
                    route.fulfill(new Route.FulfillOptions().setContentType("text/html").setBody(html.toString()));
                } else if (path.startsWith("/app/stocuri/")) {
                    route.resume();
                } else if (path.startsWith("/js/") || path.startsWith("/img/") || path.endsWith(".css")) {
                    route.fulfill(new Route.FulfillOptions().setPath(Path.of("src/main/resources/static").resolve(path.substring(1))));
                } else {
                    route.fulfill(new Route.FulfillOptions().setStatus(404).setBody(""));
                }
            });
            page.navigate(origin + PAGE + "?group=S&category=90&month=" + past);
            var stock = cell(page, "B1", future.toString(), "stockEom");
            var number = stock.locator("button.sc-edit-closing");
            var quantity = page.locator("#scClosingQty");
            var save = page.locator("#scClosingSave");
            assertThat(number).hasText("812");
            number.press("Enter");
            assertThat(quantity).hasValue("812");
            quantity.fill("800");
            save.click();
            assertThat(number).hasText("800");
            var total = page.locator(".sc-totals [data-metric='stockEom'][data-month='" + future + "']");
            assertThat(total.locator(".sc-stock-value")).hasText("847");
            assertThat(total.locator("button")).hasCount(0);

            stock.locator(".sc-edit-import").click();
            page.locator("#scShipmentQty").fill("10");
            page.locator("#scShipmentSave").click();
            assertThat(number).hasText("810");
            assertThat(cell(page, "B1", following.toString(), "stockEom").locator(".sc-stock-value")).hasText("810");
            page.locator("#scView").selectOption("sheet");
            number.click();
            quantity.fill("805");
            save.click();
            assertThat(number).hasText("805");
            number.click();
            quantity.fill("700");
            // An import changes the balance while the editor is open, without touching its revision.
            sql.execute("UPDATE stock_category SET source=jsonb_set(source, "
                    + "'{products,0,months," + future + "}', '{\"imports\":5}'::jsonb) WHERE vendor_group='S' AND sheet_id=90");
            save.click();
            assertThat(page.locator("#scClosingReload")).isVisible();
            assertThat(save).isDisabled();
            page.locator("#scClosingReload").click();
            assertThat(quantity).hasValue("810");
            page.locator("#scClosingReset").click();
            assertThat(number).hasText("827");

            var historic = cell(page, "B2", past.toString(), "stockEom").locator("button.sc-edit-closing");
            assertThat(historic).hasText("47");
            historic.click();
            quantity.fill("45");
            save.click();
            assertThat(historic).hasText("45");
            sql.execute("UPDATE stock_category SET source=jsonb_set(source, "
                    + "'{products,1,months," + past + ",imports}', '10'::jsonb) WHERE vendor_group='S' AND sheet_id=90");
            page.reload();
            assertThat(historic).hasText("55");
            assertThat(cell(page, "B2", current.toString(), "stockEom").locator(".sc-stock-value")).hasText("55");
            historic.click();
            page.locator("#scClosingReset").click();
            assertThat(historic).hasText("47");
            var zero = cell(page, "B3", future.toString(), "stockEom").locator("button.sc-edit-closing");
            assertThat(zero).hasText("0");
            zero.click();
            quantity.fill("1");
            save.click();
            assertThat(zero).hasText("1");
        }
    }

    private static void assertSalesCorrections(Page page, Locator sales, SalesState state) {
        var editor = edit(page, "PNK1", "2026-12");
        var operation = page.locator("#scCorrectionOperation");
        var quantity = page.locator("#scCorrectionQty");
        var save = page.locator("#scCorrectionSave");
        var preview = page.locator("#scCorrectionPreview");
        var used = sales.locator("strong");

        editor.click();
        assertThat(page.locator("#scCorrectionContext")).containsText("decembrie");
        operation.selectOption("adjust");
        quantity.fill("3");
        assertThat(preview).containsText("63");
        save.click();
        assertThat(used).hasText("63");
        assertThat(sales).containsText("20");

        editor.click();
        operation.selectOption("set");
        quantity.fill("47");
        save.click();
        assertThat(used).hasText("47");

        editor.click();
        operation.selectOption("adjust");
        quantity.fill("3");
        assertThat(preview).containsText("50");
        state.loseNextResponse = true;
        save.click();
        assertThat(save).isDisabled();
        page.locator("#scCorrectionReload").click();
        assertThat(used).hasText("50");
        assertEquals(3, state.adjustment);

        editor.click();
        operation.selectOption("adjust");
        assertThat(quantity).hasValue("");
        quantity.fill("2");
        save.click();
        assertThat(used).hasText("52");
        editor.click();
        page.locator("#scCorrectionReset").click();
        assertThat(used).hasText("60");
        assertThat(sales).containsText("20");
        assertEquals(5, state.revision);
    }

    private static final class SalesState {
        Integer fixed;
        int adjustment;
        int revision;
        boolean loseNextResponse;

        void save(Route route) {
            assertEquals("PUT", route.request().method());
            var body = JsonParser.parseString(route.request().postData()).getAsJsonObject();
            assertEquals("PNK1", body.get("pnk").getAsString());
            assertEquals("2026-12", body.get("month").getAsString());
            assertEquals(revision, body.get("revision").getAsInt());
            switch (body.get("operation").getAsString()) {
                case "set" -> {
                    fixed = body.get("quantity").getAsInt();
                    adjustment = 0;
                }
                case "adjust" -> adjustment += body.get("quantity").getAsInt();
                case "clear" -> {
                    fixed = null;
                    adjustment = 0;
                }
                default -> throw new AssertionError("Unexpected sales correction: " + body);
            }
            revision++;
            if (loseNextResponse) {
                loseNextResponse = false;
                route.abort("connectionreset");
            } else {
                route.fulfill(new Route.FulfillOptions().setContentType("application/json")
                        .setBody("{\"revision\":" + revision + "}"));
            }
        }
    }

    private static void assertShipments(Page page, Locator receipt, Map<UUID, JsonObject> shipments) {
        var add = receipt.locator(".sc-edit-import");
        var qty = page.locator("#scShipmentQty");
        var save = page.locator("#scShipmentSave");
        add.click();
        qty.fill("0");
        assertThat(save).isDisabled();
        qty.fill("350");
        page.locator("#scShipmentCancel").click();
        assertTrue(shipments.isEmpty());

        add.click();
        assertThat(qty).hasValue("");
        assertThat(page.locator("#scShipmentReference")).hasValue("56");
        qty.fill("350");
        save.click();
        assertThat(page.locator("#scShipmentMessage")).containsText("Salvarea nu a fost confirmată");
        assertEquals(1, shipments.size());
        page.reload();
        add.click();
        assertThat(qty).hasValue("350");
        save.click();
        assertThat(receipt.locator("summary")).hasText("Intrări 400 buc.");
        assertEquals(1, shipments.size());
        assertFalse(shipments.values().iterator().next().has("reference"));
        assertThat(page.locator("#scShipmentConfirmation")).containsText("Import 56 creat");
        assertThat(page.locator("#scShipmentConfirmation a")).hasAttribute("href", "/private/importuri?group=S&import=" + shipments.keySet().iterator().next());
        assertThat(receipt.locator("a")).hasText("Transport · 350 buc.");
        assertThat(receipt.locator("a")).hasAttribute("href", "/private/importuri?group=S&import=" + shipments.keySet().iterator().next());
        add.click();
        assertThat(qty).hasValue("");
        qty.fill("50");
        page.locator("#scShipmentReference").fill("56B");
        save.click();
        assertThat(receipt.locator("summary")).hasText("Intrări 450 buc.");
        assertEquals(2, shipments.size());
        assertThat(page.locator("#scShipmentConfirmation")).containsText("Import 56B creat");
        assertThat(receipt.locator("a")).hasCount(2);
        assertThat(receipt).containsText("Bază din foaie · 50 buc.");
        receipt.locator(".sc-edit-base").click();
        assertThat(page.locator("#scImportQty")).hasValue("50");
        page.locator("#scImportCancel").click();

        // Returning from the register can restore the grid from the browser's back/forward cache.
        shipments.values().iterator().next().addProperty("quantity", 340);
        page.evaluate("window.dispatchEvent(new PageTransitionEvent('pageshow', {persisted: true}))");
        assertThat(receipt.locator("summary")).hasText("Intrări 440 buc.");
    }

    private static void assertStockColours(Page page, Locator arrivalMonth) {
        var legend = page.locator("ul[aria-label='Legenda culorilor']");
        var receiptLabel = legend.locator(".sc-legend-import");
        var riskLabel = legend.locator(".sc-legend-low");
        var stockoutLabel = legend.locator(".sc-legend-depleted");
        assertThat(legend).isVisible();
        assertThat(receiptLabel).hasText("Intrare din import");
        assertThat(riskLabel).containsText("30 de zile");
        assertThat(stockoutLabel).containsText("Stoc epuizat sau deficit");
        var mixed = cell(page, "PNK1", "2027-03", "stockEom");
        var risk = cell(page, "PNK1", "2027-01", "stockEom");
        assertThat(risk).hasAttribute("data-stock-state", "low");
        assertThat(mixed).hasAttribute("data-stock-state", "deficit");
        assertThat(mixed).hasAttribute("data-import", "true");
        for (String theme : List.of("light", "dark")) {
            page.locator("#appTheme").selectOption(theme);
            assertThat(page.locator("html")).hasAttribute("data-theme", theme);
            assertColour(receiptLabel, "green");
            assertColour(riskLabel, "amber");
            assertColour(stockoutLabel, "red");
            assertColour(arrivalMonth, "green");
            assertColour(mixed.locator(".sc-edit-import"), "green");
            assertColour(mixed.locator(".sc-stock-note"), "red");
            var stockout = cell(page, "PNK1", "2027-02", "stockEom");
            assertColour(stockout.locator(".sc-stock-note"), "red");
            var background = "el => getComputedStyle(el).backgroundColor";
            assertEquals(stockout.evaluate(background), mixed.evaluate(background));
            assertColour(risk.locator(".sc-stock-note"), "amber");
        }
        page.locator("#appTheme").selectOption("light");
    }

    // Sample the rendered text in sRGB; production may use named colours, CSS variables or color-mix.
    private static void assertColour(Locator element, String expected) {
        var colour = element.evaluate("""
                el => {
                  const ctx = document.createElement('canvas').getContext('2d');
                  ctx.fillStyle = getComputedStyle(el).color;
                  ctx.fillRect(0,0,1,1);
                  const [r,g,b] = ctx.getImageData(0,0,1,1).data;
                  if (g > r && g > b) return 'green';
                  if (r > b && r >= g && (g - b) / (r - b) > 0.4) return 'amber';
                  if (r > g && r > b) return 'red';
                  return 'other';
                }
                """);
        assertEquals(expected, colour, element::textContent);
    }

    private static void assertSalesOnlyEditor(Page page, String month) {
        var editor = edit(page, "PNK2", month);
        assertThat(editor).hasText("Ajustează");
        editor.click();
        var options = page.locator("#scCorrectionOperation option");
        assertThat(options).hasCount(2);
        assertEquals(List.of("set", "adjust"), options.evaluateAll("options => options.map(option => option.value)"));
        assertThat(page.locator("#scCorrectionReset")).isHidden();
        page.locator("#scCorrectionCancel").click();
    }

    private static Map<String, Object> shaverPoint(String month) {
        return switch (month) {
            case "2026-11" -> Map.of("month", month, "imports", 0, "observedClosingStock", 47,
                    "stockEom", 47, "stockBasis", "employee", "calculatedClosingStock", 50);
            case "2026-12" -> Map.of("month", month, "imports", 0, "openingStock", 47,
                    "stockEom", 50, "stockBasis", "estimated", "sheetOffset", 0, "offset", 3, "offsetOverride", 3);
            default -> Map.of("month", month, "imports", 0, "stockEom", 50, "stockBasis", "estimated");
        };
    }

    private static Locator cell(Page page, String pnk, String month, String metric) {
        return page.locator("td[data-pnk='%s'][data-month='%s'][data-metric='%s']".formatted(pnk, month, metric));
    }

    private static Locator edit(Page page, String pnk, String month) {
        return page.locator(".sc-edit[data-pnk='%s'][data-month='%s']".formatted(pnk, month));
    }

    private static String report(URI request, SalesState salesState, JsonObject planned, Map<UUID, JsonObject> shipments) {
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
            point.put("usedMonthlySales", month.equals(first) ? 27 : 30);
            point.put("baseMonthlySales", month.equals(first) ? 27 : 30);
            point.put("stockBasis", "estimated");
            if (key.equals("2026-11")) point.put("actualSales", 27);
            if (key.equals("2026-12")) {
                point.put("actualSales", 20);
                point.put("effectiveSales", 20);
                int base = salesState.fixed == null ? 60 : salesState.fixed;
                int used = base + salesState.adjustment;
                point.put("fixedMonthlySales", salesState.fixed);
                point.put("salesAdjustment", salesState.adjustment);
                point.put("usedMonthlySales", used);
                point.put("baseMonthlySales", base);
                point.put("projectedSales", used);
                point.put("observationRevision", salesState.revision);
                point.put("salesBasis", salesState.fixed == null ? "market_trend" : "fixed");
                point.put("manualSales", 125);
            }
            int sheetImports = switch (key) {
                case "2027-05" -> 50;
                case "2027-03" -> 4;
                default -> 0;
            };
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
            int shipmentUnits = shipments.values().stream().mapToInt(s -> s.get("quantity").getAsInt()).sum();
            if (key.equals("2027-05")) {
                point.put("baseImports", mayImports);
                point.put("imports", mayImports + shipmentUnits);
                point.put("shipments", shipments.entrySet().stream().map(e -> Map.of("id", e.getKey(), "title", "Transport",
                        "quantity", e.getValue().get("quantity").getAsInt())).toList());
            }
            mayImports += shipmentUnits;
            point.put("withdrawals", 0);
            point.put("offset", 0);
            switch (key) {
                case "2027-01" -> point.put("stockEom", 12);
                case "2027-02" -> point.put("stockEom", 0);
                case "2027-03" -> point.put("stockEom", -3);
                case "2027-04" -> point.put("stockBasis", "unavailable");
                case "2027-05" -> point.put("stockEom", mayImports - 5);
                case "2027-06" -> point.put("stockEom", mayImports - 35);
                default -> point.put("stockEom", 45);
            }
            trimmer.add(point);
            shaver.add(shaverPoint(key));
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
