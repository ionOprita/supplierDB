package ro.sellfluence.app;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.microsoft.playwright.Browser;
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
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.format.TextStyle;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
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
    private static final String CENTRALIZER = "/private/stocuri-centralizator";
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
            var page = browser.newPage(new Browser.NewPageOptions().setHasTouch(true));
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
                } else if (path.equals(REPORT + "/shipments/options")) {
                    route.fulfill(response.setContentType("application/json").setBody("[]"));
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
                        var reference = payload.has("reference") && !payload.get("reference").isJsonNull() ? payload.get("reference").getAsString() : "56";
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
            page.addInitScript("localStorage.setItem('stocuri.categories.summaryExpanded', 'false')");
            page.navigate("https://stock.test" + PAGE);
            assertThat(page.locator("#scFrom")).hasValue("2026-09");
            assertThat(page.locator("#scTo")).hasValue("2027-06");
            assertThat(page.locator(".sc-controls").getByText("Perioadă", new Locator.GetByTextOptions().setExact(true))).isHidden();
            assertThat(page.locator("#scView, #scSummaryToggle, .sc-sheet, .sc-help")).hasCount(0);
            assertThat(cell(page, "PNK1", "2027-06", "stockEom")).isVisible();
            var incoming = cell(page, "PNK1", "2027-05", "stockEom");
            assertThat(incoming).hasAttribute("data-import", "true");
            assertThat(incoming).containsText("Import 50 buc.");
            assertThat(page.locator("thead th[data-month]")).hasCount(10);
            var arrivalMonth = page.locator("thead th[data-month='2027-05']");
            assertThat(arrivalMonth.locator("small")).hasText("+50 buc.");
            assertThat(arrivalMonth.locator("small")).hasAttribute("title", Pattern.compile("Importuri în lună"));
            assertThat(page.locator("thead")).not().containsText("Import");
            assertThat(page.locator("thead th[data-month='2027-04']")).hasText("aprilie 2027");
            assertThat(page.locator("#scProducts")).not().containsText("Import 0 buc.");
            assertStockColours(page, arrivalMonth);
            var noImport = cell(page, "PNK2", "2027-05", "stockEom");
            assertNull(noImport.getAttribute("data-import"));
            assertThat(noImport.locator(".sc-import-details")).hasCount(0);
            assertThat(cell(page, "PNK1", "2027-02", "stockEom")).hasAttribute("data-stock-state", "depleted");
            assertThat(cell(page, "PNK1", "2027-03", "stockEom")).hasAttribute("data-stock-state", "deficit");
            assertThat(cell(page, "PNK1", "2027-04", "stockEom")).hasAttribute("data-stock-state", "unknown");
            cell(page, "PNK1", "2027-04", "stockEom").locator("button.sc-stock-value").click();
            assertThat(page.locator("#scActionClosing")).isHidden();
            assertThat(page.locator("#scActionForecast")).isVisible();
            assertThat(page.locator("#scActionCorrection")).isHidden();
            assertThat(stockImportActions(page)).hasText(new String[]{"Adaugă import"});
            page.keyboard().press("Escape");
            assertThat(page.locator("#scActionsDialog")).isHidden();
            assertThat(cell(page, "PNK1", "2027-04", "stockEom").locator("button.sc-stock-value")).isFocused();
            assertThat(cell(page, "PNK2", "2027-02", "stockEom")).hasAttribute("data-stock-state", "available");

            assertSalesOnlyEditor(page, "2026-12");
            var sales = cell(page, "PNK1", "2026-12", "stockEom");
            assertStockHover(sales, "Vânzări finalizate eMAG · 20 buc.", "Vânzări estimate · 60 buc.");
            assertStockHover(cell(page, "PNK2", "2026-09", "stockEom"), "Vânzări finalizate eMAG · —");
            assertThat(cell(page, "PNK1", "2027-01", "stockEom").locator(".sc-stock-value"))
                    .not().hasAttribute("title", Pattern.compile("Vânzări finalizate"));
            assertCategoryIndicators(page);
            assertThat(sales.locator(".sc-stock-value")).hasAttribute("title", Pattern.compile("27 × 200 / 90"));
            assertStockHover(cell(page, "PNK2", "2027-01", "stockEom"), "Vânzări estimate · 40 buc.");
            assertStockHover(cell(page, "PNK2", "2027-02", "stockEom"), "Vânzări estimate · 41 buc.");
            var missingForecast = cell(page, "PNK2", "2027-06", "stockEom");
            assertStockHover(missingForecast, "Vânzări estimate · —");
            chooseAction(page, missingForecast, "#scActionForecast");
            assertThat(page.locator("#scForecastQty")).hasValue("");
            page.locator("#scForecastQty").fill("0");
            assertThat(page.locator("#scForecastSave")).isEnabled();
            page.locator("#scForecastCancel").click();
            showReceipts(incoming);
            var editImport = incoming.locator(".sc-receipt-base");
            assertThat(editImport).hasText("Modifică importul · 50 buc.");
            editImport.click();
            assertThat(page.locator("#scImportTitle")).hasText("Modifică importul");
            assertThat(page.locator("#scImportQty")).hasValue("50");
            page.locator("#scImportQty").fill("0");
            page.locator("#scImportSave").click();
            assertThat(incoming).hasAttribute("data-stock-state", "deficit");
            assertEquals("PNK1", planned.get().get("pnk").getAsString());
            assertEquals("2027-05", planned.get().get("month").getAsString());
            assertEquals(0, planned.get().get("plannedImports").getAsInt());
            assertNull(incoming.getAttribute("data-import"));
            assertThat(incoming.locator("summary")).hasText("Import");
            assertThat(arrivalMonth).hasText("mai 2027");
            assertThat(cell(page, "PNK1", "2027-06", "stockEom")).hasAttribute("data-stock-state", "deficit");
            assertThat(cell(page, "PNK2", "2027-05", "stockEom")).hasAttribute("data-stock-state", "available");
            openZeroImport(page, incoming);
            conflict.set(true);
            page.locator("#scImportQty").fill("28");
            page.locator("#scImportSave").click();
            assertThat(page.locator("#scImportMessage")).containsText("modificată între timp");
            assertThat(page.locator("#scImportQty")).hasValue("28");
            assertThat(page.locator("#scImportSave")).isDisabled();
            page.locator("#scImportReload").click();
            openZeroImport(page, incoming);
            page.locator("#scImportReset").click();
            assertThat(incoming).hasAttribute("data-import", "true");
            assertTrue(planned.get().get("plannedImports").isJsonNull());
            assertThat(cell(page, "PNK1", "2027-06", "stockEom")).hasAttribute("data-stock-state", "low");
            assertShipments(page, incoming, shipments);
            assertThat(arrivalMonth.locator("small")).hasText("+340 buc.");
            assertStockHover(cell(page, "PNK1", "2026-11", "stockEom"), "Vânzări finalizate eMAG · 27 buc.");
            assertStockHover(cell(page, "PNK2", "2026-11", "stockEom"), "Vânzări finalizate eMAG · 0 buc.");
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
            assertThat(page.locator("#scSummaryToggle")).hasCount(0);
            assertThat(page.locator(".sc-totals")).isVisible();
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
            var mobileStock = sales.locator("button.sc-stock-value");
            mobileStock.tap();
            var actions = page.locator("#scActionsDialog");
            assertThat(actions).isVisible();
            assertThat(actions.locator("#scActionDetails")).containsText("Vânzări estimate · 60 buc.");
            assertEquals(true, actions.evaluate("""
                    dialog => { const r = dialog.getBoundingClientRect();
                        return r.left >= 0 && r.right <= innerWidth && dialog.scrollWidth <= dialog.clientWidth; }
                    """));
            page.locator("#scActionsCancel").tap();
            assertThat(mobileStock).isFocused();
        }
    }

    private static void chooseMonth(Page page, String selector, String value) {
        var input = page.locator(selector);
        input.fill(value);
        input.dispatchEvent("change");
        assertThat(input).hasValue(value);
    }

    private static void assertStockHover(Locator cell, String... details) {
        var stock = cell.locator(".sc-stock-value");
        stock.hover();
        for (String detail : details) {
            assertThat(cell.locator(".sc-stock-value[title*='" + detail + "']")).isVisible();
            assertThat(cell).not().containsText(detail);
        }
    }

    private static void chooseAction(Page page, Locator cell, String action) {
        cell.locator("button.sc-stock-value").click();
        page.locator(action).click();
    }

    private static void selectNewDossier(Page page) {
        var selector = page.locator("#scShipmentDossier");
        assertThat(selector.locator("option[value='new']")).hasCount(1);
        if (!"new".equals(selector.inputValue())) selector.selectOption("new");
    }

    private static Locator stockImportActions(Page page) {
        return page.locator("#scActionsDialog button:visible").filter(
                new Locator.FilterOptions().setHasText(Pattern.compile("import", Pattern.CASE_INSENSITIVE)));
    }

    private static void openZeroImport(Page page, Locator cell) {
        showReceipts(cell);
        var edit = cell.locator(".sc-receipt-base");
        assertThat(edit).hasText("Modifică importul");
        edit.click();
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

    private static void assertSingleView(Page page) {
        var product = cell(page, "PNK1", "2026-12", "stockEom");
        var productName = page.locator("tr:has(td[data-pnk='PNK1']) th[scope='row']");
        assertThat(page.locator("#scSummaryToggle")).hasCount(0);
        assertThat(page.locator(".sc-totals")).isVisible();
        assertThat(productName).containsText("Trimmer");
        assertThat(productName).containsText("PNK1");
        assertThat(productName).not().containsText("Sellfusion");
        assertThat(page.locator(".sc-legend li:visible"))
                .hasText(new String[]{"Intrare din import", "Stoc redus", "Stoc zero sau negativ"});
        assertThat(page.locator("#scProducts")).not().containsText(Pattern.compile("Vânzări (finalizate|estimate|corectate)"));
        assertThat(page.locator("#scProducts td > button:not(.sc-stock-value), #scProducts input")).hasCount(0);
        assertThat(product.locator("button")).hasCount(1);
        assertThat(page.locator("thead th[data-month='2027-05'] small")).hasText("+340 buc.");
        var arrival = cell(page, "PNK1", "2027-05", "stockEom");
        showReceipts(arrival);
        assertThat(arrival.locator(".sc-receipt-base")).hasText("Modifică importul");
        assertThat(arrival.locator(".sc-import-details a")).containsText("340 buc.");

        chooseMonth(page, "#scFrom", "2026-10");
        page.reload();
        assertThat(product).isVisible();
        assertThat(page.locator(".sc-totals")).isVisible();
        assertStockHover(product, "Vânzări finalizate eMAG · 20 buc.", "Vânzări estimate · 63 buc.");
    }

    private static void showReceipts(Locator cell) {
        var details = cell.locator(".sc-import-details");
        if (details.getAttribute("open") == null) details.locator("summary").click();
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
        var importsHtml = new StringOutput();
        Server.createJteEngine().render("importuri.jte", Map.of(
                "userName","Ana","userRole","user","pageTitle","Importuri"), importsHtml);
        var centralizerHtml = new StringOutput();
        Server.createJteEngine().render("stocuri-centralizator.jte", Map.of(
                "userName","Ana","userRole","user","pageTitle",Server.toPageTitle("stocuri-centralizator")), centralizerHtml);
        try (var playwright = Playwright.create(); var browser = playwright.chromium().launch()) {
            var page = browser.newPage();
            page.setDefaultTimeout(5000);
            page.onDialog(Dialog::accept);
            page.setExtraHTTPHeaders(Map.of("X-Test-Role", "employee"));
            page.route("**/*", route -> {
                var path = URI.create(route.request().url()).getPath();
                if (path.equals(PAGE)) {
                    route.fulfill(new Route.FulfillOptions().setContentType("text/html").setBody(html.toString()));
                } else if (path.equals("/private/importuri")) {
                    route.fulfill(new Route.FulfillOptions().setContentType("text/html").setBody(importsHtml.toString()));
                } else if (path.equals(CENTRALIZER)) {
                    route.fulfill(new Route.FulfillOptions().setContentType("text/html").setBody(centralizerHtml.toString()));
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
            var number = stock.locator("button.sc-stock-value");
            var quantity = page.locator("#scClosingQty");
            var save = page.locator("#scClosingSave");
            assertThat(number).hasText("812");
            assertThat(stock.locator(".stock-forecast-chip")).isVisible();
            assertStockHover(stock, "Încredere în estimare");
            number.press("Enter");
            assertThat(page.locator("#scActionsDialog")).isVisible();
            page.locator("#scActionClosing").click();
            assertThat(quantity).hasValue("812");
            quantity.fill("800");
            save.click();
            assertThat(number).hasText("800");
            var total = page.locator(".sc-totals [data-metric='stockEom'][data-month='" + future + "']");
            assertThat(total.locator(".sc-stock-value")).hasText("847");
            assertThat(total.locator("button")).hasCount(0);

            verifyCentralizerInBrowser(page, current, sql);
            assertThat(stock.locator(".sc-import-details")).hasCount(0);
            chooseAction(page, stock, "#scActionShipment");
            selectNewDossier(page);
            page.locator("#scShipmentQty").fill("10");
            page.locator("#scShipmentSave").click();
            assertThat(number).hasText("810");
            assertThat(stock.locator(".sc-receipt")).hasText("Import 10 buc.");
            showReceipts(stock);
            assertThat(stock.locator(".sc-receipt-base")).hasCount(0);
            assertThat(stock.locator(".sc-import-details a")).containsText("10 buc.");
            assertThat(cell(page, "B1", following.toString(), "stockEom").locator(".sc-stock-value")).hasText("810");
            chooseAction(page, stock, "#scActionClosing");
            quantity.fill("805");
            save.click();
            assertThat(number).hasText("805");
            chooseAction(page, stock, "#scActionClosing");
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

            var historicCell = cell(page, "B2", past.toString(), "stockEom");
            var historic = historicCell.locator("button.sc-stock-value");
            assertThat(historic).hasText("47");
            chooseAction(page, historicCell, "#scActionClosing");
            quantity.fill("45");
            save.click();
            assertThat(historic).hasText("45");
            sql.execute("UPDATE stock_category SET source=jsonb_set(source, "
                    + "'{products,1,months," + past + ",imports}', '10'::jsonb) WHERE vendor_group='S' AND sheet_id=90");
            page.reload();
            assertThat(historic).hasText("55");
            assertThat(cell(page, "B2", current.toString(), "stockEom").locator(".sc-stock-value")).hasText("55");
            chooseAction(page, historicCell, "#scActionClosing");
            page.locator("#scClosingReset").click();
            assertThat(historic).hasText("47");
            showReceipts(historicCell);
            assertThat(historicCell.locator(".sc-receipt-add")).hasCount(0);
            historicCell.locator(".sc-receipt-base").click();
            assertThat(page.locator("#scImportQty")).hasValue("10");
            page.locator("#scImportCancel").click();
            var zeroCell = cell(page, "B3", future.toString(), "stockEom");
            var zero = zeroCell.locator("button.sc-stock-value");
            assertThat(zero).hasText("0");
            chooseAction(page, zeroCell, "#scActionClosing");
            quantity.fill("1");
            save.click();
            assertThat(zero).hasText("1");
            verifyForecastInBrowser(page, current);
            verifyForecastInBrowser(page, future);
            sql.execute("UPDATE stock_category SET source=jsonb_set(source, "
                    + "'{products,2,months," + current + "}', '{\"imports\":504}'::jsonb) WHERE vendor_group='S' AND sheet_id=90");
            var manualDossier = UUID.randomUUID();
            sql.execute("""
                    INSERT INTO stock_import(id, vendor_group, revision, fields, units)
                        VALUES ('%s','S',1,'{"reference":"Manual100"}',100);
                    INSERT INTO stock_import_line(import_id,position,model,pnk,quantity,unit_usd)
                        VALUES ('%s',0,'Trimmer','B1',100,2.32)
                    """.formatted(manualDossier, manualDossier));
            page.reload();
            verifyCurrentReceiptsInBrowser(page, current, manualDossier);
        }
    }

    private static void verifyCentralizerInBrowser(Page page, YearMonth current, Statement sql) throws Exception {
        var future = current.plusMonths(1);
        var julyScenario = current.plusMonths(7);
        var dossier = UUID.randomUUID();
        sql.execute("""
                INSERT INTO stock_category VALUES ('K',91,'Accesorii',2,'{
                    "firstMonth":"%s","lastMonth":"%s","startAfterDays":5,"delayDays":0,"marketUnits":{},
                    "transportSettings":{"airMonths":3,"seaMonths":6,"airDays":12,"railDays":42,"seaDays":90},
                    "products":[{"name":"Perie","pnk":"K1","months":{"%s":{"openingStock":10}}},
                        {"name":"HGMIG-U01","pnk":"DJ6JYWYBM","months":{"%s":{"openingStock":62},"%s":{"imports":504}}},
                        {"name":"HGMIG-P01","pnk":"D96JYWYBM","months":{"%s":{"openingStock":30}}},
                        {"name":"Fără inventar","pnk":"K2","months":{}}]}');
                INSERT INTO product(vendor,emag_pnk,continue_to_sell) VALUES (2,'DJ6JYWYBM',true),(2,'D96JYWYBM',true);
                INSERT INTO stock_category_observation (vendor_group,sheet_id,pnk,month,revision,forecast_override,forecast_by,forecast_at)
                    VALUES ('K',91,'K1','%s',1,0,'Ana',CURRENT_TIMESTAMP),
                           ('K',91,'K1','%s',1,%d,'Ana',CURRENT_TIMESTAMP);
                INSERT INTO stock_import(id,vendor_group,revision,fields,units)
                    VALUES ('%s','K',1,'{"reference":"Perii","arrivalDate":"%s"}',25);
                INSERT INTO stock_import_line(import_id,position,model,pnk,quantity)
                    VALUES ('%s',0,'Perie','K1',25);
                INSERT INTO stock_category_shipment(request_id,import_id,vendor_group,sheet_id,month,pnk,requested_quantity,created_by)
                    VALUES (gen_random_uuid(),'%s','K',91,'%s','K1',25,'Ana');
                """.formatted(current, current.plusMonths(12), current, current, julyScenario, current,
                current.atDay(1), future.atDay(1), future.lengthOfMonth(),
                dossier, future.atDay(20), dossier, dossier, future.atDay(1)));
        // The first drill can run out on day 9 if its 504 units arrive late, or day 4 three months later.
        // The second drill closes below zero in the SEA month.
        try (var insert = sql.getConnection().prepareStatement("""
                INSERT INTO stock_category_observation(vendor_group,sheet_id,pnk,month,revision,forecast_override,forecast_by,forecast_at)
                VALUES ('K',91,?,?,1,?,'Ana',CURRENT_TIMESTAMP)
                """)) {
            for (int i = 0; i <= 12; i++) {
                var month = current.plusMonths(i);
                int units = switch (i) {
                    case 7 -> 7 * julyScenario.lengthOfMonth();
                    case 8 -> 100;
                    case 9 -> 62 + 504 - 7 * julyScenario.lengthOfMonth() - 100 - 10;
                    case 10 -> 3 * month.lengthOfMonth();
                    default -> 0;
                };
                insert.setObject(2, month.atDay(1));
                insert.setString(1, "DJ6JYWYBM");
                insert.setInt(3, units);
                insert.addBatch();
                insert.setString(1, "D96JYWYBM");
                insert.setInt(3, i == 3 || i == 6 ? 30 : 0);
                insert.addBatch();
            }
            insert.executeBatch();
        }

        var categoryUrl = page.url();
        page.locator("#appNavigation a[href='" + CENTRALIZER + "']").click();
        assertThat(page).hasTitle("Centralizator stoc");
        var table = page.locator("#centralizerTable");
        var estimateCell = table.locator("tr[data-pnk='B1'] td[data-month='" + future + "']");
        assertThat(estimateCell).hasText("800");
        assertThat(estimateCell.locator(".stock-forecast-dot")).isVisible();
        assertThat(estimateCell).hasAttribute("aria-description", Pattern.compile(".*Încredere în estimare.*", Pattern.DOTALL));
        assertThat(table.getByText("Cerere ridicată", new Locator.GetByTextOptions().setExact(true))).isVisible();
        page.locator("#centralizerGroup").selectOption("K");
        var row = table.locator("tr[data-pnk='K1']");
        assertThat(row.locator("td[data-status='date']")).hasAttribute("aria-description", Pattern.compile(".*10 .*", Pattern.DOTALL));
        assertThat(row.locator("td[data-month='" + future + "']")).hasText(String.valueOf(35 - future.lengthOfMonth()));
        var end = YearMonth.of(current.plusMonths(8).getYear(), 12);
        assertThat(row.locator("td[data-month]")).hasCount(Math.toIntExact(current.until(end, ChronoUnit.MONTHS) + 1));
        assertThat(table.locator("thead th[data-month]").last()).hasAttribute("data-month", end.toString());
        var today = LocalDate.now(ZoneId.of("Europe/Bucharest"));
        var air = today.plusMonths(3);
        var sea = today.plusMonths(6);
        var rail = air.plusDays(Math.round(ChronoUnit.DAYS.between(air, sea) * 30.0 / 78.0));
        for (var marker : Map.of("Azi", current, "AIR", YearMonth.from(air), "RAIL", YearMonth.from(rail),
                "SEA", YearMonth.from(sea), "BF", YearMonth.of(end.getYear(), 11)).entrySet()) {
            assertThat(table.locator("thead th[data-month='" + marker.getValue() + "'] [data-marker='" + marker.getKey() + "']")).isVisible();
        }
        var firstDrill = table.locator("tr[data-pnk='DJ6JYWYBM']");
        var secondDrill = table.locator("tr[data-pnk='D96JYWYBM']");
        var ro = Locale.forLanguageTag("ro");
        var shortage = firstDrill.locator("td[data-metric='depletionMonth']");
        var earlyMonth = julyScenario.getMonth().getDisplayName(TextStyle.FULL, ro);
        var lateMonth = current.plusMonths(10).getMonth().getDisplayName(TextStyle.FULL, ro);
        assertThat(shortage).containsText(lateMonth);
        shortage.focus();
        assertThat(shortage).hasAttribute("aria-description", Pattern.compile(".*9 " + earlyMonth + ".*4 " + lateMonth + ".*", Pattern.DOTALL));
        assertThat(firstDrill.locator("td[data-attention='false']")).isEmpty();
        assertThat(secondDrill.locator("td[data-attention='true']")).containsText("⚑");
        assertThat(secondDrill.locator("td[data-metric='depletionMonth']")).containsText(sea.getMonth().getDisplayName(TextStyle.FULL, ro));
        assertThat(table.locator("tr[data-pnk='B1'], input, select, button, [contenteditable=true]")).hasCount(0);
        assertTransportColours(page, table, future);

        // Give AIR, RAIL and SEA the same order-to-stock date for this test group's next report.
        sql.execute("UPDATE stock_category SET source=jsonb_set(source,'{transportSettings,seaMonths}','3') WHERE vendor_group='K' AND sheet_id=91");
        page.reload();
        assertThat(page.locator("#centralizerGroup")).hasValue("K");
        var combined = table.locator("thead th[data-month='" + YearMonth.from(air) + "']");
        for (var marker : List.of("AIR", "RAIL", "SEA"))
            assertThat(combined.locator("[data-marker='" + marker + "']")).isVisible();
        assertThat(combined).hasCSS("background-color", "rgb(183, 183, 183)");
        assertThat(firstDrill.locator("td[data-month='" + YearMonth.from(air) + "']")).hasCSS("background-color", "rgb(183, 183, 183)");
        page.navigate(categoryUrl);
    }

    private static void assertTransportColours(Page page, Locator table, YearMonth unmarkedMonth) {
        var headerColours = Map.of("AIR", "rgb(172, 150, 131)", "RAIL", "rgb(244, 118, 126)", "SEA", "rgb(183, 183, 183)");
        var airBalance = "rgb(181, 162, 145)";
        for (var theme : List.of("light", "dark")) {
            page.locator("#appTheme").selectOption(theme);
            assertThat(page.locator("html")).hasAttribute("data-theme", theme);
            for (var marker : List.of("AIR", "RAIL", "SEA")) {
                var heading = table.locator("thead th:has([data-marker='" + marker + "'])");
                var monthCell = "td[data-month='" + heading.getAttribute("data-month") + "']";
                var bodyColour = marker.equals("AIR") ? airBalance : headerColours.get(marker);
                assertThat(heading).hasCSS("background-color", headerColours.get(marker));
                assertThat(table.locator("tr[data-pnk='DJ6JYWYBM'] " + monthCell)).hasCSS("background-color", bodyColour);
                var missing = table.locator("tr[data-pnk='K2'] " + monthCell);
                assertThat(missing).hasText("—");
                assertThat(missing).hasCSS("background-color", bodyColour);
                var balance = table.locator("tr[data-pnk='D96JYWYBM'] " + monthCell);
                if (marker.equals("SEA")) {
                    assertThat(balance).hasText("-30");
                    assertThat(balance).hasCSS("background-color", "rgb(153, 0, 0)");
                    assertThat(balance).hasCSS("color", "rgb(255, 255, 255)");
                } else {
                    assertThat(balance).hasText("0");
                    assertThat(balance).hasCSS("background-color", bodyColour);
                }
            }
            var regularCell = table.locator("tr[data-pnk='DJ6JYWYBM'] td[data-month='" + unmarkedMonth + "']");
            var regularFill = table.locator("tr[data-pnk='DJ6JYWYBM'] td[data-metric='depletionMonth']")
                    .evaluate("cell => getComputedStyle(cell).backgroundColor");
            assertThat(regularCell).hasCSS("background-color", (String) regularFill);
        }
        page.locator("#appTheme").selectOption("light");
    }

    private static void verifyCurrentReceiptsInBrowser(Page page, YearMonth current, UUID manualDossier) {
        var cell = cell(page, "B3", current.toString(), "stockEom");
        var receipt = cell.locator(".sc-receipt");
        assertThat(receipt).hasText("Import 504 buc.");
        showReceipts(cell);
        var edit = cell.locator(".sc-receipt-base");
        assertThat(edit).hasText("Modifică importul · 504 buc.");
        edit.click();
        assertThat(page.locator("#scImportTitle")).hasText("Modifică importul");
        var baseQuantity = page.locator("#scImportQty");
        assertThat(baseQuantity).hasValue("504");
        baseQuantity.fill("500");
        page.locator("#scImportSave").click();
        assertThat(receipt).hasText("Import 500 buc.");

        cell.locator("button.sc-stock-value").click();
        assertThat(stockImportActions(page)).hasText(new String[]{"Șterge import"});
        stockImportActions(page).click();
        page.locator("#scDeleteCancel").click();
        assertThat(receipt).hasText("Import 500 buc.");
        showReceipts(cell);
        assertThat(cell.locator(".sc-receipt-add")).hasCount(0);
        cell.locator(".sc-receipt-delete").click();
        page.locator("#scDeleteSave").click();
        assertThat(receipt).hasText("Import");

        chooseAction(page, cell, "#scActionShipment");
        var target = page.locator("#scShipmentDossier");
        selectNewDossier(page);
        page.locator("#scShipmentQty").fill("4");
        page.locator("#scShipmentSave").click();
        assertThat(receipt).hasText("Import 4 buc.");
        showReceipts(cell);
        var link = cell.locator(".sc-import-details a").getAttribute("href");
        assertTrue(link.endsWith("&pnk=B3"));
        var dossierId = link.substring(link.indexOf("import=") + 7, link.indexOf("&pnk="));
        var other = cell(page, "B2", current.toString(), "stockEom");
        chooseAction(page, other, "#scActionShipment");
        target.selectOption(dossierId);
        page.locator("#scShipmentQty").fill("11");
        page.locator("#scShipmentSave").click();
        assertThat(other.locator("summary")).hasText("Import 11 buc.");
        assertThat(receipt).hasText("Import 4 buc.");
        showReceipts(other);
        assertThat(other.locator(".sc-import-details a")).hasAttribute("href", link.replace("pnk=B3", "pnk=B2"));
        other.locator(".sc-receipt-delete").click();
        page.locator("#scDeleteSave").click();
        assertThat(other.locator("summary")).hasCount(0);
        assertThat(receipt).hasText("Import 4 buc.");

        var categoryUrl = page.url();
        page.navigate(URI.create(categoryUrl).resolve("/private/importuri?group=S&view=deleted").toString());
        var restore = page.locator("#deletedImportsList button[aria-label^='Restabilește produsul B2']");
        restore.click();
        assertThat(restore).hasCount(0);
        page.navigate(categoryUrl);
        assertThat(other.locator("summary")).hasText("Import 11 buc.");
        assertThat(receipt).hasText("Import 4 buc.");
        other.locator("button.sc-stock-value").click();
        assertThat(stockImportActions(page)).hasText(new String[]{"Șterge import"});
        page.locator("#scActionsCancel").click();

        var manualProduct = cell(page, "B1", current.toString(), "stockEom");
        chooseAction(page, manualProduct, "#scActionShipment");
        assertThat(target.locator("optgroup[label='Create azi'] option[value='" + manualDossier + "']")).hasCount(1);
        target.selectOption(manualDossier.toString());
        var quantity = page.locator("#scShipmentQty");
        assertThat(quantity).hasValue("100");
        assertThat(quantity).not().isEditable();
        page.locator("#scShipmentSave").click();
        assertThat(manualProduct.locator("summary")).hasText("Import 100 buc.");
    }

    private static void verifyForecastInBrowser(Page page, YearMonth month) {
        var cell = cell(page, "B2", month.toString(), "stockEom");
        var closing = cell.locator(".sc-stock-value");
        var following = cell(page, "B2", month.plusMonths(1).toString(), "stockEom").locator(".sc-stock-value");
        var quantity = page.locator("#scForecastQty");
        var reset = page.locator("#scForecastReset");
        assertStockHover(cell, "Vânzări estimate · 0 buc.");
        chooseAction(page, cell, "#scActionForecast");
        assertThat(reset).isHidden();
        quantity.fill("10");
        page.locator("#scForecastSave").click();
        assertStockHover(cell, "Vânzări estimate · 10 buc.");
        assertThat(closing).hasText("37");
        assertThat(following).hasText("27");
        page.reload();
        assertStockHover(cell, "Vânzări estimate · 10 buc.");
        assertThat(closing).hasText("37");
        chooseAction(page, cell, "#scActionForecast");
        assertThat(quantity).hasValue("10");
        reset.click();
        assertStockHover(cell, "Vânzări estimate · 0 buc.");
        assertThat(closing).hasText("47");
        assertThat(following).hasText("47");
    }

    private static void assertSalesCorrections(Page page, Locator sales, SalesState state) {
        var operation = page.locator("#scCorrectionOperation");
        var quantity = page.locator("#scCorrectionQty");
        var save = page.locator("#scCorrectionSave");
        var preview = page.locator("#scCorrectionPreview");

        chooseAction(page, sales, "#scActionCorrection");
        assertThat(page.locator("#scCorrectionContext")).containsText("decembrie");
        assertThat(page.locator("#scCorrectionDialog")).not().containsText("Estimare înainte de ajustare");
        assertThat(page.locator("#scCorrectionDialog")).not().containsText("Vânzări finalizate eMAG");
        operation.selectOption("adjust");
        quantity.fill("3");
        assertThat(preview).containsText("63");
        save.click();
        assertStockHover(sales, "Vânzări estimate · 63 buc.");
        assertStockHover(sales, "Vânzări finalizate eMAG · 20 buc.", "Estimare înainte de ajustare · 60 buc.");
        assertSingleView(page);

        chooseAction(page, sales, "#scActionCorrection");
        operation.selectOption("set");
        quantity.fill("47");
        save.click();
        assertStockHover(sales, "Vânzări estimate · 47 buc.");

        chooseAction(page, sales, "#scActionCorrection");
        operation.selectOption("adjust");
        quantity.fill("3");
        assertThat(preview).containsText("50");
        state.loseNextResponse = true;
        save.click();
        assertThat(save).isDisabled();
        page.locator("#scCorrectionReload").click();
        assertStockHover(sales, "Vânzări estimate · 50 buc.");
        assertEquals(3, state.adjustment);

        chooseAction(page, sales, "#scActionCorrection");
        operation.selectOption("adjust");
        assertThat(quantity).hasValue("");
        quantity.fill("2");
        save.click();
        assertStockHover(sales, "Vânzări estimate · 52 buc.");
        chooseAction(page, sales, "#scActionCorrection");
        page.locator("#scCorrectionReset").click();
        assertStockHover(sales, "Vânzări estimate · 60 buc.");
        assertThat(sales.locator(".sc-stock-value")).not().hasAttribute("title", Pattern.compile("Vânzări corectate"));
        assertStockHover(sales, "Vânzări finalizate eMAG · 20 buc.");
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
        var qty = page.locator("#scShipmentQty");
        var save = page.locator("#scShipmentSave");
        showReceipts(receipt);
        receipt.locator(".sc-receipt-delete").click();
        page.locator("#scDeleteSave").click();
        assertThat(receipt.locator("summary")).hasText("Import");
        chooseAction(page, receipt, "#scActionShipment");
        qty.fill("0");
        assertThat(save).isDisabled();
        qty.fill("350");
        page.locator("#scShipmentCancel").click();
        assertTrue(shipments.isEmpty());

        chooseAction(page, receipt, "#scActionShipment");
        assertThat(qty).hasValue("");
        assertThat(page.locator("#scShipmentReference")).hasValue("56");
        qty.fill("350");
        save.click();
        assertThat(page.locator("#scShipmentMessage")).containsText("Salvarea nu a fost confirmată");
        assertEquals(1, shipments.size());
        assertThat(qty).hasValue("350");
        save.click();
        assertThat(receipt.locator("summary")).hasText("Import 350 buc.");
        assertEquals(1, shipments.size());
        var savedReference = shipments.values().iterator().next().get("reference");
        assertTrue(savedReference == null || savedReference.isJsonNull());
        assertThat(page.locator("#scShipmentConfirmation a")).hasAttribute("href", "/private/importuri?group=S&import=" + shipments.keySet().iterator().next());
        showReceipts(receipt);
        assertThat(receipt.locator("a")).hasText("Modifică importul Transport · 350 buc.");
        assertThat(receipt.locator("a")).hasAttribute("href", "/private/importuri?group=S&import=" + shipments.keySet().iterator().next() + "&pnk=PNK1");
        assertThat(receipt.locator(".sc-receipt-add")).hasCount(0);
        receipt.locator("button.sc-stock-value").click();
        assertThat(stockImportActions(page)).hasText(new String[]{"Șterge import"});
        page.locator("#scActionsCancel").click();

        // Returning from the register can restore the grid from the browser's back/forward cache.
        shipments.values().iterator().next().addProperty("quantity", 340);
        page.evaluate("window.dispatchEvent(new PageTransitionEvent('pageshow', {persisted: true}))");
        assertThat(receipt.locator("summary")).hasText("Import 340 buc.");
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
            assertColour(mixed.locator(".sc-receipt"), "green");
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
        cell(page, "PNK2", month, "stockEom").locator("button.sc-stock-value").click();
        if (month.equals("2026-11")) {
            assertThat(page.locator("#scActionForecast")).isHidden();
            assertThat(stockImportActions(page)).hasCount(0);
        } else {
            assertThat(page.locator("#scActionForecast")).isVisible();
            assertThat(stockImportActions(page)).hasText(new String[]{"Adaugă import"});
        }
        assertThat(page.locator("#scActionClosing")).isVisible();
        page.locator("#scActionCorrection").click();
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
                point.put("shipments", shipments.entrySet().stream().map(e -> Map.of("id", e.getKey(), "title", "Transport", "revision", 1,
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
