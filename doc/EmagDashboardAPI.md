# eMAG dashboard data

`FetchOffers` reads the seller dashboard's `offers` GraphQL operation at `POST https://marketplace.emag.ro/global-listing` using an authenticated Playwright session. It requests Romanian listings in pages of 25, sorted by `extId`. Product Performance reads visits from these snapshots and keeps [historical offer data](ProductPerformance.md#offer-history-and-missing-captures) for dates without the corresponding API capture.

| Dashboard field | Meaning in the report |
| --- | --- |
| `extStock`, `extSalePrice`, `offerStock.vatId` | Stock and unit price of the matching seller listing. The report uses these values on dates without a Marketplace API snapshot. |
| `productPerformanceVisitsLast14` / `productPerformanceVisits` | Rolling 14-day / 30-day visits. Each value describes a whole window. Daily observations cannot be summed to get calendar-month visits. |
| `offerStock.hotnessName` / `hotnessType` | Historical 30-day performance classification for dates without campaign collection. |
| `productPerformanceConversion` / Analytics `conversionRate` | The first field's window is unconfirmed. The Analytics page uses a last-30-days view. SupplierDB calculates its displayed conversion from ordered units and product visits. |

The collector validates all pages before replacing a vendor's snapshot. A successful empty collection clears that day's offers. If either requested visits field is omitted, an offer ID is duplicated or pagination fails, the run preserves the previous snapshot. An explicitly null visits value remains unknown. Live visits use the fetch-completion date in Europe/Bucharest. Imported offer snapshots without a visits timestamp cannot supply measured visits.

[Collector](../src/main/java/ro/sellfluence/emagdashboard/FetchOffers.java) · [Report formulas and fallback rules](ProductPerformance.md) · [Daily coverage](TaskHistory.md) · [Direct API comparison](OffersCompare.md)
