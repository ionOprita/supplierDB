package ro.sellfluence.emagapi;

import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ro.sellfluence.support.UserPassword;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CampaignRatingReaderTest {
    private static final String CATALOG = """
            {"isError":false,"results":[{"id":42,"status":1}]}
            """;
    private static final String RATED = """
            {"isError":false,"results":[{"ext_id":9,"pnk":"AA","product_performance":1}]}
            """;
    private static final List<ProductOfferPage> PAGES = List.of(ProductOfferPage.parse(1, """
            {"isError":false,"results":[
             {"status":1,"id":9,"part_number_key":" AA ","ean":["00123"]},
             {"status":"1","id":"4294967295","part_number_key":"BB"},
             {"status":2,"id":7,"part_number_key":"BB"},
             {"status":0,"id":10,"part_number_key":"CC"}]}
            """), ProductOfferPage.parse(2, """
            {"isError":false,"results":[]}
            """));

    private record Response(int status, String body) {}
    private record Request(String method, String path, String auth, String body) {}
    private final ConcurrentLinkedQueue<Response> responses = new ConcurrentLinkedQueue<>();
    private final List<Request> requests = new CopyOnWriteArrayList<>();
    private final List<Long> delays = new ArrayList<>();
    private HttpServer server;
    private EmagApi api;

    @BeforeEach
    void startEndpoint() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                requests.add(new Request(exchange.getRequestMethod(), exchange.getRequestURI().toString(),
                        exchange.getRequestHeaders().getFirst("Authorization"), new String(exchange.getRequestBody().readAllBytes(), UTF_8)));
                var response = responses.poll();
                if (response == null) response = new Response(400, "Unexpected request");
                var bytes = response.body().getBytes(UTF_8);
                exchange.sendResponseHeaders(response.status(), bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        var uri = URI.create("http://127.0.0.1:%d/api-3/product_offer/read".formatted(server.getAddress().getPort()));
        api = new EmagApi(new UserPassword("test", "user", "pass", null), delays::add, uri);
    }

    @AfterEach
    void stopEndpoint() {
        server.stop(0);
    }

    private void reply(String body) {
        responses.add(new Response(200, body));
    }

    @Test
    void matchesActivePairsAndPaginatesOnTheConfiguredHostUntilCovered() throws Exception {
        reply("""
                {"isError":false,"results":[{"id":41,"status":0},{"id":42,"status":1},{"id":43,"status":1}]}
                """);
        reply("""
                {"isError":false,"pagination":{"next":"https://example.invalid/untrusted","lastId":10},
                 "results":[{"ext_id":9,"pnk":"AA","product_performance":1},
                            {"ext_id":10,"pnk":"CC","product_performance":3}]}
                """);
        reply("""
                {"isError":false,"pagination":{"next":"more","lastId":4294967295},
                 "results":[{"ext_id":"4294967295","pnk":" BB ","max_product_performance":"5"}]}
                """);
        assertEquals(List.of(new CampaignRating(9, "AA", 42, 1), new CampaignRating(4294967295L, "BB", 42, 5)),
                api.readCampaignRatings(PAGES, () -> {}));
        assertEquals(List.of("/api-3/campaigns/read", "/api-3/campaigns/42/eligible-offers?pageSize=50",
                        "/api-3/campaigns/42/eligible-offers?pageSize=50&lastId=10"),
                requests.stream().map(Request::path).toList());
        assertEquals(List.of("POST", "GET", "GET"), requests.stream().map(Request::method).toList());
        assertTrue(requests.stream().allMatch(r -> "Basic dXNlcjpwYXNz".equals(r.auth())));
        assertEquals(JsonParser.parseString("{\"status\":1,\"currentPage\":1,\"itemsPerPage\":100}"),
                JsonParser.parseString(requests.getFirst().body()));
        assertTrue(requests.getLast().body().isEmpty());
        assertEquals(1050L, delays.stream().mapToLong(Long::longValue).sum());
    }

    @Test
    void rejectsUnrelatedAndAmbiguousObservationsAcrossCampaignsAndBoundsSearch() throws Exception {
        reply("""
                {"isError":false,"pagination":{"totalItems":4,"itemsPerPage":1},"results":[{"id":42,"status":1}]}
                """);
        reply(RATED);
        reply("""
                {"isError":false,"results":[{"id":43,"status":1},{"id":44,"status":1},{"id":45,"status":1}]}
                """);
        reply("""
                {"isError":false,"results":[
                    {"ext_id":9,"pnk":"AA","product_performance":4},
                    {"ext_id":9,"pnk":"BB","product_performance":1},
                    {"ext_id":7,"pnk":"BB","product_performance":3},
                    {"ext_id":4294967295,"pnk":"bb","product_performance":5},
                    {"ext_id":4294967295,"pnk":"BB","product_performance":0},
                    {"ext_id":4294967295,"pnk":"BB","campaign_id":999,"product_performance":3},
                    {"ext_id":4294967295.1,"pnk":"BB","product_performance":3}]}
                """);
        reply(RATED);
        assertTrue(api.readCampaignRatings(PAGES, () -> {}).isEmpty());
        assertEquals(5, requests.size());
        assertEquals(2, JsonParser.parseString(requests.get(2).body()).getAsJsonObject().get("currentPage").getAsInt());
    }

    @Test
    void skipsNetworkWhenNoUniqueActiveListingCanBeMatched() throws Exception {
        var page = ProductOfferPage.parse(1, """
                {"isError":false,"results":[{"id":1,"status":2,"part_number_key":"A"},
                       {"id":2,"status":1,"part_number_key":"B"},{"id":2,"status":1,"part_number_key":"B"}]}
                """);
        assertTrue(api.readCampaignRatings(List.of(page), () -> {}).isEmpty());
        assertTrue(requests.isEmpty());
    }

    @Test
    void retriesTransientErrorsAndStopsOnRepeatedCursors() {
        responses.add(new Response(429, "later"));
        reply(CATALOG);
        var partial = """
                {"isError":false,"pagination":{"next":"more"},"results":[{"ext_id":9,"pnk":"AA","product_performance":2}]}
                """;
        reply(partial);
        reply(partial);
        assertThrows(IOException.class, () -> api.readCampaignRatings(PAGES, () -> {}));
        assertEquals(4, requests.size());
        assertEquals(requests.get(0), requests.get(1));
        assertTrue(requests.getLast().path().endsWith("&lastId=9"));
        assertEquals(11050L, delays.stream().mapToLong(Long::longValue).sum());
    }

    @ParameterizedTest
    @ValueSource(strings = {"bad json", "{\"isError\":true,\"results\":[]}", "{\"isError\":false,\"results\":{}}",
            "{\"isError\":false,\"results\":[{\"isError\":true}]}"})
    void failsOnMalformedOrRejectedEligiblePage(String body) {
        reply(CATALOG);
        reply(body);
        assertThrows(IOException.class, () -> api.readCampaignRatings(PAGES, () -> {}));
    }

    @Test
    void honorsStopDuringDelayBeforeRequest() {
        assertThrows(CancellationException.class, () -> api.readCampaignRatings(PAGES, () -> {
            if (!delays.isEmpty()) throw new CancellationException();
        }));
        assertTrue(requests.isEmpty());
    }
}
