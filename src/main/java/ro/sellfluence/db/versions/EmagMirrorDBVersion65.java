package ro.sellfluence.db.versions;

import java.sql.Connection;
import java.sql.SQLException;

import static ro.sellfluence.db.versions.EmagMirrorDBVersion1.executeStatement;

public final class EmagMirrorDBVersion65 {
    private EmagMirrorDBVersion65() {}

    public static void version65(Connection db) throws SQLException {
        executeStatement(db, """
                ALTER TABLE stock_category_observation
                    ADD COLUMN closing_target BIGINT,
                    ADD COLUMN closing_base_opening NUMERIC,
                    ADD COLUMN closing_base_movements NUMERIC,
                    ADD COLUMN closing_base_demand NUMERIC,
                    ADD COLUMN closing_adjusted_by TEXT CHECK (btrim(closing_adjusted_by) <> ''),
                    ADD COLUMN closing_adjusted_at TIMESTAMPTZ,
                    ADD CHECK ((closing_adjusted_at IS NULL) = (closing_adjusted_by IS NULL)),
                    ADD CHECK ((closing_target IS NULL AND closing_base_opening IS NULL
                                    AND closing_base_movements IS NULL AND closing_base_demand IS NULL)
                        OR (closing_target IS NOT NULL AND closing_base_movements IS NOT NULL AND closing_adjusted_by IS NOT NULL))
                """);
    }
}
