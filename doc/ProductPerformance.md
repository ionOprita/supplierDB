# Product Performance

Choose a selling account, product and **14 days** or **30 days**. Each row uses inclusive dates in Europe/Bucharest. Orders, offers and Ads belong to the selected account. Public reviews belong to the exact product variant (PNK) and are shared across sellers.

| Period | Dates used |
| --- | --- |
| 14 days | Consecutive fortnights anchored on 2 November 2026. |
| 30 days | The 30 days ending on each calendar month-end. Consecutive rows can overlap or leave gaps. |
| Current (provisional) | Start of the current fortnight or calendar month through today. Appears when the selected product has an observation or sales activity in the interval. |

## Product fields

| Field | Formula or source | Availability |
| --- | --- | --- |
| Ordered units | Units finalized − units storned, each on its own event date. | A period can be negative. A closed period with no events for a known product has zero units. |
| Total Sales (excl. VAT) | Signed merchandise revenue on the same event dates, including eMAG-funded amounts and deducting seller-funded discounts. | An event with an unreconstructable amount makes this total unknown. The separate GMV Dashboard uses gross amounts and order dates. |
| Stock | Latest quantity in the interval. Use API `general_stock`, or sum the warehouse stock entries if all quantities are known. | Zero is a reported quantity. An absent quantity is blank. |
| Sales Price (incl. VAT) | For each observed day, round `offer price × (1 + offer VAT rate)` to two decimals, half-even. Average those daily prices with equal weight and round again. | Skip days with unknown VAT or missing prices. An ambiguous day marks a closed period’s price `???`. The provisional average uses only unambiguous days. |
| Clicks | The dashboard's rolling 14- or 30-day product visits counter observed at the close. | The exact eMAG cutoff is unknown. Blank for the provisional row. |
| Conv. | Ordered units ÷ product Clicks, shown as a percentage. For example, 25 units ÷ 1,000 visits = **2.5%**. | Requires positive product Clicks. |
| Perform. | Closing-day rating for an active listing from the eMAG campaign API. eMAG does not specify its rating window. Older dashboard classifications cover 30 days. | An ineligible or unrated listing can have no classification. Blank for the provisional row. |
| Reviews received / Average rating | Count published reviews in the interval for this PNK. Average rating = sum of valid 1–5 star ratings ÷ number of valid ratings. | A review with no valid rating still counts. A known empty count is zero. |
| Lifetime reviews | Count and average through the end date, including publications before the interval. | Review fields need a successful fetch for the PNK after the closing date, or today for a provisional row. Averages require at least one valid rating. |

## Offer history and missing captures

For each seller and Bucharest date, the report uses the [Marketplace API snapshot](ProductOfferAPI.md) for stock and price. It matches the exact trimmed PNK and includes active and inactive listings (statuses 1 and 0). End-of-life entries (status 2) are excluded. An empty API snapshot records the absence of listings. A missing or ambiguous listing never picks up a same-day dashboard value.

On dates without an API snapshot, the report reads the original dashboard snapshot, matching seller name and PNK. This keeps history available without copying rows or counting the same day twice. API snapshots saved before migration 73 also use historical dashboard ratings because campaign collection had not started.

The dashboard supplies product visits for Clicks and Conv. independently of API coverage. If the account missed a closing-day capture, that source can use the next day's capture **after that day has ended**. An existing closing snapshot with missing or ambiguous product data does not trigger this fallback. The table shows `—` for unavailable and `???` for ambiguous observations. [Offer data](EmagDashboardAPI.md) · [GMV calculation](GMVDashboard.md)

## Advertising fields

**Auto**, **Broad**, **Exact** and **Product** use active daily campaign and ad-set records. A recognized ad-set PNK takes precedence over a unique PNK token in the campaign name. For keyword ad sets, active, non-negative match types determine Broad or Exact. Attribution or classification errors are shown on the affected groups and totals. All numeric inputs come from ad-set summaries.

| Field | Calculation over the row's dates |
| --- | --- |
| Imp., Clicks, Spend, Sales, Total Units Sold | Sum each recorded primitive in its group. Spend and attributed Sales are VAT-exclusive amounts. Total combines the four groups. |
| CTR | Ads clicks ÷ impressions. |
| Ads Conv. | Attributed **sales count** ÷ Ads clicks. Sold units are a separate quantity. |
| CPC (excl. VAT) | Spend ÷ Ads clicks, in currency per click. |
| ROAS | Attributed Sales ÷ Spend, shown as a multiple. |
| ACOS | Spend ÷ attributed Sales, shown as a percentage. |
| Category shares | Category impressions, clicks, spend or sales ÷ the matching **Total Ads** value. |
| TACOS | Group Spend ÷ the product's **Total Sales (excl. VAT)**. Applies to each group and Total. |
| % Clicks Ads of Total | Total Ads clicks ÷ product Clicks. |
| % Sales Ads of Total | Total Ads sales ÷ product Total Sales. |

Compute ratios **after summing**. Percent fields are stored as fractions. Missing inputs leave a ratio blank. Within Ads, a known zero denominator gives zero. Ratios against product metrics require a positive denominator and can exceed 100%. Provisional TACOS and Ads share of product sales also require saved campaign coverage for every elapsed date. [Field definitions and arithmetic](../src/main/java/ro/sellfluence/api/ProductPerformanceData.java) · [Attribution query](../src/main/java/ro/sellfluence/db/ProductPerformanceTable.java)

## Reading estimates and exports

- A yellow cell identifies an estimate. For closed rows, each imported domain uses its newest eligible observation on or before the close, up to seven days earlier. A rolling 30-day count supplies a 30-day value directly or a 14-day estimate of `value × 14/30`. Stock, price and classification use the observed value.
- Native observations take precedence for product fields. Orders and net sales always come from native events. With incomplete native Ads coverage, one eligible imported observation can replace the whole Ads block. Otherwise the report identifies the available dates as partial. An attribution error remains visible.
- Provisional rows use observations inside the displayed dates. An unobserved metric stays blank. Measured zeroes and signed corrections stay visible.
- **Download CSV** exports all columns for the displayed periods with dates and cell provenance. Use **Show everything** to include earlier rows. [Historical import](ProductPerformanceHistory.md) · [Source selection](../src/main/java/ro/sellfluence/api/ProductPerformanceHistory.java)
