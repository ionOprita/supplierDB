package ro.sellfluence.db.versions;

import java.sql.Connection;
import java.sql.SQLException;

import static ro.sellfluence.db.versions.EmagMirrorDBVersion1.executeStatement;

public final class EmagMirrorDBVersion66 {
    private EmagMirrorDBVersion66() {}

    public static void version66(Connection db) throws SQLException {
        executeStatement(db, """
                ALTER TABLE stock_category_observation
                    ADD COLUMN forecast_override BIGINT CHECK (forecast_override >= 0),
                    ADD COLUMN forecast_by TEXT CHECK (btrim(forecast_by) <> ''),
                    ADD COLUMN forecast_at TIMESTAMPTZ,
                    ADD CHECK ((forecast_by IS NULL) = (forecast_at IS NULL)),
                    ADD CHECK (forecast_override IS NULL OR forecast_by IS NOT NULL)
                """);
    }
}
