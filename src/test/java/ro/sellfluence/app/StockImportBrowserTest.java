package ro.sellfluence.app;

import com.google.gson.Gson;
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

import ro.sellfluence.db.StockImport.Document;
import ro.sellfluence.db.StockImport.Line;
import ro.sellfluence.db.StockImport.Stored;
import ro.sellfluence.db.StockImportCosts;

import java.math.BigDecimal;
import java.net.URI;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat;
import static org.junit.jupiter.api.Assertions.*;

/** Run with -DstockImports.browser=true when the local Playwright Chromium runtime is available. */
@EnabledIfSystemProperty(named = "stockImports.browser", matches = "true")
class StockImportBrowserTest {
    private static final String BASE = "https://stock.test";
    private static final String ID = "e8038aae-0481-4756-951b-6d534be5aa05";
    private static final Gson JSON = new Gson();

    @Test
    void fileStateFollowsTheEditedAndSavedRevision() {
        var html = new StringOutput();
        Server.createJteEngine().render("importuri.jte", Map.of("userName", "Ana", "userRole", "user", "pageTitle", "Importuri"), html);
        var fields = Map.of("reference", "50A", "sellingCompany", "Sellfusion SRL", "status", "Livrat",
                "orderDate", "2026-10-01", "arrivalDate", "2026-10-15", "method", "AIR",
                "purchaseRate", "5", "freightRon", "10", "vatRate", "0.21");
        var line = new Line("ABC", "Generator", "PNK1", BigDecimal.TEN, BigDecimal.ONE,
                BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ZERO);
        var saved = new AtomicReference<>(new Document(UUID.fromString(ID), 4, fields,
                List.of(line), List.of(), List.of(), List.of()));
        try (var playwright = Playwright.create(); var browser = playwright.chromium().launch()) {
            var page = browser.newPage();
            page.setDefaultTimeout(5000);
            route(page, html.toString(), saved);
            var closed = new AtomicBoolean();
            page.route("**/S/imports/" + ID + "**", route -> {
                var request = route.request();
                var doc = saved.get();
                if (request.method().equals("POST")) {
                    var revision = JsonParser.parseString(request.postData()).getAsJsonObject().get("revision");
                    assertEquals(doc.revision(), revision.getAsLong());
                    closed.set(request.url().endsWith("/finalize"));
                    saved.set(doc.version(doc.id(), doc.revision() + 1));
                } else if (request.method().equals("PUT")) {
                    saved.set(JSON.fromJson(request.postData(), Document.class).version(doc.id(), doc.revision() + 1));
                }
                var calculation = JSON.toJsonTree(StockImportCosts.calculate(saved.get())).getAsJsonObject();
                if (closed.get()) {
                    calculation.add("workflow", JSON.toJsonTree(Map.of("state", "finalized", "missing", List.of(),
                            "finalizedBy", "Ana", "finalizedAt", "2026-12-03T08:30:00Z")));
                }
                route.fulfill(new Route.FulfillOptions().setContentType("application/json").setBody(
                        JSON.toJson(Map.of("document", saved.get(), "calculation", calculation, "plannedMonth", "2026-10"))));
            });
            page.navigate(BASE + "/private/importuri?group=S");
            assertThat(page.locator("#importsRegister h2")).hasCount(0);
            page.locator("#importWorkflowFilter").selectOption("in_progress");
            page.getByText("Niciun import cu această stare pentru selecția curentă.").waitFor();
            page.locator("#importWorkflowFilter").selectOption("incomplete");
            page.getByText("Luna planificată · octombrie 2026").waitFor();
            page.getByText("Import 49A").click();
            assertThat(page.locator("#importState")).hasText("Livrat · Sosire planificată în octombrie 2026");
            var productionDays = page.locator(".imports-totals > div").filter(new Locator.FilterOptions().setHasText("Durată producție"));
            assertThat(productionDays).hasCount(0);
            page.getByLabel("Data expedierii").fill("2026-10-01");
            assertThat(productionDays).containsText("0 zile");
            var state = page.locator("#importWorkflow .imports-workflow-badge");
            assertThat(state).hasText("De completat");
            page.locator("summary", new Page.LocatorOptions().setHasText("Vamă și recepție")).click();
            page.getByText("Lipsește numărul NIR.").waitFor();
            var nir = page.getByLabel("Număr NIR", new Page.GetByLabelOptions().setExact(true));
            assertNotNull(nir.getAttribute("aria-describedby"));
            nir.fill("NIR-123");
            assertThat(state).hasText("De finalizat");
            assertFalse(page.locator("#transitionImport").isEnabled());
            assertThat(page.locator("#deleteImport")).isDisabled();
            page.locator("#saveImport").click();
            page.getByText("Salvat", new Page.GetByTextOptions().setExact(true)).waitFor();
            page.getByRole(com.microsoft.playwright.options.AriaRole.BUTTON, new Page.GetByRoleOptions().setName("Finalizează")).click();
            assertThat(state).hasText("Finalizat");
            assertEquals("2026-12-03T08:30:00Z", page.locator("#importConfirmation time").getAttribute("datetime"));
            assertTrue(page.locator("#importConfirmation").innerText().contains("Ana"));
            assertFalse(nir.isEnabled());
            assertTrue(page.locator("#saveImport").isHidden());
            assertThat(page.locator("#deleteImport")).isEnabled();
            page.navigate(BASE + "/private/importuri?group=S&import=" + ID + "&pnk=PNK1");
            var quantity = page.locator("details[data-key='products'] [name='quantity']");
            assertThat(quantity).isVisible();
            assertThat(quantity).isDisabled();
            page.locator("#transitionImport").click();
            assertThat(state).hasText("De finalizat");
            assertTrue(nir.isEnabled());
            assertEquals(7, saved.get().revision());
        }
    }

    @Test
    void categoryLinkOpensTheMatchingProductQuantity() {
        var html = new StringOutput();
        Server.createJteEngine().render("importuri.jte", Map.of("userName", "Ana", "userRole", "user", "pageTitle", "Importuri"), html);
        var other = new Line("B", "Alt model", "PNK2", BigDecimal.ONE, null, null, null, null, null);
        var first = new Line("A", "Model A", "PNK1", BigDecimal.TEN, null, null, null, null, null);
        var second = new Line("A", "Model A", "PNK1", BigDecimal.valueOf(6), null, null, null, null, null);
        var saved = new AtomicReference<>(new Document(UUID.fromString(ID), 1, Map.of("reference", "52"),
                List.of(other, first, second), List.of(), List.of(), List.of()));
        try (var playwright = Playwright.create(); var browser = playwright.chromium().launch()) {
            var page = browser.newPage();
            route(page, html.toString(), saved);
            var url = BASE + "/private/importuri?group=S&import=" + ID + "&pnk=";
            page.navigate(url + "PNK1");
            var quantities = page.locator("details[data-key='products'] [name='quantity']");
            assertThat(quantities.nth(1)).isFocused();
            assertThat(quantities.nth(1)).hasValue("10");
            assertThat(quantities.nth(2)).hasValue("6");
            assertThat(page.locator("#saveImport")).isDisabled();
            page.navigate(url + "ABSENT");
            assertThat(page.locator("#importEditor")).isVisible();
            assertThat(quantities.nth(0)).isHidden();
        }
    }

    @Test
    void trackingRequiresAnExplicitOptInAndDiscardsStaleDetailsWhenTheNumberChanges() {
        var html = new StringOutput();
        Server.createJteEngine().render("importuri.jte", Map.of("userName", "Ana", "userRole", "user", "pageTitle", "Importuri"), html);
        var saved = new AtomicReference<Document>();
        try (var playwright = Playwright.create(); var browser = playwright.chromium().launch()) {
            var page = browser.newPage();
            page.setDefaultTimeout(5000);
            route(page, html.toString(), saved);
            page.route("**/S/imports/" + ID, route -> {
                var doc = JSON.fromJson(route.request().postData(), Document.class);
                saved.set(doc.version(doc.id(), doc.revision() + 1));
                var body = JSON.toJsonTree(new Stored(saved.get(), StockImportCosts.calculate(saved.get()))).getAsJsonObject();
                if ("true".equals(doc.fields().get("trackingPilot"))) {
                    body.add("tracking", JSON.toJsonTree(Map.of("provider", "SHIPSGO", "kind", "CONTAINER", "number", "CSQU3054383",
                            "state", "ACTIVE", "etaFrom", "2027-01-03", "port", "Constanța")));
                }
                route.fulfill(new Route.FulfillOptions().setContentType("application/json").setBody(body.toString()));
            });
            page.navigate(BASE + "/private/importuri?group=S&import=new");
            page.getByLabel("Referință import").fill("Test maritim");
            var number = page.getByLabel("Număr de urmărire");
            var pilot = page.locator("[name=trackingPilot]");
            var detailsButton = page.locator("button[aria-controls=trackingDetail]");
            var link = page.locator(".imports-tracking a");
            number.fill("1z999aa10123456784");
            assertThat(link).hasAttribute("href", "https://www.ups.com/track?tracknum=1Z999AA10123456784");
            number.fill("00001234");
            assertThat(pilot).isDisabled();
            page.getByLabel("Tipul numărului").selectOption("AWB");
            assertThat(link).hasAttribute("href", "https://t.17track.net/en#nums=00001234");
            page.getByLabel("Tipul numărului").selectOption("");
            number.fill("csqu 305438-3");
            detailsButton.click();
            assertThat(page.locator("#trackingDetail")).containsText("Container · CSQU3054383");
            assertThat(link).isHidden();
            assertFalse(pilot.isChecked());
            page.locator("#saveImport").click();
            page.waitForURL("**/private/importuri?group=S&import=" + ID);
            assertNull(saved.get().fields().get("trackingPilot"));
            pilot.check();
            assertNull(saved.get().fields().get("trackingPilot"));
            page.locator("#saveImport").click();
            assertThat(page.locator("#importCosts")).containsText("ETA în port · Constanța");
            assertEquals("true", saved.get().fields().get("trackingPilot"));
            assertEquals("", page.getByLabel("Data livrării").inputValue());
            number.fill("ABC123\nDEF456");
            assertEquals("ABC123\nDEF456", number.inputValue());
            assertFalse(pilot.isChecked());
            assertThat(pilot).isDisabled();
            assertThat(detailsButton).isHidden();
            page.getByLabel("Link de urmărire").fill("https://forwarder.example/track/1");
            assertThat(link).hasAttribute("href", "https://forwarder.example/track/1");
            page.getByLabel("Data livrării").fill("2027-01-08");
            page.locator("#saveImport").click();
            assertThat(page.locator("#importSaveStatus")).hasText("Salvat");
            assertNull(saved.get().fields().get("trackingPilot"));
            assertEquals("2027-01-08", saved.get().fields().get("arrivalDate"));
            assertEquals("https://forwarder.example/track/1", saved.get().fields().get("trackingLink"));
            assertThat(page.locator("#importCosts")).not().containsText("ETA în port");
        }
    }

    @Test
    void employeesCanFindCreateAndEditCompanyScopedRecords() {
        var html = new StringOutput();
        Server.createJteEngine().render("importuri.jte", Map.of("userName", "Ana", "userRole", "user", "pageTitle", "Importuri"), html);
        var saved = new AtomicReference<Document>();
        try (var playwright = Playwright.create(); var browser = playwright.chromium().launch()) {
            var desktop = browser.newPage(new Browser.NewPageOptions().setViewportSize(1440, 1000));
            desktop.setDefaultTimeout(5000);
            route(desktop, html.toString(), saved);
            desktop.navigate(BASE + "/private/importuri?group=S");
            desktop.locator("#importSearch").fill("absent");
            desktop.getByText("Niciun import pentru această căutare.").waitFor();
            desktop.locator("#importSearch").fill("49");
            desktop.getByRole(com.microsoft.playwright.options.AriaRole.LINK,
                    new Page.GetByRoleOptions().setName("Import 49A")).waitFor();
            desktop.screenshot(new Page.ScreenshotOptions().setPath(Path.of("target/importuri-register-desktop.png")));
            desktop.locator("#newImport").click();
            assertThat(desktop.locator("[name='reference']")).hasValue("50");
            desktop.locator("[name='reference']").fill("50B");
            desktop.locator("[name='method']").selectOption("SEA");
            desktop.locator("summary", new Page.LocatorOptions().setHasText("Produse")).click();
            desktop.getByPlaceholder("Caută model, PNK sau cod produs").fill("ABC");
            desktop.getByRole(com.microsoft.playwright.options.AriaRole.BUTTON,
                    new Page.GetByRoleOptions().setName("Generator · ABC · PNK1")).click();
            desktop.locator("[name='quantity']").fill("5");
            desktop.locator("[name='unitUsd']").fill("0");
            desktop.getByText("Ambalare și coduri").click();
            assertEquals("2", desktop.locator("[name='piecesPerCarton']").inputValue());
            desktop.locator("[name='transitDays']").fill("99");
            desktop.locator("[name='method']").selectOption("AIR");
            assertEquals("", desktop.locator("[name='transitDays']").inputValue());
            desktop.getByText("Ambalare și coduri").click();
            assertEquals("4", desktop.locator("[name='piecesPerCarton']").inputValue());
            desktop.locator("#saveImport").click();
            desktop.waitForURL("**/private/importuri?group=S&import=" + ID);
            assertEquals("50B", saved.get().fields().get("reference"));
            assertEquals("0.21", saved.get().fields().get("vatRate"));
            assertEquals(0, saved.get().lines().getFirst().unitUsd().signum());
            desktop.locator("[name='model']").scrollIntoViewIfNeeded();
            desktop.screenshot(new Page.ScreenshotOptions().setPath(Path.of("target/importuri-editor-desktop.png")));
            desktop.locator("[name='reference']").fill("Modificare locală");
            desktop.locator("#saveImport").click();
            desktop.locator("#importSaveStatus a").waitFor();
            assertEquals("Modificare locală", desktop.locator("[name='reference']").inputValue());
            desktop.onDialog(Dialog::dismiss);
            desktop.locator("#importGroup").selectOption("K");
            assertEquals("S", desktop.locator("#importGroup").inputValue());
            assertTrue(desktop.url().contains("group=S"));

            var mobile = browser.newPage(new Browser.NewPageOptions().setViewportSize(390, 844).setIsMobile(true));
            route(mobile, html.toString(), saved);
            mobile.navigate(BASE + "/private/importuri?group=S&import=" + ID);
            mobile.locator("summary", new Page.LocatorOptions().setHasText("Produse")).click();
            mobile.locator("[name='model']").scrollIntoViewIfNeeded();
            assertEquals(true, mobile.evaluate("document.documentElement.scrollWidth <= window.innerWidth"));
            assertEquals(true, mobile.locator("[name='unitUsd']").evaluate("el => el.getBoundingClientRect().right <= window.innerWidth"));
            mobile.screenshot(new Page.ScreenshotOptions().setPath(Path.of("target/importuri-editor-mobile.png")));
            mobile.locator("#importGroup").selectOption("K");
            mobile.getByText("Această companie nu are încă importuri.").waitFor();
            assertTrue(mobile.url().endsWith("group=K"));
        }
    }

    @Test
    void retriesAnAutomaticNumberAndRestoresAnExplicitlyDeletedShipment() {
        var html = new StringOutput();
        Server.createJteEngine().render("importuri.jte", Map.of("userName", "Ana", "userRole", "user", "pageTitle", "Importuri"), html);
        var saved = new AtomicReference<Document>();
        var creationKey = new AtomicReference<UUID>();
        var deleted = new AtomicBoolean();
        var confirmDelete = new AtomicBoolean();
        try (var playwright = Playwright.create(); var browser = playwright.chromium().launch()) {
            var page = browser.newPage();
            page.setDefaultTimeout(5000);
            route(page, html.toString(), saved);
            page.onDialog(dialog -> {
                if (dialog.type().equals("beforeunload")) { dialog.accept(); return; }
                assertTrue(dialog.message().contains("importul 51 (100 buc.)"));
                if (confirmDelete.get()) dialog.accept(); else dialog.dismiss();
            });
            page.route("**/S/imports", route -> {
                if (!route.request().method().equals("POST")) { route.fallback(); return; }
                var doc = JSON.fromJson(route.request().postData(), Document.class);
                assertFalse(doc.fields().containsKey("reference"));
                var key = UUID.fromString(route.request().headers().get("idempotency-key"));
                if (creationKey.compareAndSet(null, key)) {
                    var fields = new HashMap<>(doc.fields());
                    fields.put("reference", "51");
                    saved.set(new Document(UUID.fromString(ID), 1, fields, doc.lines(), doc.transfers(), doc.taric(), doc.invoices()));
                    route.abort("connectionreset");
                } else {
                    assertEquals(creationKey.get(), key);
                    assertEquals(saved.get().lines(), doc.lines());
                    route.fulfill(new Route.FulfillOptions().setContentType("application/json")
                            .setBody(JSON.toJson(new Stored(saved.get(), StockImportCosts.calculate(saved.get())))));
                }
            });
            page.route("**/S/imports/" + ID + "/delete", route -> {
                assertEquals(1, JsonParser.parseString(route.request().postData()).getAsJsonObject().get("revision").getAsLong());
                deleted.set(true);
                route.fulfill(new Route.FulfillOptions().setContentType("application/json").setBody("{}"));
            });
            page.route("**/S/imports/deleted", route -> route.fulfill(new Route.FulfillOptions().setContentType("application/json")
                    .setBody(deleted.get() ? JSON.toJson(List.of(Map.of("id", ID, "reference", "51", "units", 100,
                            "deletedBy", "Ana", "deletedAt", "2026-12-07T08:30:00Z", "expiresAt", "2027-03-07T08:30:00Z",
                            "revision", 2))) : "[]")));
            page.route("**/S/imports/" + ID + "/restore", route -> {
                assertEquals(2, JsonParser.parseString(route.request().postData()).getAsJsonObject().get("revision").getAsLong());
                deleted.set(false);
                route.fulfill(new Route.FulfillOptions().setContentType("application/json")
                        .setBody(JSON.toJson(new Stored(saved.get(), StockImportCosts.calculate(saved.get())))));
            });

            page.navigate(BASE + "/private/importuri?group=S");
            page.locator("#deletedImportsLink").click();
            assertThat(page.locator("#deletedImportsList")).containsText("Nu există importuri șterse");
            page.locator("#backToImports").click();
            page.locator("#newImport").click();
            assertThat(page.getByLabel("Referință import")).hasValue("50");
            page.locator("summary", new Page.LocatorOptions().setHasText("Produse")).click();
            page.getByText("Adaugă produs manual").click();
            page.locator("[name='model']").fill("Trimmer 1.0");
            page.locator("[name='quantity']").fill("100");
            page.locator("#saveImport").click();
            assertThat(page.locator("#importSaveStatus")).containsText("Salvarea nu a fost confirmată");
            page.reload();
            assertThat(page.locator("#importSaveStatus")).containsText("Salvarea anterioară");
            page.locator("#saveImport").click();
            assertThat(page.locator("#importHeading")).hasText("Import 51");
            page.locator("#deleteImport").click();
            assertFalse(deleted.get());
            confirmDelete.set(true);
            page.locator("#deleteImport").click();
            assertThat(page.locator("#deletedImportsList")).containsText("Import 51");
            assertThat(page.locator("#deletedImportsList")).containsText("Ana");
            page.getByRole(com.microsoft.playwright.options.AriaRole.BUTTON,
                    new Page.GetByRoleOptions().setName("Restabilește importul 51")).click();
            assertThat(page.locator("#importNotice a")).hasAttribute("href", "/private/importuri?group=S&import=" + ID);
            assertThat(page.locator("#deletedImportsList")).containsText("Nu există importuri șterse");
        }
    }

    private static void route(Page page, String html, AtomicReference<Document> saved) {
        page.route("**/*", route -> {
            var request = route.request();
            String path = URI.create(request.url()).getPath();
            var response = new Route.FulfillOptions();
            if (path.equals("/private/importuri")) {
                route.fulfill(response.setContentType("text/html").setBody(html));
                return;
            }
            if (path.endsWith(".js") || path.endsWith(".css") || path.endsWith(".png")) {
                route.fulfill(response.setPath(Path.of("src/main/resources/static").resolve(path.substring(1))));
                return;
            }
            response.setContentType("application/json");
            String body = switch (path) {
                case "/app/stocuri/groups" -> """
                        [{"key":"S","companies":["Sellfusion SRL"]},{"key":"K","companies":["Koppel SRL"]}]
                        """;
                case "/app/stocuri/K/imports", "/app/stocuri/S/imports/deleted-products" -> "[]";
                case "/app/stocuri/S/imports/next-reference" -> "{\"reference\":\"50\"}";
                case "/app/stocuri/S/products" -> """
                        [{"productCode":"ABC","model":"Generator","pnk":"PNK1","dutyRate":"0.03",
                          "packing":{"SEA":{"piecesPerCarton":"2"},"AIR":{"piecesPerCarton":"4"}}}]
                        """;
                case "/app/stocuri/S/calculate" -> JSON.toJson(StockImportCosts.calculate(JSON.fromJson(request.postData(), Document.class)));
                case "/app/stocuri/S/imports" -> {
                    if (request.method().equals("GET")) yield """
                            [{"id":"%s","reference":"49A","sellingCompany":"Sellfusion SRL","status":"Livrat",
                              "workflow":{"state":"incomplete","missing":[]},"units":0,"plannedMonth":"2026-10"}]
                            """.formatted(ID);
                    var doc = JSON.fromJson(request.postData(), Document.class).version(UUID.fromString(ID), 1);
                    saved.set(doc);
                    yield JSON.toJson(new Stored(doc, StockImportCosts.calculate(doc)));
                }
                case "/app/stocuri/S/imports/" + ID -> {
                    if (request.method().equals("PUT")) {
                        response.setStatus(409);
                        yield "{\"error\":\"Alt utilizator a modificat acest import.\"}";
                    }
                    yield JSON.toJson(new Stored(saved.get(), StockImportCosts.calculate(saved.get())));
                }
                default -> { response.setStatus(404); yield "{}"; }
            };
            route.fulfill(response.setBody(body));
        });
    }
}
