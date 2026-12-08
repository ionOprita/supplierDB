package ro.sellfluence.app;

import gg.jte.output.StringOutput;
import org.junit.jupiter.api.Test;
import ro.sellfluence.db.Brand;
import ro.sellfluence.db.Vendor;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JteTemplateEngineTest {
    @Test
    void sharedShellPreservesNavigationPermissionsAndLogout() {
        for (var role : java.util.Arrays.asList("admin", "user", "nobody", null)) {
            var model = new HashMap<String, Object>();
            model.put("userName", "ion");
            model.put("userRole", role);
            model.put("pageTitle", "Overview");
            var output = new StringOutput();
            Server.createJteEngine().render("overview.jte", model, output);
            var html = output.toString();

            assertTrue(html.contains("id=\"appMain\""));
            assertTrue(html.contains("id=\"title\""));
            assertTrue(html.contains("id=\"overviewDashboard\""));
            assertTrue(html.contains("action=\"/logout\" method=\"post\""));
            assertTrue(html.contains("src=\"/js/app-shell.js\""));
            assertTrue(html.indexOf("src=\"/js/theme.js\"") < html.indexOf("href=\"/styles.css\""),
                    "Apply the saved appearance before loading page styles");
            assertTrue(html.contains("id=\"appTheme\" data-theme-select"));
            for (var theme : List.of("system", "light", "dark")) {
                assertTrue(html.contains("value=\"" + theme + "\""));
            }
            assertTrue(html.contains("class=\"app-brand\" href=\"/private/overview\""));
            assertTrue(html.contains("<img src=\"/img/family-logo.png\" width=\"512\" height=\"451\" alt=\"\">"));
            assertTrue(html.contains("class=\"app-brand-name\">Koppel, Judios, Zoopie &amp; Sellfusion Family</span>"));
            assertFalse(html.contains("<svg class=\"app-brand-mark\""));
            assertFalse(html.contains("<span>Sellfusion</span>"));
            boolean authorized = role != null && !role.equals("nobody");
            org.junit.jupiter.api.Assertions.assertEquals(authorized,
                    html.contains("class=\"app-nav-link\" href=\"/private/overview\">Sales Dashboard</a>"));
            org.junit.jupiter.api.Assertions.assertEquals(authorized, html.contains("id=\"appSidebar\""));
            org.junit.jupiter.api.Assertions.assertEquals(authorized,
                    html.contains("href=\"/private/importuri\">Importuri</a>"));
            org.junit.jupiter.api.Assertions.assertEquals(authorized, html.contains("id=\"appNavToggle\""));
            org.junit.jupiter.api.Assertions.assertEquals("admin".equals(role), html.contains("href=\"/admin/users\""));
            org.junit.jupiter.api.Assertions.assertEquals("admin".equals(role), html.contains("href=\"/admin/thread-dump\""));
            org.junit.jupiter.api.Assertions.assertEquals("admin".equals(role), html.contains("id=\"serverStopButton\""));
            org.junit.jupiter.api.Assertions.assertEquals("admin".equals(role), html.contains("id=\"serverStopDialog\""));
            for (var group : List.of("advertising", "business-data", "orders-returns", "return-analysis", "system")) {
                org.junit.jupiter.api.Assertions.assertEquals(authorized,
                        html.contains("<details class=\"app-nav-group\" data-nav-group=\"" + group + "\">"));
            }
            if (authorized) {
                var previousGroup = html.indexOf(">Sales performance</h2>");
                assertTrue(previousGroup >= 0);
                for (var group : List.of("advertising", "business-data", "orders-returns", "return-analysis", "system")) {
                    var groupPosition = html.indexOf("data-nav-group=\"" + group + "\"");
                    assertTrue(groupPosition > previousGroup, "Sidebar order for " + group);
                    previousGroup = groupPosition;
                }
                org.junit.jupiter.api.Assertions.assertEquals(5,
                        html.lines().filter(line -> line.contains("<summary class=\"app-nav-heading\">")).count());
                var salesEnd = html.indexOf("</section>", html.indexOf(">Sales performance</h2>"));
                assertTrue(html.indexOf("href=\"/private/overview\">Sales Dashboard</a>") < salesEnd);
                assertTrue(html.indexOf("href=\"/private/gmv-dashboard\">GMV Dashboard</a>") < salesEnd);
                var ordersStart = html.indexOf("data-nav-group=\"orders-returns\"");
                var ordersEnd = html.indexOf("</details>", ordersStart);
                var gmvLink = html.indexOf("href=\"/private/gmv\">GMV</a>");
                assertTrue(gmvLink > ordersStart && gmvLink < ordersEnd);
                assertTrue(html.contains("<span>Orders, Returns &amp; GMV</span>"));
                for (var route : List.of("orders", "storno", "returns", "storno-rate", "return-rate",
                        "current-rates", "current-rates-categories", "returnCharts", "rrr", "ads-campaigns",
                        "products", "gmv", "gmv-dashboard", "product-performance", "categories", "employees", "tasks")) {
                    assertTrue(html.contains("href=\"/private/" + route + "\""), route);
                }
            }
            if ("admin".equals(role)) {
                assertTrue(html.indexOf("id=\"serverStopDialog\"") > html.indexOf("</main>"),
                        "The native confirmation must remain outside the mobile drawer's inert main region");
            }
        }
    }

    @Test
    void stockRegisterUsesTheSharedShellAndExposesACompanyScopedEditor() {
        var output = new StringOutput();
        Server.createJteEngine().render("importuri.jte", Map.of(
                "userName", "ion", "userRole", "user", "pageTitle", Server.toPageTitle("importuri")
        ), output);
        var html = output.toString();
        assertTrue(html.contains("href=\"/importuri.css\""));
        assertTrue(html.contains("class=\"app-nav-heading\">Stocuri</h2>"));
        assertTrue(html.contains("id=\"importGroup\""));
        assertTrue(html.contains("id=\"importsRegister\""));
        assertTrue(html.contains("id=\"importEditor\""));
        assertTrue(html.contains("src=\"/js/importuri.js\""));
    }

    @Test
    void sharedShellEscapesAccountNames() {
        var output = new StringOutput();
        Server.createJteEngine().render("overview.jte", Map.of(
                "userName", "ion<script>alert(1)</script>", "userRole", "user", "pageTitle", "Overview"
        ), output);

        assertTrue(output.toString().contains("ion&lt;script&gt;alert(1)&lt;/script&gt;"));
        assertFalse(output.toString().contains("ion<script>"));
    }

    @Test
    void rendersBulkTaskActionsAfterLaneSelectorOnlyForAdmins() {
        for (var role : List.of("admin", "user")) {
            var output = new StringOutput();
            Server.createJteEngine().render("tasks.jte", Map.of(
                    "userName", "test-user",
                    "userRole", role,
                    "pageTitle", "Tasks"
            ), output);

            var html = output.toString();
            var laneFilterIndex = html.indexOf("id=\"taskLaneFilter\"");
            var laneFilterEnd = html.indexOf("</select>", laneFilterIndex);
            var importTrackingLaneIndex = html.indexOf("<option value=\"importTrackingLane\">Import Tracking</option>");
            var localLaneIndex = html.indexOf("<option value=\"localLane\">Local</option>");
            assertTrue(laneFilterIndex >= 0 && localLaneIndex > laneFilterIndex
                    && localLaneIndex < laneFilterEnd);
            assertTrue(importTrackingLaneIndex > laneFilterIndex && importTrackingLaneIndex < laneFilterEnd);
            var dialogIndex = html.indexOf("<dialog id=\"taskErrorDialog\"");
            assertTrue(dialogIndex > html.indexOf("</table>"));
            assertTrue(html.contains("aria-labelledby=\"taskErrorTitle\""));
            var downloadIndex = html.indexOf("id=\"taskErrorDownload\"");
            var errorContentIndex = html.indexOf("id=\"taskErrorContent\"");
            assertTrue(downloadIndex > dialogIndex && downloadIndex < errorContentIndex);
            assertTrue(html.contains("id=\"taskErrorClose\""));
            if (role.equals("admin")) {
                var resumeButtonIndex = html.indexOf("id=\"resumeAllBtn\"");
                var pauseButtonIndex = html.indexOf("id=\"pauseAllBtn\"");
                var stopButtonIndex = html.indexOf("id=\"stopAllTasksButton\"");
                assertTrue(resumeButtonIndex > laneFilterIndex);
                assertTrue(pauseButtonIndex > resumeButtonIndex && stopButtonIndex > pauseButtonIndex);
                var stopButtonMarkup = html.substring(html.lastIndexOf("<button", stopButtonIndex),
                        html.indexOf('>', stopButtonIndex));
                assertTrue(stopButtonMarkup.contains("class=\"danger-action\""));
                assertTrue(stopButtonIndex < html.indexOf("id=\"refreshBtn\""));
                assertTrue(html.contains(">Pause all for 1 hour</button>"));
                assertTrue(html.contains(">Resume all now</button>"));
                assertTrue(html.contains("id=\"stopAllTasksDialog\""));
                assertTrue(html.contains("Automatic scheduling continues."));
            } else {
                assertFalse(html.contains("id=\"pauseAllBtn\""));
                assertFalse(html.contains("id=\"resumeAllBtn\""));
                assertFalse(html.contains("id=\"stopAllTasksButton\""));
                assertFalse(html.contains("id=\"stopAllTasksDialog\""));
            }
        }
    }

    @Test
    void rendersProductPerformanceWithPartialReportDetails() {
        StringOutput output = new StringOutput();

        Server.createJteEngine().render("product-performance.jte", Map.of(
                "userName", "test-user",
                "userRole", "user",
                "pageTitle", "Product Performance"
        ), output);

        var html = output.toString();
        assertTrue(html.contains("/private/product-performance"));
        assertFalse(html.contains("mock data"));
        assertTrue(html.contains("id=\"productPerformanceErrors\""));
        assertTrue(html.contains("id=\"productPerformanceErrorSummary\""));
        assertTrue(html.contains("id=\"productPerformanceErrorList\""));
        assertTrue(html.contains("id=\"productPerformanceTable\""));
        assertTrue(html.contains("id=\"productPerformanceDownloadCsv\" type=\"button\" disabled"));
        assertTrue(html.contains("Download CSV"));
        assertFalse(html.contains("id=\"productPerformanceVisits\""));
        assertTrue(html.contains("14-day product and advertising performance"));
        assertTrue(html.contains("src=\"/js/product-performance.js\""));
    }

    @Test
    void rendersTemplateWithServerClassLoader() {
        StringOutput output = new StringOutput();

        Server.createJteEngine().render("overview.jte", Map.of(
                "userName", "test-user",
                "userRole", "admin",
                "pageTitle", "Overview"
        ), output);

        var html = output.toString();
        assertTrue(html.contains("id=\"overviewCompanies\""));
        assertTrue(html.contains("id=\"overviewRefresh\""));
        assertTrue(html.contains("id=\"overviewMonthSelect\""));
        assertTrue(html.contains("for=\"overviewMonthSelect\""));
        assertTrue(html.contains("type=\"month\""));
        assertTrue(html.contains("id=\"overviewStatus\""));
        assertTrue(html.contains("class=\"overview-chart-pair\""));
        assertTrue(html.contains("src=\"/js/chart.umd.min.js\""));
        assertTrue(html.contains("src=\"/js/overview.js\""));
    }

    @Test
    void rendersDbExplorerBrandsTemplate() {
        StringOutput output = new StringOutput();
        var vendorId = UUID.randomUUID();
        var brandId = UUID.randomUUID();

        Server.createJteEngine().render("db-explorer-brands.jte", Map.of(
                "userName", "test-user",
                "userRole", "admin",
                "pageTitle", "DB Explorer",
                "activeSubPage", "brands",
                "brands", List.of(new Brand(brandId, "Acme", vendorId, "Acme Vendor")),
                "vendors", List.of(new Vendor(vendorId, "Acme Vendor", false, "Acme SRL", "main", null)),
                "message", "",
                "error", ""
        ), output);

        var html = output.toString();
        assertTrue(html.contains("Add brand"));
        assertTrue(html.contains("Acme"));
        assertTrue(html.contains("/admin/db-explorer/brands/" + brandId + "/delete"));
    }

    @Test
    void rendersAdsPeriodControls() {
        var templateParameters = Map.<String, Object>of(
                "userName", "test-user",
                "userRole", "admin",
                "pageTitle", "Ads"
        );

        StringOutput campaignsOutput = new StringOutput();
        Server.createJteEngine().render("ads-campaigns.jte", templateParameters, campaignsOutput);
        var campaignsHtml = campaignsOutput.toString();
        assertTrue(campaignsHtml.contains("id=\"adsVendorSelect\""));
        assertTrue(campaignsHtml.contains("id=\"adsCampaignPeriodSelect\""));
        assertTrue(campaignsHtml.contains("value=\"last7\""));
        assertTrue(campaignsHtml.contains("id=\"adsCampaignDateFromInput\""));
        assertTrue(campaignsHtml.contains("id=\"adsCampaignDateToInput\""));

        StringOutput adsetsOutput = new StringOutput();
        Server.createJteEngine().render("ads-adsets.jte", templateParameters, adsetsOutput);
        var adsetsHtml = adsetsOutput.toString();
        assertTrue(adsetsHtml.contains("id=\"adsVendorLabel\""));
        assertFalse(adsetsHtml.contains("id=\"adsVendorSelect\""));
        assertTrue(adsetsHtml.contains("id=\"adsAdsetPeriodSelect\""));
        assertTrue(adsetsHtml.contains("value=\"last30\""));
        assertTrue(adsetsHtml.contains("id=\"adsAdsetDateFromInput\""));
        assertTrue(adsetsHtml.contains("id=\"adsAdsetDateToInput\""));

        for (var template : List.of("ads-search-phrases.jte", "ads-targeted-products.jte", "ads-keywords.jte")) {
            var output = new StringOutput();
            Server.createJteEngine().render(template, templateParameters, output);
            assertTrue(output.toString().contains("id=\"adsVendorLabel\""));
            assertFalse(output.toString().contains("id=\"adsVendorSelect\""));
        }
    }

    @Test
    void rendersServerLogFilesTemplate() {
        StringOutput output = new StringOutput();
        var model = new HashMap<String, Object>();
        model.put("userName", "test-admin");
        model.put("userRole", "admin");
        model.put("pageTitle", "Server Logs");
        model.put("logSections", List.of(
                new ServerLogFiles.Section(
                        "Supervisor logs",
                        "Files written by the PowerShell application supervisor.",
                        "supervisor",
                        List.of(new ServerLogFiles.Entry(
                                "java app <latest>.log",
                                "java%20app%20%3Clatest%3E.log",
                                123L,
                                Instant.parse("2026-07-28T08:30:00Z")
                        )),
                        null
                ),
                new ServerLogFiles.Section(
                        "Application logs",
                        "Files written by Java logging under java.io.tmpdir/EmagDBLogs.",
                        "application",
                        List.of(new ServerLogFiles.Entry(
                                "Server_0.log",
                                "Server_0.log",
                                456L,
                                Instant.parse("2026-07-28T08:31:00Z")
                        )),
                        null
                )
        ));

        Server.createJteEngine().render("logs.jte", model, output);

        var html = output.toString();
        assertTrue(html.contains("Supervisor logs"));
        assertTrue(html.contains("Application logs"));
        assertTrue(html.contains("java.io.tmpdir/EmagDBLogs"));
        assertTrue(html.contains("java app &lt;latest&gt;.log"));
        assertTrue(html.contains("Server_0.log"));
        assertTrue(html.contains(
                "/admin/logs/view?source=supervisor&amp;file=java%20app%20%3Clatest%3E.log"
        ));
        assertTrue(html.contains(
                "/admin/logs/download?source=application&amp;file=Server_0.log"
        ));
        assertTrue(html.contains("2026-07-28T08:30:00Z"));
        assertTrue(html.contains("Server Logs"));
        for (var source : List.of("application", "supervisor")) {
            assertTrue(html.contains("for=\"logNameFilter-" + source + "\""));
            assertTrue(html.contains("id=\"logNameFilter-" + source + "\""));
        }
        assertTrue(html.contains("type=\"search\""));
        assertTrue(html.contains("aria-label=\"Filter Application logs\""));
        assertTrue(html.contains("aria-label=\"Filter Supervisor logs\""));
        for (var column : List.of("File", "Size", "Last modified")) {
            assertTrue(html.contains("aria-label=\"Sort by " + column + "\""));
        }
        assertTrue(html.contains("aria-sort=\"descending\""));
        assertTrue(html.contains("<th scope=\"col\">Actions</th>"));
        assertTrue(html.contains("data-log-file"));
        assertTrue(html.contains("data-sort-value=\"123\""));
        assertTrue(html.contains("data-sort-value=\""
                + Instant.parse("2026-07-28T08:30:00Z").toEpochMilli() + "\""));
        assertTrue(html.contains("src=\"/js/logs.js\""));
    }

    @Test
    void rendersLogDirectoryErrorsWithoutHidingTheOtherDirectory() {
        StringOutput output = new StringOutput();
        var model = new HashMap<String, Object>();
        model.put("userName", "test-admin");
        model.put("userRole", "admin");
        model.put("pageTitle", "Server Logs");
        model.put("logSections", List.of(
                new ServerLogFiles.Section(
                        "Supervisor logs",
                        "Supervisor description",
                        "supervisor",
                        List.of(new ServerLogFiles.Entry(
                                "available.log",
                                "available.log",
                                12L,
                                Instant.parse("2026-07-28T08:30:00Z")
                        )),
                        null
                ),
                new ServerLogFiles.Section(
                        "Application logs",
                        "Application description",
                        "application",
                        List.of(),
                        "Application logs are unavailable <retry>."
                )
        ));

        Server.createJteEngine().render("logs.jte", model, output);

        var html = output.toString();
        assertTrue(html.contains("available.log"));
        assertTrue(html.contains("Application logs are unavailable &lt;retry&gt;."));
        assertTrue(html.contains("id=\"logNameFilter-supervisor\""));
        assertFalse(html.contains("id=\"logNameFilter-application\""));
    }

    @Test
    void rendersEmptyLogDirectoryWithFilterAndOriginalMessage() {
        var output = new StringOutput();
        Server.createJteEngine().render("logs.jte", Map.of(
                "userName", "test-admin",
                "userRole", "admin",
                "pageTitle", "Server Logs",
                "logSections", List.of(new ServerLogFiles.Section(
                        "Application logs", "Application description", "application", List.of(), null
                ))
        ), output);

        var html = output.toString();
        assertTrue(html.contains("id=\"logNameFilter-application\""));
        assertTrue(html.contains("No log files found."));
        assertFalse(html.contains("data-log-file"));
    }
}
