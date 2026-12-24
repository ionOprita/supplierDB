# Profit calculator

**Profit Calculator → By Category** shows one product per column. Choose a vendor group and a product category. Active products appear first. Each sheet row refers to the **Actual** area of the `2. Trim.` tab. [Reference worksheet](https://docs.google.com/spreadsheets/d/16VK84fOII89oJBZur5tfH-HhOvLGzTrb-7UMVlzm5L0/edit#gid=1896630135)

The read-only page opens in detailed view. Use **Simplified view** to collapse selected reference and cost rows. Use **Simulation** to try different assumptions. [Simulation](PC-Simulation.md)

The page reads PostgreSQL. **Date Calcul** holds group settings and a shared turnover-tax VAT rate. **FBE Tariffs** holds one current tariff grid for all groups. **Calc. Expunere & Profit** currently offers a group selector only.

A product needs a nonblank PNK and must be active for its reference values and calculated results to appear. The product headers come from the product master, including the read-only retracted flag. A blank result means that the value is unavailable. The page displays monetary amounts in RON to two decimal places. [Product master workbook](https://docs.google.com/spreadsheets/d/1q8lltfW6bMc3nEzoes7lrAn2Kp_W5UdH5VECtLaIejw/edit#gid=159482373)

## Computed values

**Show always** marks rows visible in both views, even when their values are blank. **Implemented** marks calculations available in full when their inputs are known. A blank implementation cell indicates an Actual worksheet formula. The formula column notes partial zero cases that the application already calculates. [Calculator formulas](../src/main/java/ro/sellfluence/api/ProfitCalculatorCategory.java) · [UI row mapping](../src/main/resources/static/js/profit-calculator-layout.js)

`Gross(x)` is `x × (1 + group VAT)`. `Compound(basis, rate, days)` is `basis × ((1 + rate)^(days ÷ (365 ÷ 12)) − 1)`. A known zero monthly rate gives zero without requiring the basis or dates. The **transit basis** is purchase plus freight for AIR and purchase alone for SEA, RAIL and TRUCK. **Shared VAT** is the separate turnover-tax rate. **Previous-month group gross units** count sales across all selling accounts for the group's product catalog. [Date Calcul settings](#date-calcul)

| Computed value | Formula | Show always | Implemented | Sheet row |
| --- | --- | :---: | :---: | ---: |
| Category eMAG commission rate | Match the category in `Date Prod.` column J and use the eMAG commission rate in column G of the first match. The application uses the Product eMAG commission rate. | ✓ |  | 3 |
| Category exposure last month | Sum Exposure last month at current unit cost across eligible products. A product with zero sales contributes zero. The result requires known sales for every eligible product and known exposure for every product with sales. | ✓ | ✓ | 4 |
| Category net profit last month | Sum Net profit last month across the category. | ✓ |  | 5 |
| Category ROI last month | Category net profit last month ÷ Category exposure last month when net profit is numeric and exposure is nonzero. | ✓ |  | 6 |
| Previous import reference | Reference on the dossier immediately before the current lot in receipt order. | ✓ | ✓ | 10 |
| Previous import transport method | Transport method on the dossier immediately before the current lot. | ✓ | ✓ | 11 |
| Current import reference | Reference on the oldest received lot with units left after FIFO allocation. | ✓ | ✓ | 12 |
| Current import transport method | Transport method on the current lot's dossier. | ✓ | ✓ | 13 |
| Transit days | Current lot's actual receipt date − dispatch date. | ✓ | ✓ | 14 |
| Days since current import delivery | Reporting date − current lot's actual receipt date. | ✓ | ✓ | 15 |
| Estimated days until current lot is depleted | Starting tomorrow, apply the remaining demand for the current month, followed by later monthly forecasts, to the Units remaining in the current lot. In the depletion month, round up `remaining units × available days ÷ remaining demand` and add the available days in the earlier forecast months. | ✓ | ✓ | 16 |
| Average days in stock | (Days since current import delivery + Estimated days until current lot is depleted) ÷ 2. | ✓ | ✓ | 17 |
| Units imported in the current lot | Sum of the matching line quantities in the current import dossier. | ✓ | ✓ | 18 |
| Units remaining in the current lot | Estimated stock balance − units allocated to newer received lots. | ✓ | ✓ | 19 |
| Next import reference | Reference on the next received lot, or on the earliest incoming lot if there is no later receipt. | ✓ | ✓ | 20 |
| Next import transport method | Transport method on the next lot's dossier. | ✓ | ✓ | 21 |
| Days since next import delivery | Reporting date − next lot's actual receipt date, when received. | ✓ | ✓ | 22 |
| Units imported in the next lot | Sum of the matching line quantities in the next import dossier. | ✓ | ✓ | 23 |
| Revenue per unit | Selling price including VAT. | ✓ | ✓ | 26 |
| Cash retained per unit | Purchase cost + Freight cost + Transit financing + Post-delivery financing + Net profit after financing and inflation. | ✓ |  | 27 |
| Exposure per unit | Purchase cost + Freight cost + Import VAT + Customs duty. All four amounts are required. | ✓ | ✓ | 28 |
| Total cost per unit | Base cost per unit + Profit tax + Inflation + Transit financing + Post-delivery financing. | ✓ |  | 29 |
| Net profit per unit | Net profit after financing and inflation. | ✓ |  | 30 |
| Profit margin | Net profit per unit ÷ Revenue per unit. | ✓ |  | 31 |
| ROI | Net profit per unit ÷ Exposure per unit when exposure is known and nonzero. | ✓ |  | 32 |
| Gross units sold last month | Sum status-4 order-line quantities for the exact PNK in selling accounts of the selected vendor group, including FBE accounts, for the previous Bucharest calendar month. | ✓ | ✓ | 35 |
| Exposure last month at current unit cost | Exposure per unit × Gross units sold last month when both are known. | ✓ | ✓ | 36 |
| Net profit last month | Net profit per unit × Gross units sold last month when both are numeric. | ✓ |  | 37 |
| Reference selling price including VAT | Product master `product.emag_sale_price_ron`. |  | ✓ | 48 |
| Reference purchase cost | Quantity-weighted average of the current dossier's matching per-unit purchase costs. Each line uses its USD purchase price × the effective purchase exchange rate. |  | ✓ | 49 |
| Reference freight cost | Quantity-weighted average of the current dossier's matching per-unit freight costs. Per line, shipment freight in RON × the line's allocation share ÷ its quantity. |  | ✓ | 50 |
| Reference import VAT | Quantity-weighted average for the matching lines. Line VAT per unit = (purchase + freight + duty) × the VAT rate, or a proportional share of the recorded VAT payment per unit. |  | ✓ | 51 |
| Reference customs duty | Quantity-weighted average for the matching lines. Line duty per unit = (purchase + freight) × the line duty rate, or a proportional share of the recorded duty payment per unit. |  | ✓ | 52 |
| Return rate | Accepted returned units (RMA status 7, any reason) ÷ ordered units for the exact PNK across selling accounts in the selected window. | ✓ | ✓ | 53 |
| Refusal rate | (Storno units − accepted returned units) ÷ ordered units for the same PNK and window. | ✓ | ✓ | 54 |
| Replacement rate | Latest imported replacement-rate snapshot for the exact PNK. The import reads column J from the central overview using column D as the key. | ✓ | ✓ | 55 |
| Own-warehouse parcel preparation excluding VAT | Warehouse preparation cost from **Date Calcul**. |  | ✓ | 56 |
| FBE processing fee excluding VAT | Selected tier's processing base + excess kg × processing surcharge per kg. |  | ✓ | 57 |
| FBE return fee excluding VAT | Selected tier's return base + excess kg × return surcharge per kg. |  | ✓ | 58 |
| FBE withdrawal fee excluding VAT | Selected tier's withdrawal base + excess kg × withdrawal surcharge per kg. |  | ✓ | 59 |
| FBE disposal fee excluding VAT | Selected tier's disposal base + excess kg × disposal surcharge per kg. |  | ✓ | 60 |
| FBE storage fee excluding VAT | Match PNK in `Calc. cost FBE (Total)` column D and return column K, which comes from the storage calculation. |  |  | 61 |
| eMAG Ads cost excluding VAT | (Latest report-month spend for campaigns with names matching the PNK ÷ previous-month units sold) × (1 + unaccounted storno rate). | ✓ |  | 62 |
| Google Ads cost excluding VAT | Zero for eligible products. Included in Total Ads cost including VAT. |  | ✓ | 63 |
| Social media Ads cost excluding VAT | Zero for eligible products. |  | ✓ | 64 |
| Review acquisition cost excluding VAT | Match PNK in `Cost Rew. per Prod./M.` column D and return column H. |  |  | 65 |
| EEE cost excluding VAT | Match PNK in `Cost EEE & BAT & Ambalaje/prod.` column D and return column G. |  |  | 66 |
| Battery cost excluding VAT | Match PNK in `Cost EEE & BAT & Ambalaje/prod.` column D and return column H. |  |  | 67 |
| Packaging cost excluding VAT | Match PNK in `Cost EEE & BAT & Ambalaje/prod.` column D and return column I. |  |  | 68 |
| SMS cost excluding VAT | Match PNK in `Date SMS Calc. P.` column D and return column G. |  |  | 69 |
| Selling price including VAT | Reference selling price including VAT. | ✓ | ✓ | 75 |
| Product eMAG commission rate | Product master `product.emag_commission`. | ✓ | ✓ | 76 |
| Purchase cost | Reference purchase cost. | ✓ | ✓ | 77 |
| Freight cost | Reference freight cost. | ✓ | ✓ | 78 |
| Import VAT | Reference import VAT. | ✓ | ✓ | 79 |
| Customs duty | Reference customs duty. | ✓ | ✓ | 80 |
| Transit financing | `Compound(transit basis, monthly capital rate, transit days)`. |  | ✓ | 81 |
| Post-delivery financing | `Compound(exposure per unit, monthly capital rate, average days in stock)`. |  | ✓ | 82 |
| Refusal cost | Refusal rate × Gross(FBE processing fee excluding VAT). A known zero refusal rate gives zero independently of the fee. | ✓ | ✓ | 83 |
| Defective-product cost | Return rate × Gross(sum(Purchase cost, Freight cost, Import VAT, Customs duty, Transit financing, Post-delivery financing) + handling + EEE cost excluding VAT + Battery cost excluding VAT + SMS cost excluding VAT). Handling is the sum of FBE processing, return, withdrawal and storage fees excluding VAT for eMAG, or own-warehouse parcel preparation excluding VAT for Minulescu. The application returns zero for a known zero return rate. | ✓ |  | 84 |
| Replacement cost | Replacement rate × Gross(packing cost + 2 × courier cost + withdrawal fee). Use the FBE withdrawal fee excluding VAT for eMAG or zero for Minulescu. The application returns zero for a known zero replacement rate. | ✓ |  | 85 |
| eMAG commission cost | Selling price including VAT × Product eMAG commission rate. | ✓ | ✓ | 86 |
| Parcel preparation | Gross(FBE processing fee excluding VAT) for eMAG or Own-warehouse parcel preparation excluding VAT for Minulescu. | ✓ |  | 87 |
| Storage | Gross(FBE storage fee excluding VAT) for eMAG or zero for Minulescu. | ✓ |  | 88 |
| Genius Easybox cost | Genius order share × Gross(Genius fee). |  | ✓ | 89 |
| SMS cost including VAT | Gross(SMS cost excluding VAT). | ✓ |  | 90 |
| Accounting cost | Monthly accounting cost ÷ previous-month group gross units. | ✓ | ✓ | 91 |
| Total Ads cost including VAT | Gross(sum of eMAG Ads, Google Ads and social media Ads costs excluding VAT). | ✓ |  | 92 |
| Review acquisition cost in total expenses | Review acquisition cost excluding VAT. | ✓ |  | 93 |
| EEE cost including VAT | Gross(EEE cost excluding VAT). |  |  | 94 |
| Battery cost including VAT | Gross(Battery cost excluding VAT). |  |  | 95 |
| Packaging cost including VAT | Gross(Packaging cost excluding VAT). |  |  | 96 |
| Employee cost | Monthly employee expenses ÷ previous-month group gross units. |  | ✓ | 97 |
| Miscellaneous cost | Gross(monthly miscellaneous expenses ÷ previous-month group gross units). |  | ✓ | 98 |
| Loan interest cost | Group monthly interest from `(GLB) Dobanda/M.` ÷ previous-month group gross units. | ✓ |  | 99 |
| Turnover tax | For `Venit`, (selling price including VAT ÷ (1 + shared VAT) + courier cost) × income tax rate. For `Profit`, zero. An unknown regime leaves the result blank. | ✓ | ✓ | 100 |
| Net VAT | For a VAT payer, (selling price including VAT + courier cost) × group VAT − import VAT − creditable expenses × group VAT. Creditable expenses are the sum of refusal cost, defective-product cost, replacement cost, parcel preparation, storage, Genius Easybox cost, SMS cost including VAT, accounting cost, Total Ads cost including VAT, EEE, battery and packaging costs including VAT, and miscellaneous cost. The application returns zero for an explicit nonpayer. | ✓ |  | 101 |
| Inflation | `Compound(transit basis, monthly inflation rate, transit days + average days in stock)`. |  | ✓ | 102 |
| Base cost per unit | Sum purchase cost, freight cost, import VAT, customs duty, refusal cost, defective-product cost, replacement cost, eMAG commission cost, parcel preparation, storage, Genius Easybox cost, SMS cost including VAT, accounting cost, Total Ads cost including VAT, review acquisition cost in total expenses, EEE, battery and packaging costs including VAT, employee cost, miscellaneous cost, loan interest cost, turnover tax and net VAT. |  |  | 103 |
| Profit before tax | Selling price including VAT − Base cost per unit. | ✓ |  | 104 |
| Profit tax | For `Profit` with positive Profit before tax, Profit before tax × profit tax rate. Otherwise zero in the worksheet. The application returns zero for `Venit`. | ✓ |  | 105 |
| Dividend tax | For `Profit` with positive Profit before tax, Profit tax × dividend tax rate. Otherwise zero in the worksheet. The application returns zero for `Venit`. | ✓ |  | 106 |
| Net profit after financing and inflation | Profit before tax − Profit tax − Transit financing − Post-delivery financing − Inflation − Dividend tax. | ✓ |  | 107 |

Tax calculations use the product's tax regime and VAT-payer status, corresponding to worksheet rows 71 and 72. The worksheet applies its VAT multiplier to the whole defective-product loss, uses the profit-tax charge as the dividend-tax base and deducts dividend tax in row 107. The Simulation reference describes its own assumptions for those amounts and total cost. [Simulation formulas](PC-Simulation.md)

## Sales volumes and rates

A later storno leaves the finalized quantity in row 35 intact. No matching sales gives zero in the API and a blank cell. Any matching line with unknown quantity makes the total unknown.

Rows 53–54 use the last six completed Bucharest calendar months. Both switch to twelve months when **any valid** six-month return, storno or refusal rate exceeds 25%. Exactly 25% keeps six months. The denominator uses finalized quantities or initial quantities when only a storno snapshot exists. Order, return and storno each use their own event month. A nonpositive denominator or a numerator outside 0–ordered units yields a blank for that rate. With 100 ordered, 2 returned and 5 storno units in the chosen window, returns are **2%** and refusals **3%**. Cross-account order IDs can be ambiguous because the legacy RMA and storno records lack selling-account IDs. Row 55 stays blank for a missing rate and displays an explicit zero as 0%. [Rate calculation](../src/main/java/ro/sellfluence/db/ProfitCalculatorTable.java) · [Monthly counts](../src/main/java/ro/sellfluence/db/MonthlyUnitCounts.java) · [Central returns overview](https://docs.google.com/spreadsheets/d/1bOPbTkbvQL3g3Q0hzyNhaTAt--BNAFSZ5bV2PtAKh80/edit#gid=1118932541)

## Estimated import lots

The calculator estimates the current import using first in, first out (FIFO). It starts from the Stocuri opening balance for the product, adds actual receipts through the Bucharest reporting date, applies stock adjustments and subtracts effective sales to date. It allocates that balance to received lots from newest to oldest. The oldest lot with units left is the estimated current lot. Missing sales coverage, unreconciled import quantities or a balance above the total quantity in known receipts can leave the current lot blank. [Stock balances and forecasts](stocuri.md) · [Reference import calculation](https://docs.google.com/spreadsheets/d/1fNOYIx057225mG-jo71a7U1CD95b7cqDVPScvsHT0ng/edit#gid=2129944412)

Dossiers must belong to the selected vendor group and match the product by code, or by an exact PNK unique to that group when the code is absent. Conflicting identifiers and deleted dossiers are excluded. Historical imports can contribute even if they were imported from worksheets and have no category shipment link.

Receipt date, order date and register position determine the receipt sequence. For incoming lots, tracking ETA, planned month or order date establishes the sequence. The demand remaining this month is the monthly sales forecast minus effective sales so far, floored at zero. The depletion estimate needs a continuous forecast through the expected depletion date.

### Landed costs and exposure

Import costs are first allocated across the whole dossier, then averaged for the matching product lines by quantity. The dossier uses separate effective exchange rates for purchase and freight. It uses the applicable duty and VAT rates or allocates recorded payments across lines according to their cost bases. A missing component stays blank, and a recorded zero remains usable. Prior-month exposure values the previous month's gross sales at today's estimated landed cost. [Dossier allocation rules](stocuri.md#import-dossiers-and-landed-cost)

For example, a dossier price of USD 5 per unit at 4.60 RON/USD gives **23.00 RON** purchase cost. A selling price of 121 RON and 14% commission gives **16.94 RON** commission. For a `Venit` product with that price, shared VAT of 21%, courier cost of 10 RON and an income-tax rate of 1%, turnover tax is **1.10 RON** per unit.

## FBE tier and excess weight

For length, width and height in **mm**, find the smallest tariff limit that covers each corresponding axis. For a tied limit take the highest tier ID. An unmatched axis contributes ID zero. Use the highest of the three IDs. All three axes and the weight must be known, and at least one axis must match. Tier selection uses the dimensions in their original orientation.

For each fee, excess kg = max(0, ceil(weight in grams ÷ 1,000 − tier weight band in kg)). Fee = base RON + excess kg × surcharge in RON/kg. Zero excess needs only the base fee. A missing surcharge leaves that fee blank when there is excess weight. For example, a 1,800 g parcel in a 1 kg band incurs **one** kg of surcharge. The grid has 12 shared, editable tiers. With its original limits, a dimensional tie among tiers 9–12 selects 12 regardless of weight. [Tier calculation](../src/main/java/ro/sellfluence/api/ProfitCalculatorFbeCosts.java) · [Tariff grid](https://docs.google.com/spreadsheets/d/1VkeF6LQMGVXZRBuVee2p2Oby0JYbmSwc8gBbdLrlcXk/edit#gid=1892248028)

## Date Calcul

Each vendor group has current general settings, operating costs and two named monthly cost lists. Saving a section checks that section's revision. **Setări comune tuturor grupurilor** has its own revision and supplies the shared turnover-tax VAT rate. Enter `14` for 14%. The database stores `0.14`. [Settings evaluator](../src/main/java/ro/sellfluence/db/ProfitCalculatorSettingsTable.java) · [Settings editor](../src/main/resources/static/js/profit-date-calcul.js)

| Source cell(s) | Field or unit | Application rule |
| --- | --- | --- |
| C4–C6 | Genius order share, monthly capital rate, monthly inflation rate | Percentages. |
| C7 | Average days per month | Fixed at `365 ÷ 12` for financing and inflation calculations. |
| C8 | Previous-month gross units | Sum status-4 line quantities across **all selling accounts** for PNKs in the selected group's product catalog, including withdrawn products. The period is the previous Bucharest calendar month. No sales gives zero. A matching null quantity makes the total unknown. Row 35 instead filters the selling account's group. |
| C9–C13 | Group VAT, income tax, profit tax, dividend tax, unaccounted storno | Percentages. The application uses C9 in expenses and C10 in turnover tax. The worksheet uses C11–C13 for profit tax, dividend tax and eMAG Ads. |
| C21–C24, C28 | Packing, courier, Genius, monthly accounting, warehouse preparation | Current group amounts in RON excluding VAT. Accounting is RON/month, the other amounts apply per unit or shipment. |
| F4:G38, L4:M38 | Monthly employee and miscellaneous amounts | G39 and M39 each sum known RON amounts. Blank entries contribute nothing and an empty list totals zero. |
| C25–C27 | Accounting, employee and miscellaneous cost per unit | Divide C24, G39 and M39 respectively by C8. The result requires a known numerator and a positive unit count. |
| C29 | Monthly interest cost per unit | Blank pending a lending and repayment source. |
| Shared VAT | Reference VAT for turnover tax, % | A separate editable rate for all groups. The initial setting was 21%. Row 100 uses the current saved value. |

The initial group settings came from the four Date Calcul sheets. [J](https://docs.google.com/spreadsheets/d/1gJ3kSwji42pK3fOJq4y0GCnqU_YBpEYN8kusOQ_Ae6w/edit#gid=1890550797) · [K](https://docs.google.com/spreadsheets/d/18qtL7f778Z-A3W-i7JBDC2GxF33Jzvzd4OhpgpwvYtQ/edit#gid=1890550797) · [S](https://docs.google.com/spreadsheets/d/16VK84fOII89oJBZur5tfH-HhOvLGzTrb-7UMVlzm5L0/edit#gid=1890550797) · [Z](https://docs.google.com/spreadsheets/d/101n77SJjDEJqW4ko6IJh2reC8XMho8ou4yausmcuUXY/edit#gid=1890550797) · [Shared VAT source](https://docs.google.com/spreadsheets/d/1q8lltfW6bMc3nEzoes7lrAn2Kp_W5UdH5VECtLaIejw/edit#gid=39814256&range=E3)

## Inputs still needed

Parcel preparation and storage stay blank pending a reliable product fulfillment source. Defective-product and replacement costs also depend on fulfillment when their event rates are positive. The FBE reference tariffs in rows 57–60 and the refusal cost in row 83 use independent inputs.

Profit, total cost, margin and ROI need the remaining operating expenses. The application needs verified FBE storage charges, monthly eMAG Ads coverage and attribution, and records for reviews, EEE, batteries, packaging, SMS and loan interest. [Advertising workbook](https://docs.google.com/spreadsheets/d/1lTej6Or4ozRAZwpwA8h7PJLQSZQjhR6-lxGg8oa_8do/edit) · [Outstanding decisions and developer checks](TASK_NOTES.md)
