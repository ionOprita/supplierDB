package ro.sellfluence.db.versions;

import java.sql.Connection;
import java.sql.SQLException;

import static ro.sellfluence.db.versions.EmagMirrorDBVersion1.executeStatement;

public final class EmagMirrorDBVersion59 {
    private EmagMirrorDBVersion59() {}

    public static void version59(Connection db) throws SQLException {
        executeStatement(db, """
                CREATE TABLE stock_tracking_reference (
                    id UUID PRIMARY KEY,
                    provider TEXT NOT NULL, kind TEXT NOT NULL, number TEXT NOT NULL, carrier_hint TEXT NOT NULL,
                    external_id TEXT, state TEXT NOT NULL DEFAULT 'PENDING',
                    status TEXT, eta_from DATE, eta_to DATE, port TEXT, delivered_on DATE, last_event_on DATE, tracking_url TEXT,
                    updated_at TIMESTAMPTZ, message TEXT,
                    next_check TIMESTAMPTZ DEFAULT CURRENT_TIMESTAMP,
                    lease_token UUID, lease_until TIMESTAMPTZ, failures INTEGER NOT NULL DEFAULT 0,
                    UNIQUE(provider,kind,number,carrier_hint)
                )
                """);
        executeStatement(db, """
                ALTER TABLE stock_import
                    ADD COLUMN tracking_reference_id UUID REFERENCES stock_tracking_reference(id),
                    ADD COLUMN tracking_bound_on DATE,
                    ADD COLUMN tracking_auto_arrival DATE,
                    ADD COLUMN tracking_arrival_locked BOOLEAN NOT NULL DEFAULT FALSE,
                    ADD COLUMN tracking_needs_review BOOLEAN NOT NULL DEFAULT FALSE
                """);
        executeStatement(db, """
                CREATE INDEX stock_import_tracking_bindings ON stock_import(tracking_reference_id)
                WHERE tracking_reference_id IS NOT NULL
                """);
        executeStatement(db, """
                CREATE INDEX stock_tracking_due ON stock_tracking_reference(next_check)
                WHERE next_check IS NOT NULL
                """);
    }
}
