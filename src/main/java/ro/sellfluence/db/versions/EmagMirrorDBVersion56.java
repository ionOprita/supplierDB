package ro.sellfluence.db.versions;

import java.sql.Connection;
import java.sql.SQLException;

import static ro.sellfluence.db.versions.EmagMirrorDBVersion1.executeStatement;

public final class EmagMirrorDBVersion56 {
    private EmagMirrorDBVersion56() {}

    public static void version56(Connection db) throws SQLException {
        executeStatement(db, """
                ALTER TABLE stock_import
                ADD COLUMN finalized_by TEXT,
                ADD COLUMN finalized_at TIMESTAMPTZ,
                ADD CONSTRAINT stock_import_confirmation CHECK (
                    (finalized_by IS NULL) = (finalized_at IS NULL) AND btrim(finalized_by) <> ''
                )
                """);
    }
}
