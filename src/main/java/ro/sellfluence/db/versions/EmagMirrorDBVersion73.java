package ro.sellfluence.db.versions;

import java.sql.Connection;
import java.sql.SQLException;

import static ro.sellfluence.db.versions.EmagMirrorDBVersion1.executeStatement;

/** Distinguish API captures made before campaign ratings were collected from new captures with no rating. */
public final class EmagMirrorDBVersion73 {
    private EmagMirrorDBVersion73() {}

    public static void version73(Connection db) throws SQLException {
        executeStatement(db, """
                ALTER TABLE api_product_offer_snapshot
                    ADD COLUMN campaign_ratings_enabled BOOLEAN NOT NULL DEFAULT FALSE
                """);
        executeStatement(db, """
                ALTER TABLE api_product_offer_snapshot ALTER COLUMN campaign_ratings_enabled SET DEFAULT TRUE
                """);
        executeStatement(db, """
                CREATE TABLE api_product_offer_rating (
                    vendor_id UUID NOT NULL,
                    fetch_date DATE NOT NULL,
                    offer_id BIGINT NOT NULL,
                    pnk TEXT NOT NULL,
                    campaign_id BIGINT NOT NULL,
                    performance INTEGER NOT NULL CHECK (performance BETWEEN 1 AND 5),
                    PRIMARY KEY (vendor_id, fetch_date, offer_id, pnk),
                    FOREIGN KEY (vendor_id, fetch_date)
                        REFERENCES api_product_offer_snapshot ON DELETE CASCADE
                )
                """);
    }
}
