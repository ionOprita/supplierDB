package ro.sellfluence.test;

import ro.sellfluence.emagapi.EmagApi;
import ro.sellfluence.support.Arguments;
import ro.sellfluence.support.UserPassword;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.TreeSet;

/** Read-only inspector for catalog hotness and a sample of campaign-eligible offers. No database access. */
public final class FetchProductHotness {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String USAGE = """
            FetchProductHotness --account=<alias> [--eans=<ean1,ean2,...> | --campaign-id=<id>]
            Supply up to 100 EANs for a catalog lookup. Otherwise sample the first 50 eligible
            offers of the selected campaign or the first active campaign on catalog page 1.
            Raw responses go to a fresh temporary directory.
            """;

    private FetchProductHotness() {}

    public static void main(String[] args) throws IOException, InterruptedException {
        var arguments = new Arguments(args);
        if (arguments.hasFlag("help") || arguments.hasFlag("h")) {
            System.out.print(USAGE);
            return;
        }
        for (var arg : args) {
            if (!arg.startsWith("--account=") && !arg.startsWith("--eans=") && !arg.startsWith("--campaign-id=")) {
                throw new IllegalArgumentException(USAGE);
            }
        }
        var account = arguments.getOption("account", "").strip();
        if (account.isEmpty()) throw new IllegalArgumentException(USAGE);
        var credentials = UserPassword.findAlias(account);
        if (credentials == null) throw new IllegalArgumentException("Missing eMAG credentials for " + account);
        var directory = Files.createTempDirectory("emag-hotness-");
        System.out.println("Response directory " + directory);
        int rows = fetch(credentials, URI.create(EmagApi.emagROApi3), directory, arguments.getOption("eans"),
                arguments.getOption("campaign-id"), System.out);
        System.out.printf("Returned %d products.%n", rows);
    }

    static int fetch(UserPassword credentials, URI apiRoot, Path directory, String eans, String campaignId, PrintStream out)
            throws IOException, InterruptedException {
        if (eans != null && campaignId != null) throw new IllegalArgumentException(USAGE);
        var token = credentials.getUsername() + ":" + credentials.getPassword();
        var authorization = "Basic " + Base64.getEncoder().encodeToString(token.getBytes(StandardCharsets.UTF_8));
        try (var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build()) {
            var request = HttpRequest.newBuilder().timeout(Duration.ofSeconds(30))
                    .header("Authorization", authorization).header("Accept", "application/json");
            if (eans != null) {
                var codes = List.of(eans.split(",", -1)).stream().map(String::strip).distinct().toList();
                if (codes.size() > 100 || codes.stream().anyMatch(code -> !code.matches("[0-9]+"))) {
                    throw new IllegalArgumentException("Expected 1 to 100 numeric EANs.");
                }
                var uri = URI.create(apiRoot + "/documentation/find_by_eans?eans%5B%5D=" +
                        String.join("&eans%5B%5D=", codes));
                var results = read(client, request.uri(uri).GET().build(), directory.resolve("eans.json"));
                return printCatalog(codes, results, out);
            }

            if (campaignId == null) {
                var catalog = request.copy().uri(URI.create(apiRoot + "/campaigns/read"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("""
                                {"currentPage":1,"itemsPerPage":100}
                                """)).build();
                var campaigns = read(client, catalog, directory.resolve("campaigns.json"));
                if (!campaigns.isArray()) throw new IOException("Expected a campaign list");
                for (var campaign : campaigns) {
                    if ("1".equals(campaign.path("status").asString(""))) {
                        campaignId = campaign.path("id").asString("");
                        break;
                    }
                }
                if (campaignId == null) throw new IOException("No active campaign on page 1. Supply --campaign-id.");
                Thread.sleep(350);
            }
            if (!campaignId.matches("[1-9][0-9]*")) throw new IllegalArgumentException("Invalid campaign ID");
            var uri = URI.create(apiRoot + "/campaigns/" + campaignId + "/eligible-offers?pageSize=50");
            var offers = read(client, request.uri(uri).GET().build(), directory.resolve("eligible-offers.json"));
            if (!offers.isArray()) throw new IOException("Expected an eligible-offers list");
            out.printf("Campaign %s, first page only%n", campaignId);
            out.println("ext_id\tpnk\tproduct_performance\tmax_product_performance\tlabel");
            var fields = new TreeSet<String>();
            for (var offer : offers) {
                fields.addAll(offer.propertyNames());
                var live = offer.path("product_performance").asString("");
                var documented = offer.path("max_product_performance").asString("");
                var label = switch (live.isEmpty() ? documented : live) {
                    case "1" -> "Super Hot";
                    case "2" -> "Hot";
                    case "3" -> "Regular";
                    case "4" -> "Cold";
                    case "5" -> "Super Cold";
                    default -> "Unknown";
                };
                out.printf("%s\t%s\t%s\t%s\t%s%n", offer.path("ext_id").asString(""),
                        offer.path("pnk").asString(""), live, documented, label);
            }
            out.println("Offer fields " + fields);
            return offers.size();
        }
    }

    private static int printCatalog(List<String> codes, JsonNode results, PrintStream out) throws IOException {
        if (!results.isObject() && !(results.isArray() && results.isEmpty())) {
            throw new IOException("Expected catalog results keyed by EAN");
        }
        int count = 0;
        var fields = new TreeSet<String>();
        out.println("EAN\tPNK\thotness\tvendor_has_offer");
        for (var code : codes) {
            var products = results.path(code).path("products");
            if (products.isMissingNode() || products.isNull() || (products.isArray() && products.isEmpty())) {
                out.printf("%s\t(no products)%n", code);
                continue;
            }
            if (!products.isArray()) throw new IOException("Expected a products array for " + code);
            for (var product : products) {
                fields.addAll(product.propertyNames());
                out.printf("%s\t%s\t%s\t%s%n", code, product.path("part_number_key").asString(""),
                        product.path("hotness").asString(""), product.path("vendor_has_offer").asString(""));
                count++;
            }
        }
        out.println("Product fields " + fields);
        return count;
    }

    private static JsonNode read(HttpClient client, HttpRequest request, Path archive)
            throws IOException, InterruptedException {
        var response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
        Files.write(archive, response.body(), StandardOpenOption.CREATE_NEW);
        if (response.statusCode() != 200) throw new IOException("HTTP " + response.statusCode() + " in " + archive);
        try {
            var root = JSON.readTree(response.body());
            var error = root.path("isError");
            if (!error.isBoolean() || error.booleanValue() || !root.hasNonNull("results")) {
                throw new IOException("Unsuccessful eMAG response. Inspect " + archive);
            }
            return root.get("results");
        } catch (JacksonException e) {
            throw new IOException("Invalid JSON in " + archive, e);
        }
    }
}
