# eMAG offer sources

Use the [Marketplace API snapshots](ProductOfferAPI.md) to inspect seller-submitted products and warehouse data. Use the **seller dashboard** for dated offer, visits and performance observations. SupplierDB stores the two sources separately per vendor and date. Product Performance continues to read the dashboard snapshots.

| Data | Marketplace API | Seller dashboard |
| --- | --- | --- |
| Identity | `part_number_key` (PNK), `part_number`, `ean`, seller product `id` and nested `offer_details.id` | `docProductPartNumberKey`, `extPartNumber`, `eans` and persisted offer `id`. Validate offer IDs on the same account before joining. |
| Price and VAT | `sale_price` excludes VAT. Also exposes price bounds, currency and VAT ID. | `extSalePrice` and `offerStock.vatId` supply the report's gross price. Compare prices on the same listing, date and tax basis. |
| Stock and handling | `stock` and `handling_time` carry a value per warehouse. | `extStock` and `extHandlingTime` are scalars. No verified rule maps the warehouse list to these fields or to the dashboard's 2P/3P split. |
| Catalog and compliance | Descriptions, images, characteristics, families, attachments, validation details and seller documentation. | Listing names, brand, measurements and dashboard status fields. Seller-submitted and canonical content may differ. |
| Fulfillment and eligibility | Encoded fulfillment, Genius and validation fields. | FBE and club flags, status reasons and history. Matching names alone do not establish equivalent values. |
| Performance and replenishment | A product-offer capture supplies seller data at the time of the request. | Rolling visits, hotness, buy-button/multioffer metrics, review indicators and supply recommendations. |

To compare sources, capture the same account and PNK. Check warehouse selection, identifiers and VAT basis before treating values as interchangeable. Treat an absent field as unknown. [Run the API inspector](Overview.md#inspect-offers-through-the-direct-emag-api) · [API model](../src/main/java/ro/sellfluence/emagapi/ProductOffer.java) · [Dashboard model](../src/main/java/ro/sellfluence/emagdashboard/Offer.java) · [Dashboard collection](EmagDashboardAPI.md)
