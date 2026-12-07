package ro.sellfluence.db.versions;

import java.sql.Connection;
import java.sql.SQLException;

import static ro.sellfluence.db.versions.EmagMirrorDBVersion1.executeStatement;

public final class EmagMirrorDBVersion64 {
    private EmagMirrorDBVersion64() {}

    public static void version64(Connection db) throws SQLException {
        executeStatement(db, """
                ALTER TABLE stock_category_observation
                    ADD COLUMN fixed_monthly_sales BIGINT CHECK (fixed_monthly_sales >= 0),
                    ADD COLUMN sales_adjustment BIGINT NOT NULL DEFAULT 0,
                    ADD COLUMN sales_corrected_by TEXT CHECK (btrim(sales_corrected_by) <> ''),
                    ADD COLUMN sales_corrected_at TIMESTAMPTZ,
                    ADD CHECK (fixed_monthly_sales + sales_adjustment >= 0),
                    ADD CHECK ((sales_corrected_at IS NULL) = (sales_corrected_by IS NULL)),
                    ADD CHECK (sales_corrected_by IS NOT NULL OR (fixed_monthly_sales IS NULL AND sales_adjustment = 0))
                """);
    }
}
