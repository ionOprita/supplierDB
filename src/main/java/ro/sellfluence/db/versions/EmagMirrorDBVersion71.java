package ro.sellfluence.db.versions;

import java.sql.Connection;
import java.sql.SQLException;

import static ro.sellfluence.db.versions.EmagMirrorDBVersion1.executeStatement;

public final class EmagMirrorDBVersion71 {
    private EmagMirrorDBVersion71() {}

    public static void version71(Connection db) throws SQLException {
        executeStatement(db, "DROP TABLE IF EXISTS profit_calculator_override RESTRICT");
    }
}
