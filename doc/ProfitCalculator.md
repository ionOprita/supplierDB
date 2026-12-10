# Profit calculator

**Profit Calculator → By Category** shows one product per column. Choose a vendor group and a product category. Active products appear first. Each row number below matches the **Actual** area of the [reference worksheet](https://docs.google.com/spreadsheets/d/16VK84fOII89oJBZur5tfH-HhOvLGzTrb-7UMVlzm5L0/edit#gid=1896630135).

The page opens in detailed view. Use **Simplified view** to collapse selected reference and cost rows. Both views use the same calculation inputs and editable overrides.

Page loads and previews read PostgreSQL. **Date Calcul** holds group settings and a shared turnover-tax VAT rate. **FBE Tariffs** holds one current tariff grid for all groups. **Calc. Expunere & Profit** currently offers a group selector only.

A product needs a nonblank PNK and must be active for its reference values and calculated results to appear. Retracted products and products without a PNK still have columns and editable overrides. A blank result means that the value is unavailable. Calculated monetary amounts display in RON to two decimal places. Enter `14` for 14% in the UI. The database stores `0.14`.

## Product fields and overrides

| By Category row | Field | Source, units and blank behavior |
| --- | --- | --- |
| 2, 7–9 | Category, product name, PNK, retracted flag | Selected `product.category` and product master fields. The retracted checkbox is read-only. |
| 40, 48, 75, 26 | Selling price including VAT | Reference 48 is `product.emag_sale_price_ron`. Effective price 75 uses the manual price in 40 if supplied, otherwise 48. Revenue per unit 26 equals 75, in RON. |
| 41, 76 | eMAG commission rate | Effective rate 76 uses manual 41 if supplied, otherwise that product's `product.emag_commission`. Enter 0–100%. An explicit 0% overrides a nonzero default. |
| 42, 43 | Purchase and freight price per unit | Two independent nonnegative USD overrides. Clearing either restores that cost's RON default from the estimated current import, when available. |
| 44 | USD/RON exchange rate | Positive RON per USD, entered manually. A supplied USD amount, including zero, requires this rate. The dossier's purchase and freight costs use their own rates. |
| 45 | Fulfillment source | Manual choice of `eMAG` or `Minulescu`. Clearing it leaves source-dependent costs blank unless another input determines zero. |

Overrides are shared per product code. Edits preview immediately. **Review changes → Save** commits the reviewed batch, and **Revert** reloads saved values. A conflicting revision returns HTTP 409 and preserves the draft. Clearing a price or commission override restores its product default. Zero is a valid amount. [Override rules](../src/main/java/ro/sellfluence/api/ProfitCalculatorOverrides.java) · [Product master workbook](https://docs.google.com/spreadsheets/d/1q8lltfW6bMc3nEzoes7lrAn2Kp_W5UdH5VECtLaIejw/edit#gid=159482373)

## Sales volumes and rates

| Row | Metric and unit | Calculation and source |
| --- | --- | --- |
| 35 | Last month's gross units, integer | Sum status-4 order-line quantities for the exact PNK in selling accounts of the selected vendor group, including FBE accounts. Use the previous calendar month in Europe/Bucharest. A later storno leaves the finalized quantity intact. No matching sales gives zero in the API and a blank cell. Any matching line with unknown quantity makes the total unknown. |
| 53 | Returned or defective units, % | Accepted returned units (RMA status 7, any reason) ÷ ordered units for the PNK across selling accounts. |
| 54 | Refused units, % | (Storno units − accepted returned units) ÷ ordered units for the same PNK and window. For 53–54, the denominator uses finalized quantities or initial quantities when only a storno snapshot exists. Order, return and storno each use their own event month. |
| 55 | Replaced units, % | Latest imported replacement-rate snapshot, matched by exact PNK. The daily task copies column J from the central overview, using column D as the key. A missing rate stays blank and an explicit zero displays as 0%. |

Rows 53–54 use the last six completed Bucharest calendar months. Both switch to twelve months when **any valid** six-month return, storno or refusal rate exceeds 25%. Exactly 25% keeps six months. A nonpositive denominator or a numerator outside 0–ordered units yields a blank for that rate. With 100 ordered, 2 returned and 5 storno units in the chosen window, returns are **2%** and refusals **3%**. Cross-account order IDs can be ambiguous because the legacy RMA and storno records lack selling-account IDs. [Rate calculation](../src/main/java/ro/sellfluence/db/ProfitCalculatorTable.java) · [Monthly counts](../src/main/java/ro/sellfluence/db/MonthlyUnitCounts.java) · [Central returns overview](https://docs.google.com/spreadsheets/d/1bOPbTkbvQL3g3Q0hzyNhaTAt--BNAFSZ5bV2PtAKh80/edit#gid=1118932541)

## Estimated import lots

The calculator estimates the current import using first in, first out (FIFO). It starts from the Stocuri opening balance for the product, adds actual receipts through the Bucharest reporting date, applies stock adjustments and subtracts effective sales to date. It allocates that balance to received lots from newest to oldest. The oldest lot with units left is the estimated current lot. Missing sales coverage, unreconciled import quantities or a balance above the total quantity in known receipts can leave the current lot blank. [Stock balances and forecasts](stocuri.md) · [Reference import calculation](https://docs.google.com/spreadsheets/d/1fNOYIx057225mG-jo71a7U1CD95b7cqDVPScvsHT0ng/edit#gid=2129944412)

Dossiers must belong to the selected vendor group and match the product by code, or by an exact PNK unique to that group when the code is absent. Conflicting identifiers and deleted dossiers are excluded. Historical imports can contribute even if they were imported from worksheets and have no category shipment link.

| Row(s) | Metric | Calculation and source |
| --- | --- | --- |
| 10–11 | Previous import reference and transport method | The receipt immediately before the estimated current lot. Receipt date, order date and register position determine the sequence. |
| 12–15 | Current import reference, transport method, transit days and elapsed days | Use the estimated current lot. Transit days are the difference between dispatch and actual receipt. Elapsed days run from actual receipt to the reporting date. |
| 16–17 | Days until depletion and average days in stock | Apply remaining sales demand for the reporting month, then later monthly forecasts, to the estimated current lot's remaining units. Row 17 is the average of rows 15 and 16. |
| 18–19 | Units imported and units remaining | 18 is the product quantity in the current dossier. 19 is the estimated quantity remaining in that lot after allocating the stock balance. |
| 20–23 | Next import reference, transport method, elapsed days and quantity | Use the next received lot in sequence if available. For an incoming lot, use tracking ETA, planned month or order date to establish the sequence. 22 requires an actual receipt date. 23 is the product quantity in the dossier. |

## Per-unit costs

In this table **group VAT** is the selected group's Date Calcul C9. Expense formulas use it regardless of the product's VAT-payer status. **Shared VAT** is the separate reference rate for turnover tax. Required operands must be known, except where a row explicitly determines zero. [Calculator formulas](../src/main/java/ro/sellfluence/api/ProfitCalculatorCategory.java) · [UI row mapping](../src/main/resources/static/js/profit-calculator-table.js)

| Row(s) | RON per unit | Calculation and exceptions |
| --- | --- | --- |
| 49/77, 50/78 | Purchase, freight | Defaults to the current dossier's RON per unit, calculated separately for purchase and freight. A USD override in 42 or 43 replaces its corresponding default using the manual exchange rate in 44. |
| 51/79, 52/80 | Import VAT, customs duty | Use the per-unit amounts from the current dossier. Manual purchase, freight and exchange-rate inputs affect only the purchase and freight components. |
| 56, 87 | Parcel preparation | 56 = saved warehouse cost C28, excluding VAT. For 87, `Minulescu` uses 56 directly. `eMAG` uses FBE processing fee 57 × (1 + group VAT). |
| 57–60 | Four FBE reference fees, excluding VAT | Respectively processing, return, withdrawal and disposal. Each uses its own base and excess-weight surcharge from the selected tariff tier, regardless of fulfillment choice. See the tier rule below. |
| 64 | Social advertising | The reference formula sets social and Google advertising costs to zero for eligible products. |
| 81 | Transit financing | Apply the monthly capital rate (C5) over the transit days (14) to purchase plus freight for AIR, or to purchase for other recognized methods. |
| 82 | Post-delivery financing | Apply the monthly capital rate (C5) over average days in stock (17) to all four landed-cost components (77–80). |
| 83, 84 | Refusals, defective products | 83 = fee 57 × refusal rate 54 × (1 + group VAT). Zero refusals give zero even when the fee is unknown. Row 84 gives zero for a zero return rate and stays blank otherwise. |
| 85 | Replacements | Replacement rate 55 × (packing C21 + 2 × courier C22 + withdrawal) × (1 + group VAT). Withdrawal is fee 59 for `eMAG` or zero for `Minulescu`. A known zero replacement rate gives zero independently. |
| 86 | eMAG sales commission | Effective selling price 75 × effective commission rate 76. |
| 88, 89 | Storage, Genius Easybox | 88 gives zero for `Minulescu` and is blank otherwise. 89 = Genius order share C4 × Genius cost C23 × (1 + group VAT). |
| 91, 97, 98 | Accounting, employees, miscellaneous | 91 = C25 and 97 = C26 directly. Only 98 multiplies C27 by (1 + group VAT). |
| 100 | Turnover tax | For `Venit`, (price 75 ÷ (1 + **shared VAT**) + courier C22) × income-tax rate C10. For `Profit`, zero. An unrecognized or missing regime gives a blank. |
| 101, 105, 106 | VAT, profit tax, dividend tax | 101 is zero for an explicit nonpayer. 105 and 106 are zero for `Venit`. The remaining branches stay blank pending their cost or profit inputs. |
| 102 | Inflation | Apply the monthly inflation rate (C6) over transit days plus average days in stock (14 + 17). The cost basis is purchase plus freight for AIR, or purchase for other recognized methods. |

Import costs are first allocated across the whole dossier, then averaged for the matching product lines by quantity. A missing component stays blank, and a recorded zero remains usable. The financing and inflation multiplier is `(1 + monthly rate)^(days ÷ C7) − 1`, where Date Calcul C7 supplies average days per month. An explicit zero monthly rate gives zero even if costs or dates are missing. [Dossier allocation rules](stocuri.md#import-dossiers-and-landed-cost)

For example, USD 5 per unit at 4.60 RON/USD gives **23.00 RON** purchase cost. A selling price of 121 RON and 14% commission gives **16.94 RON** commission. For a `Venit` product with that price, shared VAT of 21%, courier cost of 10 RON and an income-tax rate of 1%, turnover tax is **1.10 RON** per unit. These are sample inputs.

### Exposure

Row 28 sums purchase, freight, import VAT and customs duty when all four are known. Row 36 multiplies that amount by the previous month's gross units in row 35. Category summary row 4 sums those contributions when all eligible products have known sales volumes and every product with sales has a known contribution. This values the previous month's volume at today's estimated import cost, including any applicable manual overrides.

### FBE tier and excess weight

For length, width and height in **mm**, find the smallest tariff limit that covers each corresponding axis. For a tied limit take the highest tier ID. An unmatched axis contributes ID zero. Use the highest of the three IDs. All three axes and the weight must be known, and at least one axis must match. The current rule keeps the original orientation and uses neither girth nor the separate weight-range column in the tier selection.

For each fee, excess kg = max(0, ceil(weight in grams ÷ 1,000 − tier weight band in kg)). Fee = base RON + excess kg × surcharge in RON/kg. Zero excess needs only the base fee. A missing surcharge leaves that fee blank when there is excess weight. For example, a 1,800 g parcel in a 1 kg band incurs **one** kg of surcharge. The grid has 12 shared, editable tiers. With its original limits, a dimensional tie among tiers 9–12 selects 12 regardless of weight. [Tier calculation](../src/main/java/ro/sellfluence/api/ProfitCalculatorFbeCosts.java) · [Tariff grid](https://docs.google.com/spreadsheets/d/1VkeF6LQMGVXZRBuVee2p2Oby0JYbmSwc8gBbdLrlcXk/edit#gid=1892248028)

## Date Calcul

Each vendor group has current general settings, operating costs and two named monthly cost lists. Saving a section checks that section's revision. **Setări comune tuturor grupurilor** has its own revision and supplies the shared turnover-tax VAT rate. [Settings evaluator](../src/main/java/ro/sellfluence/db/ProfitCalculatorSettingsTable.java) · [Settings editor](../src/main/resources/static/js/profit-date-calcul.js)

| Source cell(s) | Field or unit | Application rule |
| --- | --- | --- |
| C4–C7 | Genius order share, monthly capital rate, monthly inflation rate, average days/month | C4–C6 are percentages. C7 is positive days/month. |
| C8 | Previous-month gross units | Sum status-4 line quantities across **all selling accounts** for PNKs in the selected group's product catalog, including withdrawn products. The period is the previous Bucharest calendar month. No sales gives zero. A matching null quantity makes the total unknown. Row 35 instead filters the selling account's group. |
| C9–C13 | Group VAT, income tax, profit tax, dividend tax, unaccounted storno | Percentages. C9 is used in expenses and C10 in turnover tax. Saving C11–C13 alone cannot supply the missing profit and advertising amounts. |
| C21–C24, C28 | Packing, courier, Genius, monthly accounting, warehouse preparation | Current group amounts in RON excluding VAT. Accounting is RON/month, the other amounts apply per unit or shipment. |
| F4:G38, L4:M38 | Monthly employee and miscellaneous amounts | G39 and M39 each sum known RON amounts. Blank entries contribute nothing and an empty list totals zero. |
| C25–C27 | Accounting, employee and miscellaneous cost per unit | Divide C24, G39 and M39 respectively by C8. The result requires a known numerator and a positive unit count. |
| C29 | Monthly interest cost per unit | Blank pending a lending and repayment source. |
| Shared VAT | Reference VAT for turnover tax, % | A separate editable rate for all groups. The initial setting was 21%. Row 100 uses the current saved value. |

The initial group settings came from the four Date Calcul sheets. [J](https://docs.google.com/spreadsheets/d/1gJ3kSwji42pK3fOJq4y0GCnqU_YBpEYN8kusOQ_Ae6w/edit#gid=1890550797) · [K](https://docs.google.com/spreadsheets/d/18qtL7f778Z-A3W-i7JBDC2GxF33Jzvzd4OhpgpwvYtQ/edit#gid=1890550797) · [S](https://docs.google.com/spreadsheets/d/16VK84fOII89oJBZur5tfH-HhOvLGzTrb-7UMVlzm5L0/edit#gid=1890550797) · [Z](https://docs.google.com/spreadsheets/d/101n77SJjDEJqW4ko6IJh2reC8XMho8ou4yausmcuUXY/edit#gid=1890550797) · [Shared VAT source](https://docs.google.com/spreadsheets/d/1q8lltfW6bMc3nEzoes7lrAn2Kp_W5UdH5VECtLaIejw/edit#gid=39814256&range=E3)

## Rows awaiting inputs

| By Category rows | Why the cells are blank |
| --- | --- |
| 3, 5–6, 27, 29–32, 37, 103–104, 107 | Commission is defined per product. Profit, total cost, margin and ROI require the remaining operating expenses. |
| 61–62, 92 | FBE storage lacks a verified charge. eMAG Ads needs verified monthly spend coverage and attribution. The source matches PNK against campaign names in its latest report month, divides by previous-month sales and applies (1 + C13). The application leaves eMAG and total advertising blank until that input is verified. [Advertising workbook](https://docs.google.com/spreadsheets/d/1lTej6Or4ozRAZwpwA8h7PJLQSZQjhR6-lxGg8oa_8do/edit) |
| 65–69, 90, 93–96, 99 | Review acquisition, EEE, batteries, packaging, SMS and loan interest require verified tariffs or expense records. |

The historical row layout retains these labels so operators can locate the corresponding worksheet field. [Row labels](../src/main/resources/static/js/profit-calculator-layout.js) · [Outstanding decisions and developer checks](TASK_NOTES.md)
