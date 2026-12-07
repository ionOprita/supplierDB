-- Input to both the one-time backfill and subsequent order imports. Amounts are RON excluding VAT.
-- eMAG retains the original splits on fully returned lines; the post-return balance there is zero.
CREATE FUNCTION product_performance_posted_amount(n numeric) RETURNS numeric
LANGUAGE sql IMMUTABLE STRICT PARALLEL SAFE AS $$
    SELECT CASE WHEN mod(abs(n * 100), 2) = 0.5 THEN trunc(n, 2) ELSE round(n, 2) END
$$;

CREATE VIEW product_performance_sale_source AS
WITH lines AS (
    SELECT o.vendor_id, o.id AS order_id, o.surrogate_id, o.status, o.finalization_date, o.modified,
           p.id AS line_id, p.part_number_key AS pnk, p.quantity, COALESCE(p.storno_qty, 0) AS reversed,
           COALESCE(p.initial_qty, p.quantity + COALESCE(p.storno_qty, 0)) AS initial_units,
           p.sale_price, p.vat, d.seller_discount, d.all_discounts_gross,
           COALESCE(o.cashed_co, 0) + COALESCE(o.cashed_cod, 0) AS paid,
           o.shipping_tax
    FROM emag_order o JOIN product_in_order p ON p.emag_order_surrogate_id = o.surrogate_id
    LEFT JOIN LATERAL (
        SELECT CASE WHEN COUNT(*) FILTER (WHERE COALESCE(lower(trim(v.offered_by)), '') NOT IN ('seller', 'emag')
                           OR (lower(trim(v.offered_by)) = 'seller' AND v.value IS NULL)) = 0
                    THEN COALESCE(SUM(product_performance_posted_amount(v.value))
                                      FILTER (WHERE lower(trim(v.offered_by)) = 'seller'), 0) END AS seller_discount,
               CASE WHEN COUNT(*) FILTER (WHERE v.value IS NULL OR v.vat_value IS NULL) = 0
                    THEN COALESCE(SUM(product_performance_posted_amount(v.value)
                                    + product_performance_posted_amount(v.vat_value)), 0) END AS all_discounts_gross
        FROM voucher_split v WHERE v.emag_order_surrogate_id = o.surrogate_id AND v.product_id = p.id
    ) d ON true
    WHERE o.status IN (4, 5) AND o.vendor_id IS NOT NULL AND o.id IS NOT NULL AND p.id IS NOT NULL
), checkout AS (
    SELECT l.*, COUNT(*) OVER (PARTITION BY surrogate_id) AS order_lines
    FROM lines l
)
SELECT c.*, CASE WHEN quantity = 0 THEN 0::numeric
                 ELSE product_performance_posted_amount(sale_price * quantity + seller_discount) END AS remaining_net,
       CASE WHEN reversed = 0 OR (quantity = 0 AND initial_units = 1 AND seller_discount <> 0) OR (
                    order_lines = 1 AND shipping_tax = 0 AND paid > 0
                    AND vat ~ '^[0-9]+([.][0-9]+)?$'
                    AND paid = product_performance_posted_amount(sale_price * (1 + CASE WHEN vat ~ '^[0-9]+([.][0-9]+)?$'
                                                                 THEN vat::numeric END))
                                    * initial_units + all_discounts_gross)
            THEN product_performance_posted_amount(sale_price * initial_units + seller_discount) END AS initial_net
FROM checkout c;

CREATE TABLE product_performance_sale_line (
    vendor_id uuid NOT NULL REFERENCES vendor(id), order_id text NOT NULL, line_id integer NOT NULL,
    pnk text NOT NULL, finalized_at timestamp, initial_units integer, initial_net numeric,
    last_status integer NOT NULL, last_modified timestamp,
    PRIMARY KEY (vendor_id, order_id, line_id)
);
CREATE INDEX product_performance_sale_pnk ON product_performance_sale_line (vendor_id, pnk, finalized_at);

-- Store each observed balance, so that a later partial return cannot overwrite an earlier one.
CREATE TABLE product_performance_sale_balance (
    vendor_id uuid NOT NULL, order_id text NOT NULL, line_id integer NOT NULL,
    changed_at timestamp NOT NULL, reversed integer NOT NULL, remaining_net numeric,
    PRIMARY KEY (vendor_id, order_id, line_id, changed_at),
    FOREIGN KEY (vendor_id, order_id, line_id) REFERENCES product_performance_sale_line
);

CREATE TEMP TABLE pp_import_source ON COMMIT DROP AS
SELECT * FROM product_performance_sale_source WHERE pnk IS NOT NULL AND btrim(pnk) <> '';
CREATE INDEX ON pp_import_source (vendor_id, order_id, line_id);
ANALYZE pp_import_source;

CREATE TEMP TABLE pp_import_line ON COMMIT DROP AS
WITH original AS (
    SELECT DISTINCT ON (vendor_id, order_id, line_id) *,
           max(modified) OVER (PARTITION BY vendor_id, order_id, line_id) AS last_seen
    FROM pp_import_source
    ORDER BY vendor_id, order_id, line_id, (initial_net IS NULL), status
), latest AS (
    SELECT DISTINCT ON (vendor_id, order_id, line_id) *
    FROM pp_import_source
    ORDER BY vendor_id, order_id, line_id, status DESC
)
SELECT o.vendor_id, o.order_id, o.line_id, o.pnk, coalesce(o.finalization_date, l.finalization_date) AS finalized_at,
       o.initial_units, o.initial_net, l.status, l.modified, o.last_seen, l.reversed, l.remaining_net, l.sale_price
FROM original o JOIN latest l USING (vendor_id, order_id, line_id);
CREATE INDEX ON pp_import_line (order_id, line_id);
ANALYZE pp_import_line;

INSERT INTO product_performance_sale_line
SELECT vendor_id, order_id, line_id, pnk, finalized_at, initial_units, initial_net, status, last_seen
FROM pp_import_line;

WITH owners AS (
    -- Check the original identities, including sellers whose PNK could not be imported.
    SELECT o.id AS order_id, p.id AS line_id FROM emag_order o
    JOIN product_in_order p ON p.emag_order_surrogate_id=o.surrogate_id
    WHERE o.status IN (4, 5)
    GROUP BY o.id, p.id
    HAVING COUNT(DISTINCT o.vendor_id) = 1 AND COUNT(o.vendor_id) = COUNT(*)
), dated AS (
    SELECT s.order_id, s.product_id AS line_id, s.storno_date AS changed_at, SUM(s.quantity) AS quantity
    FROM storno s JOIN owners k ON k.order_id = s.order_id AND k.line_id = s.product_id
    WHERE s.storno_date IS NOT NULL AND s.quantity IS NOT NULL
    GROUP BY s.order_id, s.product_id, s.storno_date
), ledger AS (
    SELECT d.*, SUM(quantity) OVER (PARTITION BY order_id,line_id ORDER BY changed_at)::integer AS reversed
    FROM dated d
), points AS (
    SELECT l.vendor_id, e.order_id, e.line_id, e.changed_at, e.reversed, true AS from_ledger,
           CASE WHEN l.reversed = e.reversed THEN l.remaining_net
                WHEN f.reversed = e.reversed THEN f.remaining_net
                WHEN l.initial_net = l.sale_price * l.initial_units
                 AND l.remaining_net = l.sale_price * (l.initial_units - l.reversed)
                THEN product_performance_posted_amount(l.sale_price * (l.initial_units - e.reversed)) END AS remaining_net
    FROM ledger e JOIN pp_import_line l USING (order_id, line_id)
    LEFT JOIN pp_import_source f ON f.vendor_id=l.vendor_id AND f.order_id=l.order_id
                                AND f.line_id=l.line_id AND f.status=4
    UNION ALL
    SELECT f.vendor_id, f.order_id, f.line_id, f.modified, f.reversed, false, f.remaining_net
    FROM pp_import_source f JOIN pp_import_line l USING (vendor_id, order_id, line_id)
    WHERE f.status=4 AND f.reversed <> 0 AND f.modified IS NOT NULL
      AND (l.status=4 OR f.modified <= l.modified)
      AND NOT EXISTS (SELECT 1 FROM ledger e WHERE e.order_id=f.order_id AND e.line_id=f.line_id
                        AND e.changed_at = f.modified)
), dated_points AS (
    SELECT p.*, lead(reversed) OVER (PARTITION BY vendor_id, order_id, line_id ORDER BY changed_at) AS next_qty
    FROM points p
), transitions AS (
    SELECT p.*, lag(reversed, 1, 0) OVER w AS previous_qty,
           lag(remaining_net, 1, l.initial_net) OVER w AS previous_net
    FROM dated_points p JOIN product_performance_sale_line l USING (vendor_id, order_id, line_id)
    -- If both sources describe the same reversal, keep the date already recorded in the ledger.
    WHERE p.from_ledger OR p.reversed IS DISTINCT FROM p.next_qty
    WINDOW w AS (PARTITION BY p.vendor_id, p.order_id, p.line_id ORDER BY p.changed_at)
)
INSERT INTO product_performance_sale_balance
SELECT vendor_id, order_id, line_id, changed_at, reversed, remaining_net FROM transitions
WHERE previous_qty <> reversed OR previous_net IS DISTINCT FROM remaining_net;

-- Some lines never entered the original ledger (in particular, a partial storno at order status 4).
INSERT INTO product_performance_sale_balance
SELECT l.vendor_id, l.order_id, l.line_id, l.modified, l.reversed, l.remaining_net
FROM pp_import_line l
LEFT JOIN LATERAL (
    SELECT b.reversed, b.changed_at FROM product_performance_sale_balance b
    WHERE b.vendor_id=l.vendor_id AND b.order_id=l.order_id AND b.line_id=l.line_id
    ORDER BY b.changed_at DESC LIMIT 1
) prev ON true
WHERE COALESCE(prev.reversed, 0) <> l.reversed AND l.modified IS NOT NULL
  AND (prev.changed_at IS NULL OR l.modified >= prev.changed_at)
ON CONFLICT (vendor_id, order_id, line_id, changed_at) DO UPDATE
SET reversed=EXCLUDED.reversed, remaining_net=EXCLUDED.remaining_net;

CREATE VIEW product_performance_sale_event AS
SELECT l.vendor_id, l.pnk, l.finalized_at::date AS event_date, l.initial_units AS units, l.initial_net AS net_amount
FROM product_performance_sale_line l WHERE l.finalized_at IS NOT NULL
UNION ALL
SELECT l.vendor_id, l.pnk, b.changed_at::date, COALESCE(prev.reversed, 0) - b.reversed,
       b.remaining_net - CASE WHEN prev.changed_at IS NULL THEN l.initial_net ELSE prev.remaining_net END
FROM product_performance_sale_line l JOIN product_performance_sale_balance b USING (vendor_id, order_id, line_id)
LEFT JOIN LATERAL (
    SELECT p.reversed, p.remaining_net, p.changed_at FROM product_performance_sale_balance p
    WHERE p.vendor_id=b.vendor_id AND p.order_id=b.order_id AND p.line_id=b.line_id AND p.changed_at<b.changed_at
    ORDER BY p.changed_at DESC LIMIT 1
) prev ON true;
