package ro.sellfluence.db.versions;

import java.sql.Connection;
import java.sql.SQLException;

import static ro.sellfluence.db.versions.EmagMirrorDBVersion1.executeStatement;

public final class EmagMirrorDBVersion60 {
    private EmagMirrorDBVersion60() {}

    public static void version60(Connection db) throws SQLException {
        executeStatement(db, """
                ALTER TABLE stock_category_observation
                    ADD COLUMN offset_override BIGINT,
                    ADD COLUMN offset_by TEXT CHECK (btrim(offset_by) <> ''),
                    ADD COLUMN offset_at TIMESTAMPTZ,
                    ADD CHECK ((offset_by IS NULL) = (offset_at IS NULL)),
                    ADD CHECK (offset_override IS NULL OR offset_by IS NOT NULL)
                """);
    }
}
