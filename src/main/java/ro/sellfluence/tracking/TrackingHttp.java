package ro.sellfluence.tracking;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import ro.sellfluence.tracking.ImportTrackingProviders.ProviderException;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;

final class TrackingHttp {
    record Response(int status, String body) {}

    @FunctionalInterface
    interface Transport {
        Response send(URI uri, String header, String token, String payload) throws IOException, InterruptedException;
    }

    private static final HttpClient CLIENT = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final Transport transport;

    TrackingHttp(Transport transport) { this.transport = transport; }

    static Response send(URI uri, String header, String token, String payload) throws IOException, InterruptedException {
        var request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(30))
                .header("Accept", "application/json").header(header, token);
        if (payload != null) {
            request.header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(payload));
        }
        var response = CLIENT.send(request.build(), HttpResponse.BodyHandlers.limiting(
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8), 4L * 1024 * 1024));
        return new Response(response.statusCode(), response.body());
    }

    Response exchange(URI uri, String header, String token, JsonElement payload) throws IOException, InterruptedException {
        try {
            return transport.send(uri, header, token, payload == null ? null : payload.toString());
        } catch (IOException e) {
            throw new ProviderException("TRANSPORT_ERROR", true);
        } catch (IllegalArgumentException e) {
            // Header validation errors can include the supplied credential in the JDK exception.
            throw new ProviderException("INVALID_CONFIGURATION", false);
        }
    }

    static void requireSuccess(Response response) throws ProviderException {
        if (response.status() != 200) {
            int status = response.status();
            throw new ProviderException("HTTP_" + status, status == 408 || status == 425 || status == 429 || status >= 500);
        }
    }

    static ProviderException invalidResponse() { return new ProviderException("INVALID_RESPONSE", true); }

    static JsonObject parse(Response response) throws ProviderException {
        try {
            var value = JsonParser.parseString(response.body());
            if (value.isJsonObject()) return value.getAsJsonObject();
        } catch (RuntimeException ignored) {
            // JSON parser diagnostics can contain shipment data.
        }
        throw invalidResponse();
    }

    static JsonObject object(JsonObject parent, String key) {
        var value = parent == null ? null : parent.get(key);
        return value != null && value.isJsonObject() ? value.getAsJsonObject() : null;
    }

    static JsonArray array(JsonObject parent, String key) throws ProviderException {
        var value = parent == null ? null : parent.get(key);
        if (value == null || !value.isJsonArray()) throw invalidResponse();
        return value.getAsJsonArray();
    }

    static JsonArray optionalArray(JsonObject parent, String key) throws ProviderException {
        return parent == null || !parent.has(key) || parent.get(key).isJsonNull() ? new JsonArray() : array(parent, key);
    }

    static String field(JsonObject parent, String key) {
        var value = parent == null ? null : parent.get(key);
        return value == null || !value.isJsonPrimitive() ? null : value.getAsString();
    }

    static LocalDate date(String value) throws ProviderException {
        if (value == null || value.isEmpty()) return null;
        try {
            return value.length() == 10 ? LocalDate.parse(value) : LocalDate.parse(value, DateTimeFormatter.ISO_DATE_TIME);
        } catch (DateTimeParseException e) {
            throw invalidResponse();
        }
    }
}
