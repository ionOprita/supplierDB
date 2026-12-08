package ro.sellfluence.db.versions;

import java.sql.Connection;
import java.sql.SQLException;

import static ro.sellfluence.db.versions.EmagMirrorDBVersion1.executeStatement;

public final class EmagMirrorDBVersion67 {
    private EmagMirrorDBVersion67() {}

    public static void version67(Connection db) throws SQLException {
        executeStatement(db, """
                ALTER TABLE stock_import ADD COLUMN created_at TIMESTAMPTZ;
                UPDATE stock_import i SET created_at=s.created_at FROM stock_category_shipment s WHERE i.id=s.import_id;
                ALTER TABLE stock_import ALTER COLUMN created_at SET DEFAULT CURRENT_TIMESTAMP;
                ALTER TABLE stock_category_shipment ADD COLUMN legacy_category BOOLEAN NOT NULL DEFAULT TRUE,
                    ALTER COLUMN requested_quantity DROP NOT NULL;

                CREATE TABLE stock_category_shipment_request (
                    request_id UUID PRIMARY KEY, import_id UUID NOT NULL REFERENCES stock_import ON DELETE CASCADE,
                    vendor_group TEXT NOT NULL, sheet_id INTEGER NOT NULL, pnk TEXT NOT NULL, month DATE NOT NULL,
                    quantity BIGINT CHECK (quantity > 0), reference TEXT, target_revision BIGINT, created_by TEXT NOT NULL,
                    FOREIGN KEY (vendor_group, sheet_id) REFERENCES stock_category
                );
                CREATE INDEX stock_category_request_product ON stock_category_shipment_request(import_id, pnk, sheet_id);
                INSERT INTO stock_category_shipment_request(request_id,import_id,vendor_group,sheet_id,pnk,month,quantity,reference,created_by)
                SELECT request_id,import_id,vendor_group,sheet_id,pnk,month,requested_quantity,requested_reference,created_by
                FROM stock_category_shipment;

                CREATE TABLE stock_category_receipt_product (
                    import_id UUID NOT NULL REFERENCES stock_import ON DELETE CASCADE,
                    pnk TEXT NOT NULL, vendor_group TEXT NOT NULL, sheet_id INTEGER NOT NULL,
                    PRIMARY KEY(import_id,pnk), FOREIGN KEY(vendor_group,sheet_id) REFERENCES stock_category
                );
                CREATE VIEW stock_category_receipt_scope AS
                    SELECT p.import_id,p.vendor_group,p.sheet_id,s.month,p.pnk FROM stock_category_receipt_product p
                    JOIN stock_category_shipment s ON s.import_id=p.import_id AND s.vendor_group=p.vendor_group
                    UNION ALL
                    SELECT DISTINCT s.import_id,s.vendor_group,s.sheet_id,s.month,l.pnk
                    FROM stock_category_shipment s JOIN stock_import_line l ON l.import_id=s.import_id
                    JOIN stock_category cat ON cat.vendor_group=s.vendor_group AND cat.sheet_id=s.sheet_id
                    WHERE s.legacy_category AND l.pnk IS NOT NULL AND NOT EXISTS
                       (SELECT 1 FROM stock_category_receipt_product rp WHERE rp.import_id=s.import_id AND rp.pnk=l.pnk)
                       AND EXISTS
                       (SELECT 1 FROM jsonb_array_elements(cat.source->'products') p WHERE p->>'pnk'=l.pnk);

                CREATE TABLE stock_category_removed_product (
                    id UUID PRIMARY KEY, import_id UUID NOT NULL REFERENCES stock_import ON DELETE CASCADE,
                    vendor_group TEXT NOT NULL, sheet_id INTEGER NOT NULL, month DATE NOT NULL, pnk TEXT NOT NULL,
                    model TEXT, quantity NUMERIC NOT NULL, lines JSONB NOT NULL, deleted_by TEXT NOT NULL,
                    deleted_at TIMESTAMPTZ NOT NULL DEFAULT statement_timestamp(),
                    expires_at TIMESTAMPTZ NOT NULL DEFAULT
                        (((statement_timestamp() AT TIME ZONE 'Europe/Bucharest') + interval '3 months') AT TIME ZONE 'Europe/Bucharest'),
                    FOREIGN KEY (vendor_group,sheet_id) REFERENCES stock_category
                );
                CREATE INDEX stock_category_removed_expiry ON stock_category_removed_product(expires_at);
                """);
    }
}
