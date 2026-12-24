# eMAG offer sources

SupplierDB stores the [Marketplace API](ProductOfferAPI.md) and seller dashboard snapshots separately per vendor and date. [Product Performance](ProductPerformance.md#offer-history-and-missing-captures) uses API stock, prices and campaign ratings alongside dashboard visits and historical offers.

| Data | Marketplace API | Seller dashboard |
| --- | --- | --- |
| Identity | `part_number_key` (PNK), `part_number`, `ean`, seller product `id` and nested `offer_details.id` | `docProductPartNumberKey`, `extPartNumber`, `eans` and persisted offer `id`. Validate offer IDs on the same account before joining. |
| Price and VAT | `sale_price` excludes VAT. Also exposes price bounds, currency and VAT ID. | `extSalePrice` and `offerStock.vatId` supply the report's gross price. Compare prices on the same listing, date and tax basis. |
| Stock and handling | `stock` and `handling_time` carry a value per warehouse. | `extStock` and `extHandlingTime` are scalars. No verified rule maps the warehouse list to these fields or to the dashboard's 2P/3P split. |
| Catalog and compliance | Descriptions, images, characteristics, families, attachments, validation details and seller documentation. | Listing names, brand, measurements and dashboard status fields. Seller-submitted and canonical content may differ. |
| Fulfillment and eligibility | Encoded fulfillment, Genius and validation fields. | FBE and club flags, status reasons and history. Matching names alone do not establish equivalent values. |
| Performance and replenishment | A product-offer capture supplies seller data at the time of the request. | Rolling visits, hotness, buy-button/multioffer metrics, review indicators and supply recommendations. |

To compare sources, capture the same account and PNK. Check warehouse selection, identifiers and VAT basis before treating values as interchangeable. Treat an absent field as unknown. [Run the API inspector](Overview.md#inspect-offers-through-the-direct-emag-api) · [API model](../src/main/java/ro/sellfluence/emagapi/ProductOffer.java) · [Dashboard model](../src/main/java/ro/sellfluence/emagdashboard/Offer.java) · [Dashboard collection](EmagDashboardAPI.md)

## Product hotness and visits

The [Marketplace specification v4.5.2](../eMAG-API-Specification.json) lists two possible sources for **Perform.** in [Product Performance](ProductPerformance.md).

| Read operation | Live observations on 24 December 2026 |
| --- | --- |
| `GET /documentation/find_by_eans` | The two public example EANs returned `results[ean].products[].hotness` as text (`SUPER COLD`). Match the returned `part_number_key` because an EAN bucket contains a list. Whether this rating corresponds to the seller's dashboard rating remains unverified. |
| `GET /campaigns/{campaign_id}/eligible-offers` | Campaign 2432 returned `product_performance`. The specification calls it `max_product_performance` and describes the best rating. Codes 1 through 5 correspond to Super Hot, Hot, Regular, Cold and Super Cold. |

Matching by account, `ext_id` and PNK, the campaign codes agreed with the dashboard on all 19 active Sellfusion and 38 active Zoopie Solutions offers. The seven inactive Sellfusion offers were absent. Eligibility depends on the campaign, and the API does not specify the rating window. The report identifies campaign ratings in the cell details. Coverage can change between campaigns.

Of the 64 seller listings, 63 had EANs. One active Sellfusion listing had none. Among 25 PNKs shared by Sellfusion's two sellers, dashboard ratings differed for 20. Avoid carrying a rating from one seller to another based on PNK alone.

None of the 41 documented operations specifies 14-day or 30-day product visit counters. The inspected product-offer, catalog and campaign responses also lacked those counters. Keep the dashboard as the source for product Clicks and the denominator of Conv.

### Repeat the checks

The [FetchProductHotness inspector](../src/main/java/ro/sellfluence/test/FetchProductHotness.java) prints the ratings and returned field names. It saves the original responses in a fresh temporary directory and has no database access. Use an account with API access from an allowed IP.

```sh
mvn compile exec:java -Dexec.mainClass=ro.sellfluence.test.FetchProductHotness -Dexec.args="--account=sellfusion"
mvn compile exec:java -Dexec.mainClass=ro.sellfluence.test.FetchProductHotness -Dexec.args="--account=sellfusion --eans=7086812930967,5904862975146"
```

The first command samples up to 50 eligible offers from the first active campaign on page one of `/campaigns/read`. Pass `--campaign-id=2432` to select a particular campaign. The second command submits only the supplied EANs, up to 100 distinct codes. Keep leading zeros.
