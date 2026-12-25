package ro.sellfluence.db.versions;

import java.sql.Connection;
import java.sql.SQLException;

import static ro.sellfluence.db.versions.EmagMirrorDBVersion1.executeStatement;

public final class EmagMirrorDBVersion74 {
    private EmagMirrorDBVersion74() {}

    public static void version74(Connection db) throws SQLException {
        executeStatement(db, """
                CREATE TABLE exchange_rate (
                    date DATE NOT NULL,
                    currency TEXT NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
                    rate NUMERIC NOT NULL CHECK (rate > 0),
                    PRIMARY KEY (currency, date)
                )
                """);
    }
}
