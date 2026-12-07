package ro.sellfluence.db.versions;

import java.sql.Connection;
import java.sql.SQLException;

import static ro.sellfluence.db.versions.EmagMirrorDBVersion1.executeStatement;

/** Tracking and category plans were independently numbered 59. Either released schema may have reached version 60. */
public final class EmagMirrorDBVersion61 {
    private EmagMirrorDBVersion61() {}

    public static void version61(Connection db) throws SQLException {
        boolean trackingPresent;
        int bindings;
        int plans;
        try (var statement = db.createStatement(); var columns = statement.executeQuery("""
                SELECT to_regclass('stock_tracking_reference') IS NOT NULL,
                    (SELECT count(*) FROM pg_attribute WHERE attrelid='stock_import'::regclass AND NOT attisdropped
                     AND attname IN ('tracking_reference_id','tracking_bound_on','tracking_auto_arrival',
                                     'tracking_arrival_locked','tracking_needs_review')),
                    (SELECT count(*) FROM pg_attribute WHERE attrelid='stock_category_observation'::regclass AND NOT attisdropped
                     AND attname IN ('planned_imports','planned_by','planned_at'))
                """)) {
            columns.next();
            trackingPresent = columns.getBoolean(1);
            bindings = columns.getInt(2);
            plans = columns.getInt(3);
        }
        // Each released migration was transactional. Mixed footprints cannot be identified as either release.
        if (bindings != (trackingPresent ? 5 : 0)) throw new SQLException("Incomplete stock import tracking migration");
        if (plans != 0 && plans != 3) throw new SQLException("Incomplete category import plan migration");
        if (!trackingPresent) EmagMirrorDBVersion59.version59(db);
        if (plans == 0) installImportPlans(db);
    }

    /** The original stock-category v59. Used by category-only fixtures and databases upgraded from tracking v59. */
    public static void installImportPlans(Connection db) throws SQLException {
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
