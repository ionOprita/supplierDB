package ro.sellfluence.emagapi;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.TypeAdapter;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import com.google.gson.stream.JsonWriter;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import ro.sellfluence.support.Logs;
import ro.sellfluence.support.UserPassword;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonGenerator;
import tools.jackson.core.JsonParser;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.ValueSerializer;
import tools.jackson.databind.cfg.JsonNodeFeature;
import tools.jackson.databind.exc.MismatchedInputException;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.module.SimpleModule;

import java.io.IOException;
import java.lang.reflect.Type;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.Logger;

import static java.net.HttpURLConnection.HTTP_FORBIDDEN;
import static java.net.HttpURLConnection.HTTP_BAD_GATEWAY;
import static java.net.HttpURLConnection.HTTP_GATEWAY_TIMEOUT;
import static java.net.HttpURLConnection.HTTP_INTERNAL_ERROR;
import static java.net.HttpURLConnection.HTTP_OK;
import static java.net.HttpURLConnection.HTTP_UNAUTHORIZED;
import static java.util.logging.Level.FINE;
import static java.util.logging.Level.INFO;
import static java.util.logging.Level.SEVERE;
import static java.util.logging.Level.WARNING;
import static ro.sellfluence.sheetSupport.Conversions.isoLikeLocalDateTimeWithoutFractionalSeconds;
import static ro.sellfluence.sheetSupport.Conversions.toLocalDateTime;

/**
 * Class for dealing with the emag API.
 * <p>
 * Based on API version 4.4.6.
 */
public class EmagApi {

    private static final Logger logger = Logger.getLogger(EmagApi.class.getName());

    private static final Logger communicationLogger = Logs.getFileLogger("emag_communication", INFO, 10, 10_000_000);
    private static final Logger errorLogger = Logs.getConsoleAndFileLogger("emag_error", INFO, 10, 10_000_000);

    private static final Logger jsonLogger = Logs.getFileLogger("emag_decoded_json", FINE, 10, 10_000_000);

    private static final int MAX_REQUEST_RETRIES = 4;
    private static final long INITIAL_RETRY_DELAY_MILLISECONDS = 10_000;
    private static final long PRODUCT_OFFER_PAGE_DELAY_MILLISECONDS = 350;
    private static final Duration CONNECTION_TIMEOUT = Duration.ofSeconds(30);
    private static final Duration RESPONSE_TIMEOUT = Duration.ofSeconds(180);
    private static final long STOP_CHECK_INTERVAL_MS = 250;

    public static final String emagRO = "https://marketplace-api.emag.ro";

    public static final String emagROApi3 = "https://marketplace-api.emag.ro/api-3";

    private static final String orderURI = emagROApi3 + "/order";

    private static final String countOrders = orderURI + "/count";

    private final String alias;
    private final String emagUser;
    private final String credentials;
    private final HttpClient httpClient;
    private final Sleeper sleeper;
    private final URI productOfferReadUri;
    private final Duration responseTimeout;

    @FunctionalInterface
    interface Sleeper {
        void sleep(long milliseconds) throws InterruptedException;
    }

    /** Receives each successful HTTP response before it is decoded into offer records. */
    @FunctionalInterface
    public interface ProductOfferPageConsumer {
        void accept(int currentPage, String responseBody) throws IOException;
    }

    private static final DateTimeFormatter emagDate = DateTimeFormatter.ofPattern("yyyy-MM-dd");

    public static int statusFinalized = 4;

    private final Gson gson = new GsonBuilder()
            .registerTypeAdapter(LocalDateTime.class, new TypeAdapter<LocalDateTime>() {
                @Override
                public void write(JsonWriter writer, LocalDateTime time) throws IOException {
                    if (time == null) {
                        writer.nullValue();
                    } else {
                        writer.value(isoLikeLocalDateTimeWithoutFractionalSeconds.format(time));
                    }
                }

                @Override
                public LocalDateTime read(JsonReader reader) throws IOException {
                    if (reader.peek() == JsonToken.NULL) {
                        reader.nextNull();
                        return null;
                    }
                    return toLocalDateTime(reader.nextString());
                }
            })
            .registerTypeAdapter(LocalDate.class, new TypeAdapter<LocalDate>() {
                @Override
                public void write(JsonWriter writer, LocalDate time) throws IOException {
                    if (time == null) {
                        writer.nullValue();
                    } else {
                        writer.value(emagDate.format(time));
                    }
                }

                @Override
                public LocalDate read(JsonReader reader) throws IOException {
                    if (reader.peek() == JsonToken.NULL) {
                        reader.nextNull();
                        return null;
                    }
                    return LocalDate.parse(reader.nextString(), emagDate);
                }
            })
            .create();

    private final JsonMapper objectMapper = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .addModule(
                    new SimpleModule()
                            .addSerializer(LocalDateTime.class, new LocalDateTimeSerializer())
                            .addDeserializer(LocalDateTime.class, new LocalDateTimeDeserializer())
                            .addSerializer(LocalDate.class, new LocalDateSerializer())
                            .addDeserializer(LocalDate.class, new LocalDateDeserializer())
            ).build();

    private static class LocalDateTimeSerializer extends ValueSerializer<LocalDateTime> {
        private static final DateTimeFormatter formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");

        @Override
        public void serialize(LocalDateTime value, JsonGenerator gen, SerializationContext serializers) {
            gen.writeString(formatter.format(value));
        }
    }

    private static class LocalDateTimeDeserializer extends ValueDeserializer<LocalDateTime> {

        @Override
        public LocalDateTime deserialize(JsonParser p, DeserializationContext ctxt) {
            return toLocalDateTime(p.getString());
        }
    }

    private static class LocalDateSerializer extends ValueSerializer<LocalDate> {
        private static final DateTimeFormatter formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd");

        @Override
        public void serialize(LocalDate value, JsonGenerator gen, SerializationContext serializers) {
            gen.writeString(formatter.format(value));
        }
    }

    private static class LocalDateDeserializer extends ValueDeserializer<LocalDate> {
        private static final DateTimeFormatter formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd");

        @Override
        public LocalDate deserialize(JsonParser p, DeserializationContext ctxt) {
            return LocalDate.parse(p.getString(), formatter);
        }
    }


    public EmagApi(UserPassword emagCredentials) {
        this(emagCredentials, Thread::sleep);
    }

    EmagApi(UserPassword emagCredentials, Sleeper sleeper) {
        this(emagCredentials, sleeper, URI.create(emagROApi3 + "/product_offer/read"));
    }

    EmagApi(UserPassword emagCredentials, Sleeper sleeper, URI productOfferReadUri) {
        this(emagCredentials, sleeper, productOfferReadUri, RESPONSE_TIMEOUT);
    }

    EmagApi(UserPassword emagCredentials, Sleeper sleeper, URI productOfferReadUri, Duration responseTimeout) {
        Objects.requireNonNull(emagCredentials, "eMAG credentials are required");
        alias = emagCredentials.getAlias();
        emagUser = emagCredentials.getUsername();
        credentials = Base64.getEncoder().encodeToString((emagCredentials.getUsername() + ":" + emagCredentials.getPassword()).getBytes());
        httpClient = HttpClient.newBuilder().connectTimeout(CONNECTION_TIMEOUT).build();
        this.sleeper = sleeper;
        this.productOfferReadUri = Objects.requireNonNull(productOfferReadUri);
        this.responseTimeout = Objects.requireNonNull(responseTimeout);
    }

    private HttpResponse<String> sendRequest(HttpRequest request) throws IOException, InterruptedException {
        return sendRequest(request, null);
    }

    private HttpResponse<String> sendRequest(HttpRequest request, @Nullable Runnable stopCheckpoint)
            throws IOException, InterruptedException {
        var response = httpClient.sendAsync(request, HttpResponse.BodyHandlers.ofString());
        try {
            // On Java 25 the request timeout ends at the headers; also bound the complete body download.
            if (stopCheckpoint == null) {
                return response.get(responseTimeout.toNanos(), TimeUnit.NANOSECONDS);
            }
            return awaitResponse(response, stopCheckpoint);
        } catch (TimeoutException e) {
            response.cancel(true);
            var timeout = new HttpTimeoutException("eMAG request timed out after %s: %s".formatted(responseTimeout, request.uri()));
            timeout.initCause(e);
            throw timeout;
        } catch (InterruptedException | RuntimeException e) {
            response.cancel(true);
            throw e;
        } catch (ExecutionException e) {
            var cause = e.getCause();
            if (cause instanceof IOException ioException) {
                throw ioException;
            }
            if (cause instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new IOException("eMAG request failed", cause);
        }
    }

    private HttpResponse<String> awaitResponse(CompletableFuture<HttpResponse<String>> response, Runnable stopCheckpoint)
            throws InterruptedException, ExecutionException, TimeoutException {
        var remaining = responseTimeout.toNanos();
        var deadline = System.nanoTime() + remaining;
        var checkInterval = TimeUnit.MILLISECONDS.toNanos(STOP_CHECK_INTERVAL_MS);
        while (true) {
            stopCheckpoint.run();
            try {
                return response.get(Math.min(remaining, checkInterval), TimeUnit.NANOSECONDS);
            } catch (TimeoutException e) {
                if (remaining <= checkInterval) {
                    throw e;
                }
            }
            remaining = deadline - System.nanoTime();
        }
    }

    /**
     * Reads one product-offer page without decoding its body. Filters are top-level keys;
     * explicit pagination arguments take precedence over pagination keys in {@code filters}.
     * HTTP 429/500/502/504 and transport failures receive at most four retries.
     */
    public String readProductOffersRaw(Map<String, Object> filters, int currentPage, int itemsPerPage)
            throws IOException, InterruptedException {
        return readProductOffersRaw(filters, currentPage, itemsPerPage, null);
    }

    private String readProductOffersRaw(Map<String, Object> filters, int currentPage, int itemsPerPage,
                                        @Nullable Runnable stopCheckpoint) throws IOException, InterruptedException {
        if (currentPage < 1) {
            throw new IllegalArgumentException("currentPage must be at least 1");
        }
        if (itemsPerPage < 1 || itemsPerPage > 100) {
            throw new IllegalArgumentException("itemsPerPage must be between 1 and 100");
        }
        var requestBody = new HashMap<String, Object>();
        if (filters != null) {
            if (filters.containsKey("data")) {
                throw new IllegalArgumentException("Product-offer read filters must be top-level keys, without a data wrapper");
            }
            requestBody.putAll(filters);
        }
        requestBody.put("currentPage", currentPage);
        requestBody.put("itemsPerPage", itemsPerPage);
        var json = gson.toJson(requestBody);
        var request = HttpRequest.newBuilder(productOfferReadUri)
                .timeout(responseTimeout)
                .header("Authorization", "Basic " + credentials)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .build();
        return sendOfferRequest(request, "Product-offer page " + currentPage, stopCheckpoint);
    }

    private String sendOfferRequest(HttpRequest request, String operation, @Nullable Runnable stopCheckpoint)
            throws IOException, InterruptedException {
        var retryDelay = INITIAL_RETRY_DELAY_MILLISECONDS;
        for (int attempt = 0; ; attempt++) {
            if (stopCheckpoint != null) stopCheckpoint.run();
            communicationLogger.log(INFO, () -> "Requesting " + operation);
            HttpResponse<String> response;
            try {
                response = sendRequest(request, stopCheckpoint);
            } catch (IOException e) {
                if (attempt == MAX_REQUEST_RETRIES) {
                    throw new IOException("%s failed after %d attempts".formatted(operation, attempt + 1), e);
                }
                communicationLogger.log(WARNING, "%s transport failure; retrying in %d ms".formatted(operation, retryDelay), e);
                waitBeforeRetry(retryDelay, stopCheckpoint);
                retryDelay *= 2;
                continue;
            }
            // Access to campaigns can be denied even for a valid product-offer account.
            if (request.uri().equals(productOfferReadUri)) checkAuthenticationError(response);
            int status = response.statusCode();
            communicationLogger.log(INFO, () -> "Received %s HTTP %d".formatted(operation, status));
            if (status == HTTP_OK) {
                return response.body();
            }
            boolean retryable = status == 429 || status == HTTP_INTERNAL_ERROR
                    || status == HTTP_BAD_GATEWAY || status == HTTP_GATEWAY_TIMEOUT;
            if (!retryable || attempt == MAX_REQUEST_RETRIES) {
                throw new IOException("%s returned HTTP %d".formatted(operation, status));
            }
            communicationLogger.log(WARNING, "%s returned HTTP %d; retrying in %d ms".formatted(operation, status, retryDelay));
            waitBeforeRetry(retryDelay, stopCheckpoint);
            retryDelay *= 2;
        }
    }

    /** Resolve the current account's active offers against the eligible offers of active campaigns. */
    public List<CampaignRating> readCampaignRatings(List<ProductOfferPage> pages, Runnable checkpoint)
            throws IOException, InterruptedException {
        checkpoint.run();
        return CampaignRatingReader.read(pages, (resource, body) -> {
            // Also pace the first call after the terminal product_offer/read page.
            waitBeforeRetry(PRODUCT_OFFER_PAGE_DELAY_MILLISECONDS, checkpoint);
            var request = HttpRequest.newBuilder(productOfferReadUri.resolve("../" + resource))
                    .timeout(responseTimeout)
                    .header("Authorization", "Basic " + credentials)
                    .header("Accept", "application/json");
            if (body != null) {
                request.header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(gson.toJson(body)));
            }
            var json = sendOfferRequest(request.build(), resource, checkpoint);
            checkpoint.run();
            try {
                return objectMapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(json);
            } catch (JacksonException e) {
                throw new IOException("Invalid JSON from " + resource, e);
            }
        });
    }

    /**
     * Decodes a successful offer response, preserving undocumented offer fields.
     * Only an explicit false {@code isError} and an actual results array indicate success.
     */
    public ProductOfferResponse parseProductOffers(String json) {
        return decodeProductOffers(ProductOfferPage.parse(1, json));
    }

    private ProductOfferResponse decodeProductOffers(ProductOfferPage page) {
        try {
            return objectMapper.readerFor(ProductOfferResponse.class)
                    .with(JsonNodeFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                    .without(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES)
                    .readValue(page.body());
        } catch (JacksonException e) {
            throw new IllegalArgumentException("Could not decode product-offer response: " + e.getMessage(), e);
        }
    }

    /** Reads all offer pages, including inactive and End of Life offers when no status filter is supplied. */
    public List<ProductOffer> readProductOffers(Map<String, Object> filters) throws IOException, InterruptedException {
        return readProductOffers(filters, (page, body) -> {});
    }

    /**
     * Reads all pages and invokes {@code rawResponseConsumer} before each page is decoded.
     * The final empty page is also delivered. Any fetch, capture or decoding failure aborts the read.
     */
    public List<ProductOffer> readProductOffers(Map<String, Object> filters, ProductOfferPageConsumer rawResponseConsumer)
            throws IOException, InterruptedException {
        Objects.requireNonNull(rawResponseConsumer, "Raw response consumer is required");
        var offers = new ArrayList<ProductOffer>();
        readProductOfferPages(filters, rawResponseConsumer,
                page -> offers.addAll(decodeProductOffers(page).results()), null);
        return offers;
    }

    /** Read the complete unfiltered snapshot, including the terminal empty page, without typed offer decoding. */
    public List<ProductOfferPage> readProductOfferPages(Runnable checkpoint) throws IOException, InterruptedException {
        Objects.requireNonNull(checkpoint, "Stop checkpoint is required");
        var pages = new ArrayList<ProductOfferPage>();
        readProductOfferPages(Map.of(), (page, body) -> {}, pages::add, checkpoint);
        return List.copyOf(pages);
    }

    private void readProductOfferPages(Map<String, Object> filters, ProductOfferPageConsumer rawResponseConsumer,
                                       Consumer<ProductOfferPage> onPage, @Nullable Runnable stopCheckpoint)
            throws IOException, InterruptedException {
        var seen = new HashSet<List<JsonNode>>();
        for (int currentPage = 1; ; currentPage++) {
            var body = readProductOffersRaw(filters, currentPage, 100, stopCheckpoint);
            if (stopCheckpoint != null) stopCheckpoint.run();
            rawResponseConsumer.accept(currentPage, body);
            ProductOfferPage page;
            try {
                page = ProductOfferPage.parse(currentPage, body);
                if (!seen.add(page.results())) {
                    throw new IllegalArgumentException("Repeated results during pagination");
                }
                onPage.accept(page);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("Product-offer page %d: %s".formatted(currentPage, e.getMessage()), e);
            }
            if (page.results().isEmpty()) return;
            waitBeforeRetry(PRODUCT_OFFER_PAGE_DELAY_MILLISECONDS, stopCheckpoint);
        }
    }

    public CountResponse countOrderRequest() throws IOException, InterruptedException {
        var receivedJSON = countOrderRequestRaw("");
        CountResponse counterResponse = null;
        if (receivedJSON != null) {
            communicationLogger.log(FINE, () -> "Full response body: %s".formatted(receivedJSON));
            try {
                var typeRef = new TypeReference<SingleResponse<CountResponse>>() {
                    @Override
                    public Type getType() {
                        return objectMapper.getTypeFactory().constructParametricType(SingleResponse.class, CountResponse.class);
                    }
                };
                var response = objectMapper.readValue(receivedJSON, typeRef);

                if (response.isError) {
                    errorLogger.log(SEVERE, "Received error response %s".formatted(Arrays.toString(response.messages)));
                    if (Arrays.stream(response.messages).anyMatch(x -> x.contains("Invalid vendor ip"))) {
                        errorLogger.log(INFO, "Please register your IP address in the EMAG dashboard for user %s.".formatted(emagUser));
                    }
                } else {
                    jsonLogger.log(FINE, () -> "Decoded JSON: %s".formatted(response));
                    counterResponse = response.results;
                }
            } catch (MismatchedInputException e) {
                String msg = "JSON decoded ended with error %s".formatted(e.getMessage());
                errorLogger.log(SEVERE, msg);
                errorLogger.log(SEVERE, receivedJSON);
                throw new RuntimeException(msg, e);
            }
        }
        return counterResponse;
    }

    public String countOrderRequestRaw(String requestBody) throws IOException, InterruptedException {
        var httpRequest = HttpRequest.newBuilder()
                .uri(URI.create(countOrders))
                .timeout(responseTimeout)
                .header("Authorization", "Basic " + credentials)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(requestBody)).build();
        var httpResponse = sendRequest(httpRequest);
        checkAuthenticationError(httpResponse);
        int statusCode = httpResponse.statusCode();
        communicationLogger.log(FINE, "Status code = " + statusCode);
        String receivedJSON = null;
        if (statusCode == HTTP_OK) {
            receivedJSON = httpResponse.body();
        }
        return receivedJSON;
    }

    public <T> List<T> readRequest(String category, Map<String, Object> filter, Map<String, Object> data, Class<T> responseClass) throws IOException, InterruptedException {
        return readRequest(category, filter, data, responseClass, null);
    }

    /** The optional checkpoint can throw to stop during a page request or retry delay. */
    public <T> List<T> readRequest(String category, Map<String, Object> filter, Map<String, Object> data,
                                   Class<T> responseClass, @Nullable Runnable stopCheckpoint)
            throws IOException, InterruptedException {
        return emagRequest(emagROApi3 + "/" + category + "/read", true, filter, data, responseClass, stopCheckpoint);
    }

    public <T> @NonNull ArrayList<T> emagRequest(String url, boolean post, Map<String, Object> filter, Map<String, Object> data, Class<T> responseClass) throws InterruptedException {
        return emagRequest(url, post, filter, data, responseClass, null);
    }

    <T> @NonNull ArrayList<T> emagRequest(String url, boolean post, Map<String, Object> filter,
                                          Map<String, Object> data, Class<T> responseClass,
                                          @Nullable Runnable stopCheckpoint) throws InterruptedException {
        var page = 0;
        var finished = false;
        var jsonInput = new HashMap<String, Object>(
                Map.of("itemsPerPage", 100)
        );
        if (filter != null && !filter.isEmpty()) {
            jsonInput.putAll(filter);
        }
        if (data != null && !data.isEmpty()) {
            jsonInput.put("data", data);
        }
        var accumulatedResponses = new ArrayList<T>();
        var retryCount = MAX_REQUEST_RETRIES;
        var retryDelay = INITIAL_RETRY_DELAY_MILLISECONDS;
        while (!finished) {
            if (stopCheckpoint != null) {
                stopCheckpoint.run();
            }
            page++;
            jsonInput.put("currentPage", page);
            // Filter items are on the first level together with the pagination items.
            // The data item, which is also on the first level, is used only for submitting data.
            var jsonAsString = gson.toJson(jsonInput);
            jsonLogger.log(FINE, "JSON = " + jsonAsString);
            var httpRequestBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(responseTimeout)
                    .header("Authorization", "Basic " + credentials)
                    .header("Content-Type", "application/json");
            var httpRequest = post ? httpRequestBuilder.POST(HttpRequest.BodyPublishers.ofString(jsonAsString)).build() : httpRequestBuilder.GET().build();
            communicationLogger.log(INFO, () -> "Sent " + jsonAsString);
            try {
                var httpResponse = sendRequest(httpRequest, stopCheckpoint);
                checkAuthenticationError(httpResponse);
                int statusCode = httpResponse.statusCode();
                communicationLogger.log(FINE, "Status code = " + statusCode);
                if (statusCode == HTTP_OK) {
                    retryCount = MAX_REQUEST_RETRIES;
                    retryDelay = INITIAL_RETRY_DELAY_MILLISECONDS;
                    String receivedJSON = httpResponse.body();
                    communicationLogger.log(INFO, () -> "Received " + receivedJSON);
                    try {
                        //var responseItemClass = TypeToken.getParameterized(Response.class, responseClass);
                        //Response<T> response = gson.fromJson(receivedJSON, responseItemClass.getType());
                        var typeRef = new TypeReference<Response<T>>() {
                            @Override
                            public Type getType() {
                                return objectMapper.getTypeFactory().constructParametricType(Response.class, responseClass);
                            }
                        };
                        var response = objectMapper.readValue(receivedJSON, typeRef);

                        if (response.isError) {
                            errorLogger.log(SEVERE, "Received error response %s".formatted(Arrays.toString(response.messages)));
                            if (Arrays.stream(response.messages).anyMatch(x -> x.contains("Invalid vendor ip"))) {
                                errorLogger.log(INFO, "Please register your IP address in the EMAG dashboard for user %s.".formatted(emagUser));
                                finished = true;
                            }
                        } else {
                            errorLogger.log(INFO, () -> "Received %d items.".formatted(response.results.length));
                            jsonLogger.log(FINE, () -> "Decoded JSON: %s".formatted(response));
                            if (response.results.length > 0) {
                                accumulatedResponses.addAll(Arrays.asList(response.results));
                            } else {
                                finished = true;
                            }
                        }
                    } catch (MismatchedInputException e) {
                        String message = "JSON decoded ended with error %s".formatted(e.getMessage());
                        errorLogger.log(SEVERE, message);
                        errorLogger.log(SEVERE, receivedJSON);
                        throw new RuntimeException(message, e);
                    }
                } else if (statusCode == HTTP_FORBIDDEN) {
                    errorLogger.log(SEVERE, "Received 403 for user %s, please check your password.".formatted(emagUser));
                    finished = true;
                } else if ((statusCode == HTTP_INTERNAL_ERROR || statusCode == HTTP_BAD_GATEWAY || statusCode == HTTP_GATEWAY_TIMEOUT) && retryCount > 0) {
                    errorLogger.log(WARNING, "Received %d, retrying, retryCount=%d, retryDelay=%d s".formatted(statusCode, retryCount, retryDelay / 1000));
                    retryCount--;
                    waitBeforeRetry(retryDelay, stopCheckpoint);
                    retryDelay *= 2; // Double delay
                    page--; // Refetch the same page.
                } else {
                    logger.log(SEVERE, "Received error status %s".formatted(statusCode));
                    throw new RuntimeException(String.format("Emag API error %d", statusCode));
                }
            } catch (IOException e) {
                if (retryCount > 0) {
                    logger.log(WARNING, "Received IOException %s, retrying, retryCount=%d, retryDelay=%d s".formatted(e, retryCount, retryDelay / 1000));
                } else {
                    throw new RuntimeException("Received IOException", e);
                }
                retryCount--;
                waitBeforeRetry(retryDelay, stopCheckpoint);
                retryDelay *= 2; // Double delay
                page--; // Refetch the same page.
            }
        }
        return accumulatedResponses;
    }

    private void waitBeforeRetry(long delay, @Nullable Runnable stopCheckpoint) throws InterruptedException {
        if (stopCheckpoint == null) {
            sleeper.sleep(delay);
            return;
        }
        while (delay > 0) {
            stopCheckpoint.run();
            var sleepTime = Math.min(delay, STOP_CHECK_INTERVAL_MS);
            sleeper.sleep(sleepTime);
            delay -= sleepTime;
        }
    }

    private void checkAuthenticationError(HttpResponse<String> httpResponse) {
        var status = httpResponse.statusCode();
        if (status ==HTTP_UNAUTHORIZED || status==HTTP_FORBIDDEN) {
            logger.log(WARNING, "Authentication error for alias %s user %s, status code %s".formatted(alias, emagUser, status));
            EmagAccounts.invalidAccount(emagUser);
        }
    }

    public static void setAPILogLevel(Level level) {
        logger.setLevel(level);
        for (Handler handler : logger.getHandlers()) {
            handler.setLevel(level);
        }
        for (Handler handler : logger.getParent().getHandlers()) {
            handler.setLevel(level);
        }
    }
}
