package ro.sellfluence.db.versions;

import java.sql.Connection;
import java.sql.SQLException;

import static ro.sellfluence.db.versions.EmagMirrorDBVersion1.executeStatement;

public final class EmagMirrorDBVersion62 {
    private EmagMirrorDBVersion62() {}

    public static void version62(Connection db) throws SQLException {
        executeStatement(db, """
                CREATE TABLE stock_category_shipment (
                    request_id UUID PRIMARY KEY,
                    import_id UUID NOT NULL UNIQUE REFERENCES stock_import(id) ON DELETE CASCADE,
                    vendor_group TEXT NOT NULL, sheet_id INTEGER NOT NULL,
                    month DATE NOT NULL CHECK (EXTRACT(DAY FROM month) = 1),
                    pnk TEXT NOT NULL CHECK (btrim(pnk) <> ''),
                    requested_quantity BIGINT NOT NULL CHECK (requested_quantity > 0),
                    created_by TEXT NOT NULL CHECK (btrim(created_by) <> ''),
                    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    FOREIGN KEY (vendor_group, sheet_id) REFERENCES stock_category
                )
                """);
        executeStatement(db, """
                CREATE INDEX stock_category_shipment_month ON stock_category_shipment(vendor_group, sheet_id, month)
                """);
    }
}
