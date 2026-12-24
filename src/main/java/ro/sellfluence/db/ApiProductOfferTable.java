package ro.sellfluence.db;

import ro.sellfluence.emagapi.CampaignRating;
import ro.sellfluence.emagapi.ProductOfferPage;
import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;

/** Writes complete product_offer/read responses and their queryable fields in the caller's transaction. */
final class ApiProductOfferTable {
    private static final Logger logger = Logger.getLogger(ApiProductOfferTable.class.getName());

    private ApiProductOfferTable() {}

    static int storeSnapshot(Connection db, UUID vendorId, LocalDate fetchDate, Instant fetchedAt,
                             List<ProductOfferPage> pages, Optional<List<CampaignRating>> ratings,
                             Runnable checkpoint) throws SQLException {
        if (db.getAutoCommit()) throw new SQLException("API product offers require an active transaction");
        if (pages.isEmpty()) throw new IllegalArgumentException("Missing product-offer pages");
        int count = 0;
        for (int i = 0; i < pages.size(); i++) {
            var page = pages.get(i);
            if (page.pageNumber() != i + 1 || page.results().isEmpty() != (i == pages.size() - 1)) {
                throw new IllegalArgumentException("Expected consecutive product-offer pages ending with one empty page");
            }
            count += page.results().size();
        }

        checkpoint.run();
        // Lock the parent before replacing the page tree. All descendants cascade from their page.
        try (var statement = db.prepareStatement("""
                INSERT INTO api_product_offer_snapshot (vendor_id, fetch_date, fetched_at, offer_count, page_count)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT (vendor_id, fetch_date) DO UPDATE
                    SET fetched_at = EXCLUDED.fetched_at, offer_count = EXCLUDED.offer_count, page_count = EXCLUDED.page_count,
                        campaign_ratings_enabled = TRUE
                """)) {
            statement.setObject(1, vendorId);
            statement.setObject(2, fetchDate);
            statement.setObject(3, fetchedAt.atOffset(ZoneOffset.UTC));
            statement.setInt(4, count);
            statement.setInt(5, pages.size());
            statement.executeUpdate();
        }
        try (var statement = db.prepareStatement("DELETE FROM api_product_offer_page WHERE vendor_id = ? AND fetch_date = ?")) {
            statement.setObject(1, vendorId);
            statement.setObject(2, fetchDate);
            statement.executeUpdate();
        }
        var warnings = new LinkedHashSet<String>();
        try (var pageInsert = db.prepareStatement("""
                    INSERT INTO api_product_offer_page (vendor_id, fetch_date, page_number, body) VALUES (?, ?, ?, ?::json)
                    """);
             var offer = insert(db, "api_product_offer", """
                    vendor_id, fetch_date, page_number, position, id, category_id, vendor_category_id, part_number_key,
                    source_language, name, part_number, description, brand, brand_name, content_details_source_language,
                    force_images_download, images_overwrite, family_id, family_name, family_type_id, url, warranty,
                    ean, barcode, status, sale_price, recommended_price, min_sale_price, max_sale_price, currency_type,
                    currency, supply_lead_time, start_date, vat_id, emag_club, offer_details_id, offer_details_warranty_type,
                    offer_details_supply_lead_time, offer_details_emag_club, offer_details_offer_condition, safety_information,
                    manufacturer, eu_representative, green_tax, number_of_offers, buy_button_rank, best_offer_sale_price,
                    best_offer_recommended_price, main_offer_price, ownership, general_stock, estimated_stock,
                    campaign_object_id, campaign_object_name, campaign_id, campaign_name, auto_translated, fulfillment_type,
                    genius_computed, genius_eligibility, genius_eligibility_type, recycle_warranties, has_smart_deals_badge,
                    reversible_vat_charging, rrp_guidelines
                    """);
             var image = child(db, "image", "position, display_type, url");
             var characteristic = child(db, "characteristic", "position, id, value, tag");
             var attachment = child(db, "attachment", "position, id, url");
             var warehouse = child(db, "warehouse_value", "kind, position, warehouse_id, value");
             var band = child(db, "stock_aging_band", "band, value");
             var status = child(db, "validation_status", "kind, position, value, description");
             var issue = child(db, "validation_issue", """
                    status_kind, status_position, kind, position, code, section, description, value, identifier, extra_info
                    """);
             var message = child(db, "validation_message", """
                    status_kind, status_position, issue_kind, issue_position, language, message
                    """)) {
            var batches = List.of(offer, image, characteristic, attachment, warehouse, band, status, issue, message);
            for (var page : pages) {
                checkpoint.run();
                pageInsert.setObject(1, vendorId);
                pageInsert.setObject(2, fetchDate);
                pageInsert.setInt(3, page.pageNumber());
                pageInsert.setString(4, page.body());
                pageInsert.executeUpdate();
                for (int i = 0; i < page.results().size(); i++) {
                    checkpoint.run();
                    var key = new OfferKey(vendorId, fetchDate, page.pageNumber(), i);
                    try (var item = new Fields(page.results().get(i), "results[]", warnings)) {
                        addOffer(offer, key, item);
                        item.each("images", (position, row) ->
                                key.add(image, position, row.integer("display_type"), row.text("url")));
                        item.each("characteristics", (position, row) ->
                                key.add(characteristic, position, row.id("id"), row.text("value"), row.text("tag")));
                        item.each("attachments", (position, row) ->
                                key.add(attachment, position, row.id("id"), row.text("url")));
                        for (var kind : List.of("stock", "handling_time", "availability")) {
                            item.each(kind, (position, row) ->
                                    key.add(warehouse, kind, position, row.id("warehouse_id"), row.integer("value")));
                        }
                        try (var bands = item.object("stock_2p_aging_bands")) {
                            for (var name : bands.source.propertyNames()) {
                                if (bands.validKey(name)) key.add(band, name, bands.integer(name));
                            }
                        }
                        try (var single = item.object("offer_validation_status")) {
                            if (single.source.isObject()) {
                                addStatus(key, status, issue, message, "offer_validation_status", 0, single);
                            }
                        }
                        for (var kind : List.of("validation_status", "translation_validation_status")) {
                            item.each(kind, (position, row) -> addStatus(key, status, issue, message, kind, position, row));
                        }
                    }
                }
                // Bound JDBC batch sizes by a single API page and respect parent-before-child insert order.
                for (var batch : batches) {
                    checkpoint.run();
                    batch.executeBatch();
                }
            }
        }
        checkpoint.run();
        storeRatings(db, vendorId, fetchDate, ratings);
        if (!warnings.isEmpty()) {
            logger.warning(() -> "API offer fields retained only in original pages for vendor %s on %s: %s"
                    .formatted(vendorId, fetchDate, warnings));
        }
        checkpoint.run();
        return count;
    }

    private static void storeRatings(Connection db, UUID vendorId, LocalDate date,
                                     Optional<List<CampaignRating>> ratings) throws SQLException {
        // On a campaign request failure keep a same-day observation only while its active listing still exists.
        try (var clear = db.prepareStatement("""
                DELETE FROM api_product_offer_rating r WHERE vendor_id = ? AND fetch_date = ?
                  AND (? OR NOT EXISTS (
                      SELECT 1 FROM api_product_offer a
                      WHERE a.vendor_id = r.vendor_id AND a.fetch_date = r.fetch_date
                          AND a.id = r.offer_id AND a.status = 1
                          AND regexp_replace(a.part_number_key, '^[[:space:]]+|[[:space:]]+$', '', 'g') = r.pnk))
                """)) {
            clear.setObject(1, vendorId);
            clear.setObject(2, date);
            clear.setBoolean(3, ratings.isPresent());
            clear.executeUpdate();
        }
        if (ratings.isEmpty()) return;
        try (var insert = db.prepareStatement("""
                INSERT INTO api_product_offer_rating (vendor_id, fetch_date, offer_id, pnk, campaign_id, performance)
                VALUES (?, ?, ?, ?, ?, ?)
                """)) {
            for (var rating : ratings.get()) {
                insert.setObject(1, vendorId);
                insert.setObject(2, date);
                insert.setLong(3, rating.offerId());
                insert.setString(4, rating.pnk());
                insert.setLong(5, rating.campaignId());
                insert.setInt(6, rating.performance());
                insert.addBatch();
            }
            insert.executeBatch();
        }
    }

    private static void addOffer(PreparedStatement statement, OfferKey key, Fields item) throws SQLException {
        var db = statement.getConnection();
        try (var content = item.object("content_details");
             var family = item.object("family");
             var details = item.object("offer_details");
             var campaign = item.object("campaign")) {
            key.add(statement, item.id("id"), item.id("category_id"), item.id("vendor_category_id"),
                    item.text("part_number_key"), item.text("source_language"), item.text("name"), item.text("part_number"),
                    item.text("description"), item.text("brand"), item.text("brand_name"), content.text("source_language"),
                    item.integer("force_images_download"), item.integer("images_overwrite"), family.id("id"),
                    family.text("name"), family.id("family_type_id"), item.text("url"), item.integer("warranty"),
                    item.array(db, "ean", "text"), item.array(db, "barcode", "text"), item.integer("status"),
                    item.decimal("sale_price"), item.decimal("recommended_price"), item.decimal("min_sale_price"),
                    item.decimal("max_sale_price"), item.text("currency_type"), item.text("currency"),
                    item.integer("supply_lead_time"), item.array(db, "start_date", "date"), item.id("vat_id"),
                    item.integer("emag_club"), details.id("id"), details.integer("warranty_type"),
                    details.integer("supply_lead_time"), details.integer("emag_club"), details.integer("offer_condition"),
                    item.text("safety_information"), item.bool("manufacturer"), item.bool("eu_representative"),
                    item.decimal("green_tax"), item.integer("number_of_offers"), item.integer("buy_button_rank"),
                    item.decimal("best_offer_sale_price"), item.decimal("best_offer_recommended_price"),
                    item.decimal("main_offer_price"), item.bool("ownership"), item.integer("general_stock"),
                    item.integer("estimated_stock"), campaign.id("id"), campaign.text("name"), item.id("campaign_id"),
                    item.text("campaign_name"), item.integer("auto_translated"), item.integer("fulfillment_type"),
                    item.integer("genius_computed"), item.integer("genius_eligibility"), item.integer("genius_eligibility_type"),
                    item.integer("recycleWarranties"), item.bool("has_smart_deals_badge"),
                    item.bool("reversible_vat_charging"), item.text("rrp_guidelines"));
            // No stable element type has been established for these fields. Keep them in the page archive.
            item.get("commission");
            item.get("offer_properties");
            item.get("doc_errors");
        }
    }

    private static void addStatus(OfferKey key, PreparedStatement status, PreparedStatement issue, PreparedStatement message,
                                  String kind, int position, Fields row) throws SQLException {
        key.add(status, kind, position, row.integer("value"), row.text("description"));
        try (var errors = row.object("errors")) {
            for (var severity : List.of("errors", "warnings", "info")) {
                errors.each(severity, (index, detail) -> {
                    key.add(issue, kind, position, severity, index, detail.text("code"), detail.text("section"),
                            detail.text("description"), detail.text("value"), detail.text("identifier"), detail.text("extraInfo"));
                    try (var translations = detail.object("message")) {
                        for (var language : translations.source.propertyNames()) {
                            if (translations.validKey(language)) {
                                key.add(message, kind, position, severity, index, language, translations.text(language));
                            }
                        }
                    }
                });
            }
        }
    }

    private static PreparedStatement child(Connection db, String suffix, String columns) throws SQLException {
        return insert(db, "api_product_offer_" + suffix, "vendor_id, fetch_date, page_number, offer_position, " + columns);
    }

    private static PreparedStatement insert(Connection db, String table, String columns) throws SQLException {
        var placeholders = String.join(", ", Collections.nCopies(columns.split(",").length, "?"));
        return db.prepareStatement("INSERT INTO " + table + " (" + columns + ") VALUES (" + placeholders + ")");
    }

    private record OfferKey(UUID vendor, LocalDate day, int page, int position) {
        void add(PreparedStatement statement, Object... values) throws SQLException {
            statement.setObject(1, vendor);
            statement.setObject(2, day);
            statement.setInt(3, page);
            statement.setInt(4, position);
            for (int i = 0; i < values.length; i++) statement.setObject(i + 5, values[i]);
            statement.addBatch();
        }
    }

    @FunctionalInterface
    private interface ElementConsumer {
        void accept(int position, Fields item) throws SQLException;
    }

    /** Coerce each field independently. One unexpected value must not prevent archiving the other fields. */
    private static final class Fields implements AutoCloseable {
        private final JsonNode source;
        private final String path;
        private final Set<String> warnings;
        private final Set<String> unused;

        Fields(JsonNode source, String path, Set<String> warnings) {
            this.source = source;
            this.path = path;
            this.warnings = warnings;
            this.unused = new HashSet<>(source.propertyNames());
        }

        @Override
        public void close() {
            for (var name : unused) warnings.add(path + "." + name + " (unmapped)");
        }

        private JsonNode get(String name) {
            unused.remove(name);
            return source.path(name);
        }

        private boolean validKey(String name) {
            return name.indexOf('\0') < 0;
        }

        private void incompatible(String name, JsonNode node, String expected) {
            if (!node.isMissingNode() && !node.isNull()) {
                warnings.add(path + "." + name + " (expected " + expected + ", received " + node.getNodeType() + ")");
            }
        }

        Fields object(String name) {
            var node = get(name);
            if (!node.isObject()) incompatible(name, node, "object");
            return new Fields(node, path + "." + name, warnings);
        }

        void each(String name, ElementConsumer consume) throws SQLException {
            var array = get(name);
            if (!array.isArray()) {
                incompatible(name, array, "array");
                return;
            }
            for (int i = 0; i < array.size(); i++) {
                var node = array.get(i);
                if (!node.isObject()) {
                    incompatible(name + "[]", node, "object");
                    // Preserve an unknown stock entry so summing the remaining warehouses cannot
                    // silently understate the quantity when general_stock is unavailable.
                    if (!name.equals("stock")) continue;
                }
                try (var fields = new Fields(node, path + "." + name + "[]", warnings)) {
                    consume.accept(i, fields);
                }
            }
        }

        String text(String name) {
            var node = get(name);
            if (node.isValueNode() && !node.isNull() && node.asString().indexOf('\0') < 0) return node.asString();
            incompatible(name, node, "text");
            return null;
        }

        Long id(String name) {
            var node = get(name);
            if (node.isIntegralNumber() && node.canConvertToLong()) return node.longValue();
            try {
                if (node.isString()) return Long.valueOf(node.stringValue());
            } catch (NumberFormatException ignored) {
                // The original value remains in the page.
            }
            incompatible(name, node, "bigint");
            return null;
        }

        Integer integer(String name) {
            var value = id(name);
            if (value == null) return null;
            if (value >= Integer.MIN_VALUE && value <= Integer.MAX_VALUE) return value.intValue();
            incompatible(name, get(name), "integer");
            return null;
        }

        BigDecimal decimal(String name) {
            var node = get(name);
            try {
                if (node.isNumber() || node.isString()) {
                    var value = node.isNumber() ? node.decimalValue() : new BigDecimal(node.stringValue());
                    // Keep values outside PostgreSQL NUMERIC's range in the original response only.
                    if (value.scale() <= 16383 && (long) value.precision() - value.scale() <= 131072) return value;
                }
            } catch (NumberFormatException ignored) {
                // A non-numeric string is an incompatible field.
            }
            incompatible(name, node, "numeric");
            return null;
        }

        Boolean bool(String name) {
            var node = get(name);
            if (node.isBoolean()) return node.booleanValue();
            if (node.isString() || node.isIntegralNumber()) {
                switch (node.asString()) {
                    case "1", "true" -> { return true; }
                    case "0", "false" -> { return false; }
                }
            }
            incompatible(name, node, "boolean");
            return null;
        }

        java.sql.Array array(Connection db, String name, String type) throws SQLException {
            var array = get(name);
            if (!array.isArray()) {
                incompatible(name, array, type + "[]");
                return null;
            }
            var values = new String[array.size()];
            for (int i = 0; i < values.length; i++) {
                var node = array.get(i);
                if (node.isNull()) continue;
                if (node.isString() || node.isIntegralNumber()) {
                    var text = node.asString();
                    if (type.equals("text") && text.indexOf('\0') < 0) {
                        values[i] = text;
                        continue;
                    }
                    if (type.equals("date")) {
                        try {
                            var day = LocalDate.parse(text);
                            if (day.getYear() >= 1 && day.getYear() <= 9999) {
                                values[i] = day.toString();
                                continue;
                            }
                        } catch (DateTimeException ignored) {
                            // Invalid dates stay null at their original array position.
                        }
                    }
                }
                incompatible(name + "[]", node, type);
            }
            return db.createArrayOf(type, values);
        }
    }
}
