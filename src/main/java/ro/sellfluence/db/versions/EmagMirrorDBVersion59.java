package ro.sellfluence.db.versions;

import java.sql.Connection;
import java.sql.SQLException;

import static ro.sellfluence.db.versions.EmagMirrorDBVersion1.executeStatement;

public final class EmagMirrorDBVersion59 {
    private EmagMirrorDBVersion59() {}

    public static void version59(Connection db) throws SQLException {
        executeStatement(db, """
                ALTER TABLE stock_category_observation
                    ADD COLUMN planned_imports BIGINT CHECK (planned_imports >= 0),
                    ADD COLUMN planned_by TEXT CHECK (btrim(planned_by) <> ''),
                    ADD COLUMN planned_at TIMESTAMPTZ,
                    ALTER COLUMN observed_by DROP NOT NULL,
                    ADD CHECK (observed_by IS NOT NULL OR (observed_sales IS NULL AND observed_closing_stock IS NULL)),
                    ADD CHECK ((planned_by IS NULL) = (planned_at IS NULL)),
                    ADD CHECK (planned_imports IS NULL OR planned_by IS NOT NULL)
                """);
    }
}
