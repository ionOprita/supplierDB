package ro.sellfluence.db.versions;

import java.sql.Connection;
import java.sql.SQLException;

import static ro.sellfluence.db.versions.EmagMirrorDBVersion1.executeStatement;

/** One shared scenario for Profit Calculator Simulation. */
public final class EmagMirrorDBVersion68 {
    private EmagMirrorDBVersion68() {}

    public static void version68(Connection db) throws SQLException {
        executeStatement(db, """
                CREATE TABLE profit_calculator_simulation (
                    id SMALLINT PRIMARY KEY CHECK (id = 1),
                    inputs JSONB NOT NULL CHECK (jsonb_typeof(inputs) = 'object')
                );
                INSERT INTO profit_calculator_simulation (id, inputs) VALUES (1, '{}');
                """);
    }
}
