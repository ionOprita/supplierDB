package ro.sellfluence.db.versions;

import java.sql.Connection;
import java.sql.SQLException;

import static ro.sellfluence.db.versions.EmagMirrorDBVersion1.executeStatement;

/** Workbook inputs are kept apart from order quantities, which are read from PostgreSQL. */
public final class EmagMirrorDBVersion57 {
    private EmagMirrorDBVersion57() {}

    public static void version57(Connection db) throws SQLException {
        executeStatement(db, """
                CREATE TABLE stock_category (
                    vendor_group TEXT NOT NULL CHECK (btrim(vendor_group) <> ''),
                    sheet_id INTEGER NOT NULL CHECK (sheet_id >= 0),
                    title TEXT NOT NULL CHECK (btrim(title) <> ''),
                    position INTEGER NOT NULL CHECK (position >= 0),
                    source JSONB NOT NULL CHECK (jsonb_typeof(source) = 'object'
                        AND jsonb_exists_all(source, ARRAY['firstMonth', 'lastMonth', 'marketUnits', 'products'])
                        AND jsonb_typeof(source->'products') = 'array'
                        AND jsonb_typeof(source->'marketUnits') = 'object'),
                    PRIMARY KEY (vendor_group, sheet_id)
                )
                """);
        executeStatement(db, """
                CREATE TABLE stock_category_observation (
                    vendor_group TEXT NOT NULL, sheet_id INTEGER NOT NULL, pnk TEXT NOT NULL,
                    month DATE NOT NULL CHECK (EXTRACT(DAY FROM month) = 1),
                    observed_sales BIGINT CHECK (observed_sales >= 0),
                    sales_measured_on DATE,
                    db_sales_at_measurement BIGINT,
                    observed_closing_stock BIGINT CHECK (observed_closing_stock >= 0),
                    revision BIGINT NOT NULL CHECK (revision > 0),
                    observed_by TEXT NOT NULL CHECK (btrim(observed_by) <> ''),
                    observed_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    PRIMARY KEY (vendor_group, sheet_id, pnk, month),
                    CHECK ((observed_sales IS NULL) = (sales_measured_on IS NULL)),
                    CHECK (db_sales_at_measurement IS NULL OR observed_sales IS NOT NULL),
                    FOREIGN KEY (vendor_group, sheet_id) REFERENCES stock_category
                )
                """);
    }
}
