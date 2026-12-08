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
import java.util.regex.Pattern;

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
            assertThat(page.locator("#scFrom")).hasValue("2026-09");
            assertThat(page.locator("#scTo")).hasValue("2027-06");
            assertThat(page.locator(".sc-controls").getByText("Perioadă", new Locator.GetByTextOptions().setExact(true))).isHidden();
            assertThat(page.locator("#scView, .sc-sheet, .sc-help")).hasCount(0);
            assertThat(cell(page, "PNK1", "2027-06", "stockEom")).isVisible();
            var incoming = cell(page, "PNK1", "2027-05", "stockEom");
            assertThat(incoming).hasAttribute("data-import", "true");
            assertThat(incoming).containsText("Intrări 50 buc.");
            assertThat(page.locator("thead th[data-month]")).hasCount(10);
            var arrivalMonth = page.locator("thead th[data-month='2027-05']");
            assertThat(arrivalMonth.locator("small")).hasText("+50 buc.");
            assertThat(arrivalMonth.locator("small")).hasAttribute("title", Pattern.compile("Intrări din importuri"));
            assertThat(page.locator("thead")).not().containsText("Import");
            assertThat(page.locator("thead th[data-month='2027-04']")).hasText("aprilie 2027");
            assertThat(page.locator("#scProducts")).not().containsText("Intrări 0 buc.");
            assertStockColours(page, arrivalMonth);
            assertNull(cell(page, "PNK2", "2027-05", "stockEom").getAttribute("data-import"));
            assertThat(cell(page, "PNK1", "2027-02", "stockEom")).hasAttribute("data-stock-state", "depleted");
            assertThat(cell(page, "PNK1", "2027-03", "stockEom")).hasAttribute("data-stock-state", "deficit");
            assertThat(cell(page, "PNK1", "2027-04", "stockEom")).hasAttribute("data-stock-state", "unknown");
            assertThat(cell(page, "PNK1", "2027-04", "stockEom").locator("button.sc-edit-closing")).hasCount(0);
            assertThat(cell(page, "PNK2", "2027-02", "stockEom")).hasAttribute("data-stock-state", "available");
            assertThat(edit(page, "PNK1", "2027-01")).hasCount(0);

            assertSalesOnlyEditor(page, "2026-12");
            var sales = cell(page, "PNK1", "2026-12", "stockEom");
            assertThat(sales).containsText("Vânzări finalizate · 20 buc.");
            assertThat(cell(page, "PNK2", "2026-09", "stockEom")).containsText("Vânzări finalizate · —");
            assertThat(cell(page, "PNK1", "2027-01", "stockEom")).not().containsText("Vânzări finalizate");
            assertCategoryIndicators(page);
            assertThat(sales.locator(".sc-formula")).hasText("Vânzări estimate · 60 buc.");
            assertThat(sales.locator(".sc-formula")).hasAttribute("title", Pattern.compile("27 × 200 / 90"));
            assertThat(cell(page, "PNK2", "2027-01", "stockEom").locator(".sc-formula"))
                    .hasText("Vânzări estimate · 40 buc.");
            assertThat(cell(page, "PNK2", "2027-02", "stockEom").locator(".sc-formula"))
                    .hasText("Vânzări estimate · 41 buc.");
            incoming.locator(".sc-import-details summary").click();
            incoming.locator(".sc-edit-base").click();
            assertThat(page.locator("#scImportQty")).hasValue("50");
            page.locator("#scImportQty").fill("0");
            page.locator("#scImportSave").click();
            assertThat(incoming).hasAttribute("data-stock-state", "deficit");
            assertEquals("PNK1", planned.get().get("pnk").getAsString());
            assertEquals("2027-05", planned.get().get("month").getAsString());
            assertEquals(0, planned.get().get("plannedImports").getAsInt());
            assertNull(incoming.getAttribute("data-import"));
            assertThat(incoming.locator(".sc-import-details")).hasCount(0);
            assertThat(arrivalMonth).hasText("mai 2027");
            assertThat(cell(page, "PNK1", "2027-06", "stockEom")).hasAttribute("data-stock-state", "deficit");
            assertThat(cell(page, "PNK2", "2027-05", "stockEom")).hasAttribute("data-stock-state", "available");
            openBaseFromEmptyMonth(page, incoming);
            conflict.set(true);
            page.locator("#scImportQty").fill("28");
            page.locator("#scImportSave").click();
            assertThat(page.locator("#scImportMessage")).containsText("modificată între timp");
            assertThat(page.locator("#scImportQty")).hasValue("28");
            assertThat(page.locator("#scImportSave")).isDisabled();
            page.locator("#scImportReload").click();
            openBaseFromEmptyMonth(page, incoming);
            page.locator("#scImportReset").click();
            assertThat(incoming).hasAttribute("data-import", "true");
            assertTrue(planned.get().get("plannedImports").isJsonNull());
            assertThat(cell(page, "PNK1", "2027-06", "stockEom")).hasAttribute("data-stock-state", "low");
            assertShipments(page, incoming, shipments);
            assertThat(arrivalMonth.locator("small")).hasText("+440 buc.");
            assertThat(cell(page, "PNK1", "2026-11", "stockEom")).containsText("Vânzări finalizate · 27 buc.");
            assertThat(cell(page, "PNK2", "2026-11", "stockEom")).containsText("Vânzări finalizate · 0 buc.");
            var closing = cell(page, "PNK2", "2026-11", "stockEom");
            assertThat(closing.locator(".sc-stock-value")).hasText("47");
            assertSalesOnlyEditor(page, "2026-11");
            assertSalesCorrections(page, sales, salesState);

            chooseMonth(page, "#scTo", "2027-10");
            chooseMonth(page, "#scFrom", "2027-10");
            assertThat(cell(page, "PNK1", "2027-10", "stockEom")).isVisible();
            assertThat(page.locator("thead th[data-month]")).hasCount(1);
            page.reload();
            assertThat(page.locator("#scFrom")).hasValue("2027-10");
            assertThat(page.locator("#scTo")).hasValue("2027-10");
            assertThat(edit(page, "PNK1", "2027-10")).hasCount(0);
            chooseMonth(page, "#scFrom", "2026-07");
            chooseMonth(page, "#scTo", "2027-06");
            assertThat(cell(page, "PNK1", "2027-06", "stockEom")).isVisible();
            var totals = page.locator(".sc-totals");
            // Both products have finalized sales. July's history is partial and August's market volume is zero.
            assertThat(totals.locator("[data-metric='marketShare'][data-month='2026-07']")).hasText("—");
            assertThat(totals.locator("[data-metric='marketShare'][data-month='2026-08']")).hasText("—");
            page.setViewportSize(390, 844);
            assertEquals(true, page.evaluate("document.documentElement.scrollWidth <= window.innerWidth"));
            assertEquals(true, page.locator(".sc-table-wrap").evaluate("el => el.scrollWidth > el.clientWidth"));
        }
    }

    private static void chooseMonth(Page page, String selector, String value) {
        var input = page.locator(selector);
        input.fill(value);
        input.dispatchEvent("change");
        assertThat(input).hasValue(value);
    }

    private static void openBaseFromEmptyMonth(Page page, Locator cell) {
        cell.locator(".sc-edit-import").click();
        assertThat(page.locator("#scShipmentBase")).hasText("Modifică baza");
        page.locator("#scShipmentBase").click();
        assertThat(page.locator("#scShipmentDialog")).isHidden();
        assertThat(page.locator("#scImportQty")).hasValue("0");
    }

    private static void assertCategoryIndicators(Page page) {
        var totals = page.locator(".sc-totals");
        assertThat(totals.locator("[data-metric='actualSales'], [data-metric='usedSales'], [data-metric='imports'], details")).hasCount(0);
        assertThat(totals).not().containsText("Intrări din importuri");
        assertThat(totals.locator("tr:has([data-metric='stockEom']) th")).hasText("Stoc total");
        var market = totals.locator("tr:has([data-metric='marketUnits'])");
        assertThat(market.locator("th")).hasText("Piață");
        assertThat(market.locator("[data-month='2026-12']")).hasText("200");
        var share = totals.locator("tr:has([data-metric='marketUnits']) + tr");
        assertThat(share.locator("th")).hasText("Cota noastră de piață");
        assertThat(share.locator("[data-month='2026-12']")).hasText("10 %");
        assertThat(share.locator("[data-month='2026-11']")).hasText("30 %");
        assertThat(share.locator("[data-month='2026-10']")).hasText("0 %");
        assertThat(share.locator("[data-month='2026-09']")).hasText("—");
        var january = share.locator("[data-month='2027-01']");
        // The sheet's 17.34% differs from the products' local forecast of 43.63%.
        assertThat(january).hasText("≈ 17,34 %");
        assertThat(january).hasAttribute("title", Pattern.compile("foaia", Pattern.CASE_INSENSITIVE));
        assertThat(january).hasAttribute("title", Pattern.compile("Marketshare", Pattern.CASE_INSENSITIVE));
        assertThat(share.locator("[data-month='2027-02']")).hasText("—"); // Both local forecasts exist, sheet share missing.
        assertThat(share.locator("[data-month='2027-03']")).hasText("—");
        assertThat(share.locator("[data-month='2027-04']")).hasText("≈ 0 %");
        assertThat(share.locator("[data-month='2027-06']")).hasText("≈ 14 %"); // One product has no local forecast.
        var trimmer = cell(page, "PNK1", "2027-01", "stockEom");
        var shaver = cell(page, "PNK2", "2027-01", "stockEom");
        assertThat(trimmer.locator(".sc-stock-value")).hasText("5");
        assertThat(shaver.locator(".sc-stock-value")).hasText("50");
        assertThat(totals.locator("[data-month='2027-01'][data-metric='stockEom'] .sc-stock-value")).hasText("54");
        assertThat(cell(page, "PNK1", "2027-03", "stockEom").locator(".sc-stock-value")).hasText("-5");
    }

    private static void assertCollapsibleReadOnlySummary(Page page) {
        var toggle = page.locator("#scSummaryToggle");
        var totals = page.locator(".sc-totals");
        var product = cell(page, "PNK1", "2026-12", "stockEom");
        for (String button : List.of(".sc-edit-closing", ".sc-edit", ".sc-edit-import")) {
            assertThat(product.locator(button)).hasAttribute("title", Pattern.compile(".+"));
        }
        var stockTitle = Pattern.compile("stoc(ul)? final", Pattern.CASE_INSENSITIVE);
        assertThat(product.locator(".sc-stock-value")).hasAttribute("title", stockTitle);
        var productName = page.locator("tr:has(td[data-pnk='PNK1']) th[scope='row']");
        assertThat(productName).containsText("Trimmer");
        assertThat(productName).containsText("PNK1");
        assertThat(productName).not().containsText("Sellfusion");
        assertThat(toggle).hasText("View simplificat");
        assertThat(toggle).hasAttribute("aria-expanded", "true");
        toggle.press("Enter");
        assertThat(toggle).hasText("View detaliat");
        assertThat(toggle).hasAttribute("aria-expanded", "false");
        assertThat(totals).isHidden();
        assertThat(product.locator(".sc-stock-value")).hasAttribute("title", stockTitle);
        var legendItems = page.locator(".sc-legend li:visible");
        assertThat(legendItems).hasText(new String[]{"Intrare din import", "Stoc redus", "Stoc zero sau negativ"});
        assertThat(productName).containsText("PNK1");
        assertThat(productName).not().containsText("Sellfusion");
        assertThat(page.locator("#scProducts")).not().containsText(Pattern.compile("Vânzări (finalizate|estimate|corectate)"));
        assertThat(page.locator("#scProducts")).not().containsText("Intrări 0 buc.");
        assertThat(page.locator("thead th[data-month='2027-05']")).hasText("mai 2027");
        assertThat(page.locator("#scProducts button, #scProducts input")).hasCount(0);
        chooseMonth(page, "#scFrom", "2026-10");
        page.reload();
        assertThat(product).isVisible();
        assertThat(toggle).hasText("View detaliat");
        assertThat(toggle).hasAttribute("aria-expanded", "false");
        assertThat(legendItems).hasCount(3);
        assertThat(totals).isHidden();
        assertThat(page.locator("#scProducts button, #scProducts input")).hasCount(0);
        var arrival = cell(page, "PNK1", "2027-05", "stockEom");
        arrival.locator(".sc-import-details summary").click();
        assertThat(arrival).containsText("Bază din foaie · 50 buc.");
        toggle.click();
        assertThat(toggle).hasText("View simplificat");
        assertThat(toggle).hasAttribute("aria-expanded", "true");
        assertThat(page.locator(".sc-legend")).isVisible();
        assertThat(totals).isVisible();
        assertThat(product.locator(".sc-edit-closing")).isVisible();
        assertThat(product).containsText("Vânzări finalizate · 20 buc.");
        assertThat(product).containsText("Vânzări estimate · 60 buc.");
        assertThat(product).containsText("Vânzări corectate · 63 buc.");
    }

    // Called with the live local HTTP routes and isolated PostgreSQL schema from the integration suite.
    static void verifyClosingStockInBrowser(String origin, YearMonth current, Statement sql) throws Exception {
        var past = current.minusMonths(1);
        var future = current.plusMonths(1);
        var following = current.plusMonths(2);
        var source = """
                {"firstMonth":"%s","lastMonth":"%s","startAfterDays":5,"delayDays":0,
                 "marketUnits":{"%s":100,"%s":100,"%s":100,"%s":100},"products":[
                 {"name":"Trimmer","pnk":"B1","months":{"%s":{"openingStock":811.5}}},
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
            page.navigate(origin + PAGE + "?group=S&category=90&month=" + past + "&view=sheet");
            assertThat(page.locator("#scFrom")).hasValue(past.toString());
            assertThat(page.locator("#scTo")).hasValue(following.toString());
            assertFalse(page.url().contains("view=sheet"));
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

            assertThat(stock.locator(".sc-import-details")).hasCount(0);
            stock.locator(".sc-edit-import").click();
            page.locator("#scShipmentQty").fill("10");
            page.locator("#scShipmentSave").click();
            assertThat(number).hasText("810");
            assertThat(stock.locator(".sc-receipt")).hasText("Intrări 10 buc.");
            assertThat(cell(page, "B1", following.toString(), "stockEom").locator(".sc-stock-value")).hasText("810");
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
        var corrected = sales.getByText(Pattern.compile("Vânzări corectate"));

        editor.click();
        assertThat(page.locator("#scCorrectionContext")).containsText("decembrie");
        operation.selectOption("adjust");
        quantity.fill("3");
        assertThat(preview).containsText("63");
        save.click();
        assertThat(corrected).containsText("63 buc.");
        assertThat(sales).containsText("20");
        assertCollapsibleReadOnlySummary(page);

        editor.click();
        operation.selectOption("set");
        quantity.fill("47");
        save.click();
        assertThat(corrected).containsText("47 buc.");

        editor.click();
        operation.selectOption("adjust");
        quantity.fill("3");
        assertThat(preview).containsText("50");
        state.loseNextResponse = true;
        save.click();
        assertThat(save).isDisabled();
        page.locator("#scCorrectionReload").click();
        assertThat(corrected).containsText("50 buc.");
        assertEquals(3, state.adjustment);

        editor.click();
        operation.selectOption("adjust");
        assertThat(quantity).hasValue("");
        quantity.fill("2");
        save.click();
        assertThat(corrected).containsText("52 buc.");
        editor.click();
        page.locator("#scCorrectionReset").click();
        assertThat(corrected).hasCount(0);
        assertThat(sales.locator(".sc-formula")).containsText("60 buc.");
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
        assertThat(riskLabel).hasText("Stoc redus");
        assertThat(riskLabel).hasAttribute("title", Pattern.compile("30 de zile"));
        assertThat(stockoutLabel).hasText("Stoc zero sau negativ");
        var mixed = cell(page, "PNK1", "2027-03", "stockEom");
        var risk = cell(page, "PNK1", "2027-01", "stockEom");
        var plainHeader = page.locator("thead th[data-month='2027-01']");
        var receiptOnly = cell(page, "PNK1", "2027-05", "stockEom");
        assertThat(risk).hasAttribute("data-stock-state", "low");
        assertThat(mixed).hasAttribute("data-stock-state", "deficit");
        assertThat(mixed).hasAttribute("data-import", "true");
        assertThat(mixed).not().containsText("Deficit");
        for (String theme : List.of("light", "dark")) {
            page.locator("#appTheme").selectOption(theme);
            assertThat(page.locator("html")).hasAttribute("data-theme", theme);
            assertColour(receiptLabel, "green");
            assertColour(riskLabel, "amber");
            assertColour(stockoutLabel, "red");
            var background = "el => getComputedStyle(el).backgroundColor";
            var headerBackground = (String) plainHeader.evaluate(background);
            assertThat(arrivalMonth).hasCSS("background-color", headerBackground);
            assertThat(arrivalMonth).hasCSS("color", (String) plainHeader.evaluate("el => getComputedStyle(el).color"));
            assertThat(arrivalMonth).hasCSS("box-shadow", (String) plainHeader.evaluate("el => getComputedStyle(el).boxShadow"));
            if (theme.equals("light")) assertEquals("rgb(255, 255, 255)", headerBackground);
            else assertFalse(headerBackground.equals("rgb(255, 255, 255)"));
            assertColour(receiptOnly.locator(".sc-receipt"), "green");
            assertColour(mixed.locator(".sc-edit-import"), "green");
            assertColour(mixed.locator(".sc-stock-value"), "red");
            var stockout = cell(page, "PNK1", "2027-02", "stockEom");
            assertColour(stockout.locator(".sc-stock-note"), "red");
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
                    "stockEom", 47, "stockBasis", "employee", "calculatedClosingStock", 50, "actualSales", 0);
            case "2027-01", "2027-02" -> {
                boolean january = month.equals("2027-01");
                double estimate = january ? 40.25 : 40.5;
                var formula = january ? Map.of("sales", 50, "multiplier", 161, "divisor", 200)
                        : Map.of("sales", 40.25, "multiplier", 162, "divisor", 161);
                yield Map.of("month", month, "imports", 0, "stockEom", january ? 49.5 : 50, "stockBasis", "estimated",
                        "salesBasis", "market_trend", "usedMonthlySales", estimate, "baseMonthlySales", estimate,
                        "forecastFormula", formula);
            }
            case "2026-07", "2026-08", "2026-10" -> Map.of("month", month, "imports", 0, "stockEom", 50, "actualSales", 0);
            case "2027-03", "2027-04" -> Map.of("month", month, "imports", 0, "stockEom", 50,
                    "usedMonthlySales", 0, "stockBasis", "estimated");
            case "2026-12" -> Map.of("month", month, "imports", 0, "actualSales", 0, "openingStock", 47, "stockEom", 50,
                    "stockBasis", "estimated", "sheetOffset", 0, "offset", 3, "offsetOverride", 3, "usedMonthlySales", 50);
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
        var first = YearMonth.parse("2026-07");
        var last = YearMonth.parse("2027-10");
        var from = YearMonth.parse(query.getOrDefault("from", "2026-09"));
        var end = query.containsKey("from") ? from.plusMonths(6) : YearMonth.parse("2027-06");
        var to = YearMonth.parse(query.getOrDefault("to", (end.isAfter(last) ? last : end).toString()));
        if (from.isBefore(first) || to.isAfter(last) || from.isAfter(to)) {
            throw new IllegalArgumentException("Invalid requested range " + from + " through " + to);
        }
        var months = new ArrayList<Map<String, Object>>();
        var trimmer = new ArrayList<Map<String, Object>>();
        var shaver = new ArrayList<Map<String, Object>>();
        var sheetShares = Map.of("2026-11", 0.95, "2026-12", 0.95, "2027-01", 0.1734, "2027-04", 0.0, "2027-06", 0.14);
        for (var month = from; !month.isAfter(to); month = month.plusMonths(1)) {
            var key = month.toString();
            int marketUnits = switch (key) {
                case "2026-08", "2027-03" -> 0;
                case "2026-11" -> 90;
                case "2026-12" -> 200;
                case "2027-01" -> 161;
                case "2027-02" -> 162;
                default -> 100;
            };
            months.add(sheetShares.containsKey(key)
                    ? Map.of("month", key, "marketUnits", marketUnits, "sheetMarketShare", sheetShares.get(key))
                    : Map.of("month", key, "marketUnits", marketUnits));
            var point = new LinkedHashMap<String, Object>();
            point.put("month", key);
            point.put("salesBasis", month.isBefore(YearMonth.parse("2026-12")) ? "finalized" : "market_trend");
            point.put("projectedSales", 30);
            point.put("usedMonthlySales", key.equals("2026-11") ? 27 : 30);
            point.put("baseMonthlySales", key.equals("2026-11") ? 27 : 30);
            if (key.equals("2027-01")) {
                point.put("baseMonthlySales", 25);
                point.put("salesAdjustment", 5);
            }
            if (key.equals("2027-04")) {
                point.put("usedMonthlySales", 0);
                point.put("baseMonthlySales", 0);
                point.put("projectedSales", 0);
            }
            point.put("stockBasis", "estimated");
            if (key.equals("2026-11")) point.put("actualSales", 27);
            if (key.equals("2026-07") || key.equals("2026-08")) point.put("actualSales", 5);
            if (key.equals("2026-10") || key.equals("2026-09")) point.put("actualSales", 0);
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
                if (salesState.fixed == null) {
                    point.put("forecastFormula", Map.of("sales", 27, "multiplier", marketUnits, "divisor", 90, "minimum", 20));
                }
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
                case "2027-01" -> point.put("stockEom", 4.5);
                case "2027-02" -> point.put("stockEom", 0);
                case "2027-03" -> point.put("stockEom", -4.5);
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
                Map.entry("asOf", "2026-12-03"), Map.entry("coverageStart", "2026-07-14"),
                Map.entry("months", months), Map.entry("products", products)));
    }
}
