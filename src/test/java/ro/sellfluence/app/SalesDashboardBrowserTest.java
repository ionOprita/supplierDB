package ro.sellfluence.app;

import com.google.gson.Gson;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.Route;
import gg.jte.output.StringOutput;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.net.URI;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@EnabledIfSystemProperty(named = "salesDashboard.browser", matches = "true")
class SalesDashboardBrowserTest {
    private static final String DASHBOARD = "/private/overview";
    private static final String REPORT = "/app/overview";
    private static final YearMonth CURRENT_MONTH = YearMonth.of(2026, 11);
    private static final LocalDate RANGE_START = LocalDate.of(2026, 10, 28);
    private static final LocalDate RANGE_END = LocalDate.of(2026, 11, 2);
    private static final String RANGE_QUERY = "from=" + RANGE_START + "&to=" + RANGE_END;
    private static final String NORTH = "company:North";
    private static final String SOUTH = "company:South";
    private static final Gson JSON = new Gson();

    @Test
    void filtersBothChartsIndependentlyAndChoosesAMonthFromTheCalendar() {
        var html = new StringOutput();
        Server.createJteEngine().render("overview.jte", Map.of(
                "userName", "Ana", "userRole", "user", "pageTitle", "Sales Dashboard"), html);

        try (var playwright = Playwright.create(); var browser = playwright.chromium().launch()) {
            var page = browser.newPage();
            var reportRequests = new ArrayList<String>();
            page.setDefaultTimeout(5000);
            page.onRequest(request -> {
                var uri = URI.create(request.url());
                if (REPORT.equals(uri.getPath())) reportRequests.add(uri.toString());
            });
            page.route("**/*", route -> respond(route, html.toString()));
            page.navigate("http://sales-dashboard.test" + DASHBOARD);
            assertThat(page.locator("#overviewStatus")).hasAttribute("data-state", "ready");

            assertProductFilters(page);
            assertCalendarPicker(page, reportRequests);
            assertCustomRange(page, reportRequests);
        }
    }

    private static void assertProductFilters(Page page) {
        var orders = page.locator("#overviewOrdersProduct");
        var returns = page.locator("#overviewReturnsProduct");
        var ordersTotal = page.locator("#overviewOrdersTotal");
        var returnsTotal = page.locator("#overviewReturnsTotal");
        assertThat(orders).hasValue("");
        assertThat(returns).hasValue("");
        assertThat(ordersTotal).hasText("39");
        assertThat(returnsTotal).hasText("9");

        orders.selectOption("PNK-CAMERA");
        assertThat(ordersTotal).hasText("10");
        assertThat(returnsTotal).hasText("9");
        assertThat(returns).hasValue("");
        assertEquals(List.of(List.of(4, 0), List.of(0, 6)),
                page.evalOnSelector("#overviewOrdersChart",
                        "canvas => Chart.getChart(canvas).data.datasets.map(series => series.data.slice(0, 2))"));

        returns.selectOption("PNK-BATTERY");
        assertThat(returnsTotal).hasText("1");
        assertThat(ordersTotal).hasText("10");
        assertThat(orders).hasValue("PNK-CAMERA");
        assertEquals(List.of(List.of(1, 0)),
                page.evalOnSelector("#overviewReturnsChart",
                        "canvas => Chart.getChart(canvas).data.datasets.map(series => series.data.slice(0, 2))"));

        page.locator("#overviewReturnsCompany").selectOption(NORTH);
        assertThat(returns).hasValue("");
        assertThat(returns.locator("option[value='PNK-BATTERY']")).hasCount(0);
        assertThat(returnsTotal).hasText("5");
        assertThat(orders).hasValue("PNK-CAMERA");
        assertThat(ordersTotal).hasText("10");
    }

    private static void assertCalendarPicker(Page page, List<String> reportRequests) {
        var month = page.locator("#overviewMonthSelect");
        var picker = page.locator("#overviewMonthPicker");
        var previousYear = page.locator("#overviewPreviousYear");
        var nextYear = page.locator("#overviewNextYear");
        var year = page.locator("#overviewPickerYear");
        var heading = page.locator("#overviewMonth");
        var ordersCompany = page.locator("#overviewOrdersCompany");
        var returnsCompany = page.locator("#overviewReturnsCompany");
        var ordersProduct = page.locator("#overviewOrdersProduct");
        var returnsProduct = page.locator("#overviewReturnsProduct");
        ordersCompany.selectOption(NORTH);
        returnsCompany.selectOption(SOUTH);
        returnsProduct.selectOption("PNK-BATTERY");

        assertThat(picker).isHidden();
        month.press("Enter");
        assertThat(picker).isVisible();
        assertThat(month).hasAttribute("aria-expanded", "true");
        assertThat(year).hasText("2026");
        assertThat(nextYear).isDisabled();
        assertThat(picker.locator("[data-month='2026-12']")).isDisabled();
        var selected = picker.locator("[data-month='2026-11']");
        assertThat(selected).isFocused();
        assertThat(selected).hasAttribute("aria-pressed", "true");
        assertThat(picker.locator("[data-month]")).hasCount(12);
        assertThat(picker.locator("[data-month]").first()).hasAttribute("data-month", "2026-01");
        assertThat(picker.locator("[data-month]").last()).hasAttribute("data-month", "2026-12");
        var triggerBounds = month.boundingBox();
        var pickerBounds = picker.boundingBox();
        assertTrue(triggerBounds.x < page.locator("#overviewRefresh").boundingBox().x);
        assertTrue(pickerBounds.y >= triggerBounds.y + triggerBounds.height - 1);
        assertTrue(pickerBounds.x <= triggerBounds.x && pickerBounds.x + pickerBounds.width >= triggerBounds.x);
        assertTrue(previousYear.boundingBox().x < year.boundingBox().x);
        assertTrue(year.boundingBox().x < nextYear.boundingBox().x);

        page.keyboard().press("Escape");
        assertThat(picker).isHidden();
        assertThat(month).isFocused();
        assertThat(month).hasAttribute("aria-expanded", "false");
        month.click();
        assertThat(picker).isVisible();
        heading.click();
        assertThat(picker).isHidden();

        month.click();
        previousYear.click();
        assertThat(year).hasText("2025");
        previousYear.click();
        assertThat(year).hasText("2024");
        nextYear.click();
        assertThat(year).hasText("2025");
        assertThat(heading).hasText("November 2026");
        assertEquals(1, reportRequests.size());

        selectMonth(page, "2025-02", () -> picker.locator("[data-month='2025-02']").press("Enter"));
        assertThat(picker).isHidden();
        assertThat(month).isFocused();
        assertThat(heading).hasText("February 2025");
        assertThat(ordersCompany).hasValue(NORTH);
        assertThat(ordersProduct).hasValue("PNK-CAMERA");
        assertThat(page.locator("#overviewOrdersTotal")).hasText("4");
        assertThat(returnsCompany).hasValue(SOUTH);
        assertThat(returnsProduct).hasValue("PNK-BATTERY");
        assertThat(page.locator("#overviewReturnsTotal")).hasText("1");
        assertEquals(2, reportRequests.size());

        month.click();
        assertThat(year).hasText("2025");
        assertThat(picker.locator("[data-month='2025-02']")).isFocused();
        page.keyboard().press("Escape");
    }

    private static void assertCustomRange(Page page, List<String> reportRequests) {
        int requestsBefore = reportRequests.size();
        var heading = page.locator("#overviewMonth");
        var range = page.locator("#overviewRangeSelect");
        var rangePicker = page.locator("#overviewRangePicker");
        var from = page.locator("#overviewRangeFrom");
        var to = page.locator("#overviewRangeTo");
        var apply = page.locator("#overviewRangeForm button[type='submit']");
        var ordersProduct = page.locator("#overviewOrdersProduct");
        var returnsProduct = page.locator("#overviewReturnsProduct");
        ordersProduct.selectOption("PNK-TRIPOD");

        assertThat(rangePicker).isHidden();
        range.click();
        assertThat(rangePicker).isVisible();
        from.fill(RANGE_START.toString());
        to.fill(RANGE_END.toString());
        assertThat(heading).hasText("February 2025");
        assertEquals(requestsBefore, reportRequests.size());
        selectReport(page, RANGE_QUERY, apply::click);

        assertThat(rangePicker).isHidden();
        assertThat(heading).hasText("Oct 28 – Nov 2, 2026");
        assertEquals(requestsBefore + 1, reportRequests.size());
        assertThat(page.locator("#overviewOrdersCompany")).hasValue(NORTH);
        assertThat(ordersProduct).hasValue("PNK-TRIPOD");
        assertThat(page.locator("#overviewReturnsCompany")).hasValue(SOUTH);
        assertThat(returnsProduct).hasValue("PNK-BATTERY");
        assertThat(page.locator("#overviewOrdersTotal")).hasText("10");
        assertThat(page.locator("#overviewReturnsTotal")).hasText("1");
        var dates = List.of("2026-10-28", "2026-10-29", "2026-10-30", "2026-10-31", "2026-11-01", "2026-11-02");
        assertEquals(dates, page.evalOnSelector("#overviewOrdersChart", "canvas => Chart.getChart(canvas).data.labels"));
        assertEquals(dates, page.evalOnSelector("#overviewReturnsChart", "canvas => Chart.getChart(canvas).data.labels"));
        assertEquals(List.of(0, 0, 0, 0, 0, 10), page.evalOnSelector("#overviewOrdersChart",
                "canvas => Chart.getChart(canvas).data.datasets[0].data"));
        assertEquals(List.of(1, 0, 0, 0, 0, 0), page.evalOnSelector("#overviewReturnsChart",
                "canvas => Chart.getChart(canvas).data.datasets[0].data"));

        page.locator("#overviewMonthSelect").click();
        var monthPicker = page.locator("#overviewMonthPicker");
        assertThat(page.locator("#overviewPickerYear")).hasText("2026");
        var november = monthPicker.locator("[data-month='2026-11']");
        assertThat(november).isFocused();
        assertThat(november).hasAttribute("aria-pressed", "false");
        selectMonth(page, CURRENT_MONTH.toString(), november::click);
        assertThat(heading).hasText("November 2026");
        assertThat(monthPicker).isHidden();
        assertThat(ordersProduct).hasValue("PNK-TRIPOD");
        assertThat(returnsProduct).hasValue("PNK-BATTERY");
        assertEquals(30, page.evalOnSelector("#overviewOrdersChart", "canvas => Chart.getChart(canvas).data.labels.length"));
        assertEquals(requestsBefore + 2, reportRequests.size());
    }

    private static void selectMonth(Page page, String month, Runnable select) {
        selectReport(page, "month=" + month, select);
    }

    private static void selectReport(Page page, String query, Runnable select) {
        page.waitForResponse(response -> response.url().endsWith(REPORT + "?" + query), select);
        assertThat(page.locator("#overviewStatus")).hasAttribute("data-state", "ready");
    }

    private static void respond(Route route, String html) {
        var uri = URI.create(route.request().url());
        var path = uri.getPath();
        var response = new Route.FulfillOptions();
        if (path.equals(DASHBOARD)) {
            route.fulfill(response.setContentType("text/html").setBody(html));
        } else if (path.equals(REPORT)) {
            var query = uri.getQuery();
            var data = RANGE_QUERY.equals(query) ? report("fromDate", RANGE_START, RANGE_END, 6)
                    : monthlyReport(query == null ? CURRENT_MONTH : YearMonth.parse(query.substring("month=".length())));
            route.fulfill(response.setContentType("application/json").setBody(JSON.toJson(data)));
        } else if (path.startsWith("/js/") || path.startsWith("/img/") || path.endsWith(".css")) {
            route.fulfill(response.setPath(Path.of("src/main/resources/static").resolve(path.substring(1))));
        } else {
            route.fulfill(response.setStatus(404).setBody(""));
        }
    }

    private static Map<String, Object> monthlyReport(YearMonth month) {
        var through = month.equals(CURRENT_MONTH) ? month.atDay(2) : month.atEndOfMonth();
        return report("month", month.atDay(1), through, 2);
    }

    private static Map<String, Object> report(String periodKey, LocalDate from, LocalDate through, int secondActivityDay) {
        var days = from.datesUntil(through.plusDays(1)).map(LocalDate::toString).toList();
        var period = periodKey.equals("month") ? YearMonth.from(from).toString() : from.toString();
        return Map.of(periodKey, period, "throughDate", through.toString(), "days", days,
                "companies", List.of(
                        Map.of("key", NORTH, "name", "North", "orders", daily(days.size(), secondActivityDay, 4, 10),
                                "returns", daily(days.size(), secondActivityDay, 1, 4)),
                        Map.of("key", SOUTH, "name", "South", "orders", daily(days.size(), secondActivityDay, 19, 6),
                                "returns", daily(days.size(), secondActivityDay, 2, 2))),
                "products", List.of(
                        Map.of("pnk", "PNK-CAMERA", "name", "Camera", "companyKeys", List.of(NORTH, SOUTH),
                                "days", List.of(productDay(NORTH, 1, 4, 1), productDay(SOUTH, secondActivityDay, 6, 2))),
                        Map.of("pnk", "PNK-BATTERY", "name", "Battery", "companyKeys", List.of(SOUTH),
                                "days", List.of(productDay(SOUTH, 1, 2, 1))),
                        Map.of("pnk", "PNK-TRIPOD", "name", "Tripod", "companyKeys", List.of(NORTH, SOUTH),
                                "days", List.of(productDay(NORTH, secondActivityDay, 10, 4), productDay(SOUTH, 1, 17, 1)))),
                "unassignedReturns", 0);
    }

    private static List<Integer> daily(int days, int secondActivityDay, int firstQuantity, int secondQuantity) {
        var quantities = new ArrayList<>(Collections.nCopies(days, 0));
        quantities.set(0, firstQuantity);
        quantities.set(secondActivityDay - 1, secondQuantity);
        return quantities;
    }

    private static Map<String, Object> productDay(String companyKey, int day, int orders, int returns) {
        return Map.of("companyKey", companyKey, "day", day, "orders", orders, "returns", returns);
    }
}
