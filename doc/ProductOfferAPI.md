# eMAG Marketplace API offer snapshots

Open **System → Tasks** and select **Fetch API product offers for <account>** to run a collection or inspect its history. At startup, the server registers one task per distinct eMAG vendor account with configured API credentials. Each alias must resolve to one `vendor.account` and an entry in `~/Secrets/userpws.txt`. eMAG must allow the server's outgoing IP. No dashboard login, OTP or Chromium is needed.

The task runs hourly from 19:00 until midnight in the server's time zone. It shares the eMAG API lane with order and return jobs. A manual run uses the same collector. The task requests `/api-3/product_offer/read` without filters, in pages of 100, including inactive and end-of-life offers. It continues past short pages until it receives an empty results array.

The **last complete run per vendor and Bucharest date** replaces that day's API snapshot in one transaction. The date comes from fetch completion. An empty first page is a successful zero-offer snapshot. A failed product-offer request, API error (including HTTP 200 with `isError: true`), invalid page, cancellation before commit or database failure leaves previous data intact. [Product Performance](ProductPerformance.md#offer-history-and-missing-captures) combines these observations with the original dashboard history.

## Campaign ratings

For active listings the same task checks up to three active campaigns from `/campaigns/read`. It pages through `/campaigns/{campaign_id}/eligible-offers` until it covers the listings or runs out of eligible offers. A rating requires a matching seller product ID and PNK. Unrecognized or conflicting codes remain unknown. [Observed field names and eligibility limitations](OffersCompare.md#product-hotness-and-visits)

Migration 73 adds `api_product_offer_rating` (vendor, date, offer ID, PNK, source campaign and rating code) and marks new captures with `campaign_ratings_enabled`. Existing captures keep their original data. If campaign retrieval fails, the task logs a warning and still stores stock and prices. It retains earlier ratings from the same day for unchanged active listings. A successful campaign read replaces the day's ratings, even when the result is empty.

## Storage

Migration 72 adds the following tables. Every table uses `vendor_id` and `fetch_date`. Page numbers start at 1 and positions within lists start at 0.

| Table | Contents |
| --- | --- |
| `api_product_offer_snapshot` | Completion timestamp, offer count and page count including the terminal empty page |
| `api_product_offer_page` | Original response text in PostgreSQL `json`, including envelope metadata and undocumented fields |
| `api_product_offer` | One row per result, identified within the snapshot by `page_number` and `position`. Includes product content, identifiers, pricing, stock totals, status, eligibility and campaign data |
| `api_product_offer_image`, `_characteristic`, `_attachment` | Ordered product details |
| `api_product_offer_warehouse_value` | Stock, handling time and availability by `kind` and position. The API may omit `warehouse_id` |
| `api_product_offer_stock_aging_band` | One stock quantity for each band label |
| `api_product_offer_validation_status`, `_validation_issue`, `_validation_message` | Offer, documentation and translation validation, including errors, warnings and localized messages |

Child rows reference the offer's `position` as `offer_position`. The seller product `id` and nested `offer_details_id` are separate identifiers. Keep the API's VAT-exclusive `sale_price` and warehouse counts in their original units when [comparing sources](OffersCompare.md).

The collector logs unexpected field paths and incompatible types. Check the archived page for missing, null or changed values and fields without a stable structure such as `commission`, `offer_properties` or `doc_errors`. Treat these pages as vendor data.

## Queries

Check recent snapshots and reconcile the number of stored offers, including zero-offer days.

```sql
SELECT v.account, s.fetch_date, s.fetched_at, s.page_count, s.offer_count,
       count(o.position) AS stored_offers
FROM api_product_offer_snapshot s
JOIN vendor v ON v.id = s.vendor_id
LEFT JOIN api_product_offer o USING (vendor_id, fetch_date)
GROUP BY v.account, s.vendor_id, s.fetch_date
ORDER BY s.fetched_at DESC
LIMIT 20;
```

Inspect individual stock entries and the original result for one PNK. Replace the sample account and PNK with the values of interest.

```sql
SELECT o.fetch_date, o.id, o.offer_details_id, o.name, o.status, o.sale_price, o.currency,
       w.warehouse_id, w.value AS stock, p.body->'results'->o.position AS original_offer
FROM api_product_offer o
JOIN vendor v ON v.id = o.vendor_id
JOIN api_product_offer_page p USING (vendor_id, fetch_date, page_number)
LEFT JOIN api_product_offer_warehouse_value w
  ON (w.vendor_id, w.fetch_date, w.page_number, w.offer_position)
   = (o.vendor_id, o.fetch_date, o.page_number, o.position) AND w.kind = 'stock'
WHERE v.account = 'sellfusion' AND o.part_number_key = 'ES0NKBBBM'
ORDER BY o.fetch_date DESC, o.page_number, o.position, w.position;
```

## Verification

With a [disposable PostgreSQL test database](Overview.md#tests), run `mvn -Dtest=ApiProductOfferTableIntegrationTest test`. To also verify a real read from an allowed IP, add `-DproductOffers.liveAccount=sellfusion` or another configured alias. The test creates and drops a dedicated schema. The [standalone inspector](Overview.md#inspect-offers-through-the-direct-emag-api) remains available for file captures.
