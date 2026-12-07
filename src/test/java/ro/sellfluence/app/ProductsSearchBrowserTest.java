package ro.sellfluence.app;

import com.google.gson.JsonParser;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.Route;
import gg.jte.output.StringOutput;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import ro.sellfluence.app.Server.ProductFormField;
import ro.sellfluence.app.Server.ProductTableRow;
import ro.sellfluence.db.Vendor;

import java.net.URI;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;

@EnabledIfSystemProperty(named = "products.browser", matches = "true")
class ProductsSearchBrowserTest {
    @Test
    void searchesIdentifiersAndSavesChangesEvenAfterFilteringTheEditedRowOut() {
        var north = new Vendor(UUID.randomUUID(), "North", false, null, null, null);
        var south = new Vendor(UUID.randomUUID(), "South", false, null, null, null);
        var fields = List.of("name", "pnk", "productCode", "ean", "supplierProductCode", "vendor", "model").stream()
                .map(key -> new ProductFormField(key, key, key.equals("vendor") ? "vendor" : "text",
                        key.equals("productCode") || key.equals("name"))).toList();
        var drill = new ProductTableRow("SKU-41", north.name(), Map.of(
                "name", "Șurubelniță", "pnk", "PNK-27", "productCode", "SKU-41", "ean", "0000123456789",
                "supplierProductCode", "FACT-83", "model", "Excluded-model", "vendor", north.id().toString()));
        var tape = new ProductTableRow("SKU-52", south.name(), Map.of(
                "name", "Bandă", "pnk", "PNK-99", "productCode", "SKU-52", "ean", "9123456789012",
                "supplierProductCode", "FACT-94", "vendor", south.id().toString()));
        var html = new StringOutput();
        Server.createJteEngine().render("products.jte", Map.of(
                "userName", "Employee", "userRole", "user", "pageTitle", "Products", "message", "",
                "products", List.of(drill, tape), "fields", fields, "blankValues", Map.of(),
                "vendors", List.of(north, south), "brands", List.of()), html);

        try (var playwright = Playwright.create(); var browser = playwright.chromium().launch()) {
            var page = browser.newPage();
            page.setDefaultTimeout(5000);
            page.route("**/*", route -> {
                var path = URI.create(route.request().url()).getPath();
                var response = new Route.FulfillOptions();
                if (path.equals("/private/products")) {
                    route.fulfill(response.setContentType("text/html").setBody(html.toString()));
                } else if (path.equals("/private/products/save")) {
                    route.fulfill(response.setContentType("application/json").setBody("{\"message\":\"Saved\"}"));
                } else if (path.startsWith("/js/") || path.startsWith("/img/") || path.endsWith(".css")) {
                    route.fulfill(response.setPath(Path.of("src/main/resources/static").resolve(path.substring(1))));
                } else {
                    route.fulfill(response.setStatus(404).setBody(""));
                }
            });
            page.navigate("http://products.test/private/products");
            var search = page.locator("#productSearch");
            var vendor = page.locator("#productVendorFilterSelect");
            var first = page.locator("#productsBody [data-product-code='SKU-41']");
            var second = page.locator("#productsBody [data-product-code='SKU-52']");
            var empty = page.locator("#productsNoRows");

            for (var query : List.of("  SURUBELNITA  ", "nk-27", "ku-41", "0000123", "act-83")) {
                search.fill(query);
                assertThat(first).isVisible();
                assertThat(second).isHidden();
            }
            search.fill("Excluded-model");
            assertThat(empty).isVisible();
            search.fill("   ");
            assertThat(first).isVisible();
            assertThat(second).isVisible();

            vendor.selectOption("South");
            search.fill("surubel");
            assertThat(empty).isVisible();
            search.fill("");
            assertThat(second).isVisible();
            assertThat(first).isHidden();
            search.fill("surubel");
            vendor.selectOption("North");
            assertThat(first).isVisible();
            var name = first.locator("[data-field='name']");
            name.fill("Daltă nouă");
            assertThat(name).isFocused();
            assertThat(first).isVisible();
            search.fill("dalta");
            assertThat(first).isVisible();
            search.fill("surubel");
            assertThat(first).isHidden();
            assertThat(empty).isVisible();

            page.locator("#addProductRowButton").click();
            var added = page.locator("#productsBody [data-new-row='true']");
            assertThat(added).isVisible();
            assertThat(empty).isHidden();
            added.locator("[data-field='productCode']").fill("SKU-NEW");
            added.locator("[data-field='name']").fill("Burghiu");
            page.locator("#reviewProductChangesButton").click();
            assertThat(page.locator("#productReviewChangesBody")).containsText("Daltă nouă");
            var saved = page.waitForRequest("**/private/products/save", () -> page.locator("#saveProductChangesButton").click());
            assertEquals("POST", saved.method());
            var rows = JsonParser.parseString(saved.postData()).getAsJsonObject().getAsJsonArray("rows");
            assertEquals(2, rows.size());
            var update = rows.get(0).getAsJsonObject();
            assertEquals("update", update.get("mode").getAsString());
            assertEquals("SKU-41", update.get("productCode").getAsString());
            assertEquals("Daltă nouă", update.getAsJsonObject("values").get("name").getAsString());
            var insert = rows.get(1).getAsJsonObject();
            assertEquals("insert", insert.get("mode").getAsString());
            assertEquals("SKU-NEW", insert.getAsJsonObject("values").get("productCode").getAsString());
        }
    }
}
