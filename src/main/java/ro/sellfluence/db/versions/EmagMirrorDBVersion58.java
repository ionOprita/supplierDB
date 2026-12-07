package ro.sellfluence.db.versions;

import java.sql.Connection;
import java.sql.SQLException;

import static ro.sellfluence.db.versions.EmagMirrorDBVersion1.executeStatement;

public final class EmagMirrorDBVersion58 {
    private EmagMirrorDBVersion58() {}

    public static void version58(Connection db) throws SQLException {
        executeStatement(db, """
                CREATE INDEX idx_emag_order_vendor_date ON emag_order (vendor_id, date)
                """);
        executeStatement(db, """
                CREATE INDEX idx_pio_pnk_order ON product_in_order (part_number_key, emag_order_surrogate_id)
                    INCLUDE (quantity)
                """);
    }
}
