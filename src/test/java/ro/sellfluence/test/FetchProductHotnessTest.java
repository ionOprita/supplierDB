package ro.sellfluence.test;

import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ro.sellfluence.support.UserPassword;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;
import java.util.stream.LongStream;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FetchProductHotnessTest {
    private record Reply(int status, String body) {}
    private record Request(String method, URI uri, String body) {}

    private final ConcurrentLinkedQueue<Reply> replies = new ConcurrentLinkedQueue<>();
    private final List<Request> requests = new CopyOnWriteArrayList<>();
    private final ByteArrayOutputStream output = new ByteArrayOutputStream();
    private HttpServer server;
    @TempDir Path directory;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                requests.add(new Request(exchange.getRequestMethod(), exchange.getRequestURI(),
                        new String(exchange.getRequestBody().readAllBytes(), UTF_8)));
                var reply = replies.poll();
                if (reply == null) reply = new Reply(500, "Unexpected request");
                var bytes = reply.body().getBytes(UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
                exchange.sendResponseHeaders(reply.status(), bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    private int fetch(String eans, String campaign) throws IOException, InterruptedException {
        var root = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/api-3");
        var credentials = new UserPassword("test", "user", "password", null);
        try (var stdout = new PrintStream(output, true, UTF_8)) {
            return FetchProductHotness.fetch(credentials, root, directory, eans, campaign, stdout);
        }
    }

    @Test
    void keepsLeadingZerosAndAllProductsFromEachEanBucket() throws Exception {
        var body = """
                {"isError":false,"results":{
                  "0001234567890":{"products":[
                    {"part_number_key":"PNK1","hotness":"SUPER HOT","future":["Ofertă",0.0010]},
                    {"part_number_key":"PNK2","hotness":"REGULAR"}]},
                  "123456789012":{"products":[]}
                }}
                """;
        replies.add(new Reply(200, body));
        assertEquals(2, fetch("0001234567890,123456789012", null));
        assertEquals(List.of(new Request("GET", URI.create(
                "/api-3/documentation/find_by_eans?eans%5B%5D=0001234567890&eans%5B%5D=123456789012"), "")), requests);
        for (var value : List.of("PNK1", "PNK2", "SUPER HOT", "REGULAR")) {
            assertTrue(output.toString(UTF_8).contains(value));
        }
        assertEquals(body, Files.readString(directory.resolve("eans.json")));
    }

    @Test
    void samplesFirstActiveCampaignAndReadsBothPerformanceFieldNames() throws Exception {
        var catalog = """
                {"isError":false,"results":[{"id":7,"status":0},{"id":8,"status":1},{"id":9,"status":1}]}
                """;
        var sample = """
                {"isError":false,"results":[
                  {"ext_id":50,"pnk":"PNK3","product_performance":1},
                  {"ext_id":51,"pnk":"PNK4","max_product_performance":5}],
                  "pagination":{"next":"https://example.invalid/never-follow"}}
                """;
        replies.add(new Reply(200, catalog));
        replies.add(new Reply(200, sample));
        assertEquals(2, fetch(null, null));
        assertEquals(2, requests.size());
        var first = requests.getFirst();
        assertEquals("POST", first.method());
        assertEquals("/api-3/campaigns/read", first.uri().getPath());
        var body = JsonParser.parseString(first.body()).getAsJsonObject();
        assertEquals(1, body.get("currentPage").getAsInt());
        assertEquals(100, body.get("itemsPerPage").getAsInt());
        assertEquals(new Request("GET", URI.create("/api-3/campaigns/8/eligible-offers?pageSize=50"), ""),
                requests.getLast());
        for (var value : List.of("PNK3", "PNK4", "Super Hot", "Super Cold")) {
            assertTrue(output.toString(UTF_8).contains(value));
        }
        assertEquals(catalog, Files.readString(directory.resolve("campaigns.json")));
        assertEquals(sample, Files.readString(directory.resolve("eligible-offers.json")));
    }

    @ParameterizedTest
    @ValueSource(ints = {200, 403})
    void explicitCampaignSkipsCatalogAndArchivesErrorsBeforeFailing(int status) throws Exception {
        var body = status == 200 ? "{\"isError\":true,\"results\":[]}" : "Forbidden";
        replies.add(new Reply(status, body));
        assertThrows(IOException.class, () -> fetch(null, "42"));
        assertEquals(List.of(new Request("GET", URI.create("/api-3/campaigns/42/eligible-offers?pageSize=50"), "")),
                requests);
        assertEquals(body, Files.readString(directory.resolve("eligible-offers.json")));
    }

    @Test
    void rejectsConflictingOrInvalidSelectorsBeforeContactingEmag() {
        var tooMany = LongStream.range(1000000000000L, 1000000000101L)
                .mapToObj(Long::toString).collect(Collectors.joining(","));
        for (var eans : List.of("", "123&other=1", tooMany)) {
            assertThrows(IllegalArgumentException.class, () -> fetch(eans, null));
        }
        assertThrows(IllegalArgumentException.class, () -> fetch("0001234567890", "42"));
        assertThrows(IllegalArgumentException.class, () -> fetch(null, ""));
        assertThrows(IllegalArgumentException.class, () -> fetch(null, "../42"));
        assertTrue(requests.isEmpty());
    }
}
