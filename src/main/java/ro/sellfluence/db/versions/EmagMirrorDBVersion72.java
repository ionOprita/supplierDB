package ro.sellfluence.db.versions;

import java.sql.Connection;
import java.sql.SQLException;

import static ro.sellfluence.db.versions.EmagMirrorDBVersion1.executeStatement;

/** Daily product_offer/read responses and their relational projection, independent of dashboard offers. */
public final class EmagMirrorDBVersion72 {
    private EmagMirrorDBVersion72() {}

    public static void version72(Connection db) throws SQLException {
        executeStatement(db, """
                CREATE TABLE api_product_offer_snapshot (
                    vendor_id UUID NOT NULL REFERENCES vendor (id),
                    fetch_date DATE NOT NULL,
                    fetched_at TIMESTAMPTZ NOT NULL,
                    offer_count INTEGER NOT NULL CHECK (offer_count >= 0),
                    page_count INTEGER NOT NULL CHECK (page_count > 0),
                    PRIMARY KEY (vendor_id, fetch_date)
                )
                """);
        // PostgreSQL JSON preserves the original response text, including numeric spelling and whitespace.
        executeStatement(db, """
                CREATE TABLE api_product_offer_page (
                    vendor_id UUID NOT NULL,
                    fetch_date DATE NOT NULL,
                    page_number INTEGER NOT NULL CHECK (page_number > 0),
                    body JSON NOT NULL,
                    PRIMARY KEY (vendor_id, fetch_date, page_number),
                    FOREIGN KEY (vendor_id, fetch_date) REFERENCES api_product_offer_snapshot ON DELETE CASCADE
                )
                """);
        // Page and zero-based result position remain unambiguous even when identifiers are missing or repeated.
        executeStatement(db, """
                CREATE TABLE api_product_offer (
                    vendor_id UUID NOT NULL,
                    fetch_date DATE NOT NULL,
                    page_number INTEGER NOT NULL,
                    position INTEGER NOT NULL CHECK (position >= 0),
                    id BIGINT,
                    category_id BIGINT,
                    vendor_category_id BIGINT,
                    part_number_key TEXT,
                    source_language TEXT,
                    name TEXT,
                    part_number TEXT,
                    description TEXT,
                    brand TEXT,
                    brand_name TEXT,
                    content_details_source_language TEXT,
                    force_images_download INTEGER,
                    images_overwrite INTEGER,
                    family_id BIGINT,
                    family_name TEXT,
                    family_type_id BIGINT,
                    url TEXT,
                    warranty INTEGER,
                    ean TEXT[],
                    barcode TEXT[],
                    status INTEGER,
                    sale_price NUMERIC,
                    recommended_price NUMERIC,
                    min_sale_price NUMERIC,
                    max_sale_price NUMERIC,
                    currency_type TEXT,
                    currency TEXT,
                    supply_lead_time INTEGER,
                    start_date DATE[],
                    vat_id BIGINT,
                    emag_club INTEGER,
                    offer_details_id BIGINT,
                    offer_details_warranty_type INTEGER,
                    offer_details_supply_lead_time INTEGER,
                    offer_details_emag_club INTEGER,
                    offer_details_offer_condition INTEGER,
                    safety_information TEXT,
                    manufacturer BOOLEAN,
                    eu_representative BOOLEAN,
                    green_tax NUMERIC,
                    number_of_offers INTEGER,
                    buy_button_rank INTEGER,
                    best_offer_sale_price NUMERIC,
                    best_offer_recommended_price NUMERIC,
                    main_offer_price NUMERIC,
                    ownership BOOLEAN,
                    general_stock INTEGER,
                    estimated_stock INTEGER,
                    campaign_object_id BIGINT,
                    campaign_object_name TEXT,
                    campaign_id BIGINT,
                    campaign_name TEXT,
                    auto_translated INTEGER,
                    fulfillment_type INTEGER,
                    genius_computed INTEGER,
                    genius_eligibility INTEGER,
                    genius_eligibility_type INTEGER,
                    recycle_warranties INTEGER,
                    has_smart_deals_badge BOOLEAN,
                    reversible_vat_charging BOOLEAN,
                    rrp_guidelines TEXT,
                    PRIMARY KEY (vendor_id, fetch_date, page_number, position),
                    FOREIGN KEY (vendor_id, fetch_date, page_number) REFERENCES api_product_offer_page ON DELETE CASCADE
                )
                """);
        executeStatement(db, "CREATE INDEX api_product_offer_pnk_idx ON api_product_offer (vendor_id, part_number_key, fetch_date)");
        executeStatement(db, "CREATE INDEX api_product_offer_id_idx ON api_product_offer (vendor_id, id, fetch_date)");
        executeStatement(db, "CREATE INDEX api_product_offer_details_idx ON api_product_offer (vendor_id, offer_details_id, fetch_date)");

        createChild(db, "image", "position", """
                position INTEGER NOT NULL CHECK (position >= 0),
                display_type INTEGER,
                url TEXT
                """);
        createChild(db, "characteristic", "position", """
                position INTEGER NOT NULL CHECK (position >= 0),
                id BIGINT,
                value TEXT,
                tag TEXT
                """);
        createChild(db, "attachment", "position", """
                position INTEGER NOT NULL CHECK (position >= 0),
                id BIGINT,
                url TEXT
                """);
        createChild(db, "warehouse_value", "kind, position", """
                kind TEXT NOT NULL CHECK (kind IN ('stock', 'handling_time', 'availability')),
                position INTEGER NOT NULL CHECK (position >= 0),
                warehouse_id BIGINT,
                value INTEGER
                """);
        createChild(db, "stock_aging_band", "band", "band TEXT NOT NULL, value INTEGER");
        createChild(db, "validation_status", "kind, position", """
                kind TEXT NOT NULL CHECK (kind IN ('offer_validation_status', 'validation_status', 'translation_validation_status')),
                position INTEGER NOT NULL CHECK (position >= 0),
                value INTEGER,
                description TEXT
                """);
        executeStatement(db, """
                CREATE TABLE api_product_offer_validation_issue (
                    vendor_id UUID NOT NULL,
                    fetch_date DATE NOT NULL,
                    page_number INTEGER NOT NULL,
                    offer_position INTEGER NOT NULL,
                    status_kind TEXT NOT NULL,
                    status_position INTEGER NOT NULL,
                    kind TEXT NOT NULL CHECK (kind IN ('errors', 'warnings', 'info')),
                    position INTEGER NOT NULL CHECK (position >= 0),
                    code TEXT,
                    section TEXT,
                    description TEXT,
                    value TEXT,
                    identifier TEXT,
                    extra_info TEXT,
                    PRIMARY KEY (vendor_id, fetch_date, page_number, offer_position, status_kind, status_position, kind, position),
                    FOREIGN KEY (vendor_id, fetch_date, page_number, offer_position, status_kind, status_position)
                        REFERENCES api_product_offer_validation_status ON DELETE CASCADE
                )
                """);
        executeStatement(db, """
                CREATE TABLE api_product_offer_validation_message (
                    vendor_id UUID NOT NULL,
                    fetch_date DATE NOT NULL,
                    page_number INTEGER NOT NULL,
                    offer_position INTEGER NOT NULL,
                    status_kind TEXT NOT NULL,
                    status_position INTEGER NOT NULL,
                    issue_kind TEXT NOT NULL,
                    issue_position INTEGER NOT NULL,
                    language TEXT NOT NULL,
                    message TEXT,
                    PRIMARY KEY (vendor_id, fetch_date, page_number, offer_position,
                                 status_kind, status_position, issue_kind, issue_position, language),
                    FOREIGN KEY (vendor_id, fetch_date, page_number, offer_position,
                                 status_kind, status_position, issue_kind, issue_position)
                        REFERENCES api_product_offer_validation_issue ON DELETE CASCADE
                )
                """);
    }

    private static void createChild(Connection db, String suffix, String key, String columns) throws SQLException {
        executeStatement(db, """
                CREATE TABLE api_product_offer_%s (
                    vendor_id UUID NOT NULL,
                    fetch_date DATE NOT NULL,
                    page_number INTEGER NOT NULL,
                    offer_position INTEGER NOT NULL,
                    %s,
                    PRIMARY KEY (vendor_id, fetch_date, page_number, offer_position, %s),
                    FOREIGN KEY (vendor_id, fetch_date, page_number, offer_position)
                        REFERENCES api_product_offer ON DELETE CASCADE
                )
                """.formatted(suffix, columns.stripTrailing(), key));
    }
}
