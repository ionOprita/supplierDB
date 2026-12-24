package ro.sellfluence.emagapi;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.cfg.JsonNodeFeature;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.logging.Logger;

/** A successful product_offer/read page. Keep the source text independent of any offer field mappings. */
public record ProductOfferPage(int pageNumber, String body, List<JsonNode> results) {
    private static final Logger logger = Logger.getLogger(ProductOfferPage.class.getName());
    private static final Set<String> ENVELOPE_FIELDS = Set.of("isError", "messages", "errors", "results");
    private static final JsonMapper mapper = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(JsonNodeFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .disable(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES)
            .build();

    public ProductOfferPage {
        if (pageNumber < 1) throw new IllegalArgumentException("Page numbers start at 1");
        Objects.requireNonNull(body);
        results = List.copyOf(results);
    }

    /** Validate only the response envelope so changed offer field types cannot prevent capture. */
    public static ProductOfferPage parse(int pageNumber, String body) {
        if (body == null || body.isBlank()) {
            throw new IllegalArgumentException("Product-offer response is empty");
        }
        JsonNode root;
        try {
            root = mapper.readTree(body);
        } catch (JacksonException e) {
            throw new IllegalArgumentException("Could not decode product-offer response: " + e.getMessage(), e);
        }
        if (root == null || !root.isObject()) {
            throw new IllegalArgumentException("Product-offer response must be a JSON object");
        }
        var isError = root.get("isError");
        if (isError == null || !isError.isBoolean()) {
            throw new IllegalArgumentException("Product-offer response must contain a boolean isError");
        }
        if (isError.booleanValue()) {
            throw new IllegalArgumentException("eMAG product_offer/read returned an error: messages=%s, errors=%s"
                    .formatted(root.get("messages"), root.get("errors")));
        }
        var results = root.get("results");
        if (results == null || !results.isArray()) {
            throw new IllegalArgumentException("Successful product-offer response must contain a results array");
        }
        var offers = new ArrayList<JsonNode>(results.size());
        for (var result : results) {
            if (!result.isObject()) {
                throw new IllegalArgumentException("Product-offer results must contain JSON objects");
            }
            offers.add(result);
        }
        var unknown = root.propertyNames().stream().filter(name -> !ENVELOPE_FIELDS.contains(name)).toList();
        if (!unknown.isEmpty()) {
            logger.warning(() -> "Unmapped product_offer/read envelope fields on page %d: %s".formatted(pageNumber, unknown));
        }
        return new ProductOfferPage(pageNumber, body, offers);
    }
}
