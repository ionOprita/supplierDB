package ro.sellfluence.emagapi;

import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Collect only campaign ratings that can be attributed to this seller's active listings. */
final class CampaignRatingReader {
    private static final int MAX_CAMPAIGNS = 3;
    private static final int CATALOG_SIZE = 100;
    private static final int PAGE_SIZE = 50;

    @FunctionalInterface
    interface Request {
        JsonNode read(String resource, @Nullable Map<String, Integer> body) throws IOException, InterruptedException;
    }

    private record Listing(long id, String pnk) {
        static Listing from(JsonNode item, String idField, String pnkField) {
            var pnk = item.path(pnkField);
            return new Listing(identifier(item.path(idField)), pnk.isString() ? pnk.stringValue().strip() : "");
        }
    }

    // A fractional or overflowing id must never be rounded into the id of a different offer.
    private static long identifier(JsonNode node) {
        if (node.isIntegralNumber() && node.canConvertToLong()) return node.longValue();
        if (node.isString()) {
            try {
                return Long.parseLong(node.stringValue());
            } catch (NumberFormatException ignored) {
                return 0;
            }
        }
        return 0;
    }

    private final Set<Listing> wanted = new HashSet<>();
    private final Map<Listing, CampaignRating> ratings = new LinkedHashMap<>();
    private final Request request;

    private CampaignRatingReader(List<ProductOfferPage> pages, Request request) {
        this.request = request;
        var duplicates = new HashSet<Listing>();
        for (var page : pages) {
            for (var item : page.results()) {
                if (!"1".equals(item.path("status").asString(""))) continue;
                var listing = Listing.from(item, "id", "part_number_key");
                if (listing.id > 0 && !listing.pnk.isEmpty() && !wanted.add(listing)) duplicates.add(listing);
            }
        }
        wanted.removeAll(duplicates);
    }

    static List<CampaignRating> read(List<ProductOfferPage> pages, Request request) throws IOException, InterruptedException {
        var reader = new CampaignRatingReader(pages, request);
        if (!reader.wanted.isEmpty()) reader.readCampaigns();
        return List.copyOf(reader.ratings.values());
    }

    private void readCampaigns() throws IOException, InterruptedException {
        var visited = new HashSet<Long>();
        for (int page = 1; ; page++) {
            var catalog = request.read("campaigns/read", Map.of(
                    "status", 1, "currentPage", page, "itemsPerPage", CATALOG_SIZE));
            var campaigns = results(catalog, "campaigns/read");
            int previous = visited.size();
            for (var campaign : campaigns) {
                if (!"1".equals(campaign.path("status").asString(""))) continue;
                long id = identifier(campaign.path("id"));
                if (id <= 0 || !visited.add(id)) continue;
                readEligibleOffers(id);
                if (ratings.size() == wanted.size() || visited.size() >= MAX_CAMPAIGNS) return;
            }
            // The status filter is server-side. Avoid crawling the entire catalog if eMAG ignores it.
            if (visited.size() == previous) return;
            var pagination = catalog.path("pagination");
            long pageSize = pagination.path("itemsPerPage").asLong(CATALOG_SIZE);
            long total = pagination.path("totalItems").asLong(-1);
            if (total >= 0 ? page * pageSize >= total : campaigns.size() < pageSize) return;
        }
    }

    private void readEligibleOffers(long campaignId) throws IOException, InterruptedException {
        var resource = "campaigns/" + campaignId + "/eligible-offers?pageSize=" + PAGE_SIZE;
        var cursors = new HashSet<Long>();
        String path = resource;
        while (true) {
            var page = request.read(path, null);
            var offers = results(page, path);
            if (offers.isEmpty()) return;
            for (var offer : offers) addRating(campaignId, offer);
            if (ratings.size() == wanted.size()) return;

            // eMAG can return a next URL even on a short page. Only reuse its numeric cursor.
            var pagination = page.path("pagination");
            var next = pagination.path("next");
            if (next.isMissingNode()) {
                if (!pagination.hasNonNull("lastId") && offers.size() < PAGE_SIZE) return;
            } else if (next.isNull() || next.asString("").isBlank() || next.isBoolean() && !next.booleanValue()) {
                return;
            }
            long cursor = identifier(pagination.hasNonNull("lastId") ? pagination.get("lastId")
                    : offers.get(offers.size() - 1).path("ext_id"));
            if (cursor <= 0 || !cursors.add(cursor)) throw new IOException("Invalid or repeated cursor for " + resource);
            path = resource + "&lastId=" + cursor;
        }
    }

    private static JsonNode results(JsonNode page, String resource) throws IOException {
        if (page == null || !page.path("isError").isBoolean() || page.path("isError").booleanValue()
                || !page.path("results").isArray()) {
            throw new IOException("Unsuccessful or malformed eMAG response from " + resource);
        }
        for (var item : page.get("results")) {
            if (!item.isObject() || item.path("isError").asBoolean(false)) {
                throw new IOException("Invalid eMAG result from " + resource);
            }
        }
        return page.get("results");
    }

    private void addRating(long campaignId, JsonNode offer) {
        var listing = Listing.from(offer, "ext_id", "pnk");
        if (!wanted.contains(listing)) return;
        if (offer.hasNonNull("campaign_id") && identifier(offer.get("campaign_id")) != campaignId) return;
        // product_performance is the observed field. v4.5.2 names it max_product_performance.
        var code = offer.hasNonNull("product_performance") ? offer.get("product_performance")
                : offer.path("max_product_performance");
        var value = code.asString("");
        if (value.length() != 1 || value.charAt(0) < '1' || value.charAt(0) > '5') return;
        var rating = new CampaignRating(listing.id, listing.pnk, campaignId, Integer.parseInt(value));
        var previous = ratings.putIfAbsent(listing, rating);
        if (previous != null && previous.performance() != rating.performance()) {
            // Conflicting observations do not establish a rating, even if a later campaign repeats one.
            ratings.remove(listing);
            wanted.remove(listing);
        }
    }
}
