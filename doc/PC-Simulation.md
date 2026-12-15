# Profit Calculator Simulation

**Profit calculator → Simulation** estimates the per-unit and monthly economics of one future product. Enter all assumptions in the form. Costs are in RON per unit unless an input label specifies USD, RON per month, or a fee per shipment. Enter `14` for 14%. Enter `0` for a cost or rate that does not apply. A dash means a required input is missing or invalid, or a ratio has a zero denominator. The page recalculates locally as you edit. [Workbook test scenarios](https://docs.google.com/spreadsheets/d/16VK84fOII89oJBZur5tfH-HhOvLGzTrb-7UMVlzm5L0/edit#gid=881551067) · [Workbook sample products](https://docs.google.com/spreadsheets/d/16VK84fOII89oJBZur5tfH-HhOvLGzTrb-7UMVlzm5L0/edit#gid=44693170)

In the formulas, **price** means the entered selling price including VAT. `Gross(x)` is `x × (1 + VAT rate)`. `Compound(basis, rate, days)` is `basis × ((1 + rate)^(days ÷ average days per month) − 1)`. A known zero event or financing rate gives a zero contribution without requiring the associated fee or time inputs. Allocate monthly operating costs using projected **group** sales. Scale projected results using the **product** sales forecast.

Simulation loads the same saved inputs for all users and vendor groups. Valid changes save automatically, including clearing a field. Concurrent edits to different fields are merged. If two users edit the same field, the last saved value is used. Calculated results are recomputed from the saved inputs when the page opens.

| Computed value | Formula |
| --- | --- |
| Purchase cost | Purchase USD × RON/USD. |
| Freight cost | Freight USD × RON/USD. |
| Customs base | Purchase cost + freight cost. |
| Customs duty | Customs base × duty rate. [^import] |
| Import VAT | (Customs base + customs duty) × import VAT rate. [^import] |
| Exposure per unit | Customs base + customs duty + import VAT. |
| Average days in stock | Planned days from delivery to stock depletion ÷ 2. [^stock] |
| Transit basis | For AIR, customs base. For SEA, RAIL or TRUCK, purchase cost. |
| Transit financing | `Compound(transit basis, monthly capital rate, transit days)`. |
| Post-delivery financing | `Compound(exposure per unit, monthly capital rate, average days in stock)`. |
| Inflation | `Compound(transit basis, monthly inflation rate, transit days + average days in stock)`. |
| FBE preparation | `Gross(FBE processing fee)`. |
| Refusal cost | Refusal rate × FBE preparation. This estimate also applies to Minulescu when a refusal rate is entered. [^refusal] |
| Parcel preparation | For eMAG, FBE preparation. For Minulescu, the entered own-warehouse preparation cost. |
| Storage | For eMAG, `Gross(FBE storage fee)`. For Minulescu, zero. |
| SMS cost | `Gross(SMS fee)`. |
| EEE cost | `Gross(EEE fee)`. |
| Battery cost | `Gross(battery fee)`. |
| Packaging cost | `Gross(packaging fee)`. |
| Defective handling | For eMAG, parcel preparation + `Gross(FBE return fee)` + `Gross(FBE withdrawal fee)` + storage. For Minulescu, parcel preparation. |
| Defective services | Defective handling + EEE cost + battery cost + SMS cost. |
| Defective-product cost | Return rate × (exposure per unit + transit financing + post-delivery financing + defective services). [^defects] |
| Replacement withdrawal | For eMAG, the FBE withdrawal fee excluding VAT. For Minulescu, zero. |
| Replacement cost | Replacement rate × `Gross(replacement withdrawal + packing fee + 2 × courier fee)`. |
| eMAG commission cost | Price × commission rate. |
| Genius cost | Genius order share × `Gross(Genius fee)`. |
| eMAG Ads cost excluding VAT | Price × eMAG Ads budget rate. [^ads] |
| Total ads cost | `Gross(eMAG Ads cost excluding VAT + Google Ads cost + social media Ads cost)`. |
| Accounting cost | Monthly accounting cost ÷ projected group sales. |
| Employee cost | Monthly employee cost ÷ projected group sales. |
| Miscellaneous cost | `Gross(monthly miscellaneous cost ÷ projected group sales)`. |
| Loan interest cost | Monthly loan interest ÷ projected group sales. |
| Turnover tax | Under `Venit`, (price ÷ (1 + turnover-tax VAT rate) + courier fee) × income-tax rate. Under `Profit`, zero. |
| VAT fraction of a gross amount | VAT rate ÷ (1 + VAT rate). |
| Creditable expense base | Refusal cost + return rate × defective services + replacement cost + parcel preparation + storage + Genius cost + SMS cost + accounting cost + total ads cost + EEE cost + battery cost + packaging cost + miscellaneous cost. |
| Net VAT | For a VAT payer, VAT fraction × price − import VAT − VAT fraction × creditable expense base. For a nonpayer, zero. A negative balance represents a modeled credit. [^vat] |
| Base cost | Exposure per unit + refusal cost + defective-product cost + replacement cost + eMAG commission cost + parcel preparation + storage + Genius cost + SMS cost + accounting cost + total ads cost + entered review cost + EEE cost + battery cost + packaging cost + employee cost + miscellaneous cost + loan interest cost + turnover tax + net VAT. |
| Profit before tax | Price − base cost. |
| Profit tax | Under `Profit`, max(0, profit before tax) × profit-tax rate. Under `Venit`, zero. |
| Dividend tax | Under `Profit`, max(0, profit before tax − profit tax) × dividend-tax rate. Under `Venit`, zero. [^dividends] |
| Total cost per unit | Base cost + profit tax + dividend tax + transit financing + post-delivery financing + inflation. [^total] |
| Net profit per unit | Price − total cost per unit. |
| Cash retained per unit | Net profit per unit + purchase cost + freight cost + transit financing + post-delivery financing. |
| Profit margin | Net profit per unit ÷ price. |
| ROI | Net profit per unit ÷ exposure per unit. |
| Monthly exposure | Exposure per unit × projected monthly product units. |
| Monthly net profit | Net profit per unit × projected monthly product units. |

## Proposed changes

| Computed value | Formula |
| --- | --- |
| Purchase cost | Purchase USD × RON/USD. |
| Freight cost | Freight USD × RON/USD. |
| Customs base | Purchase cost + freight cost. |
| Customs duty | Customs base × duty rate. [^import] |
| Import VAT | (Customs base + customs duty) × import VAT rate. [^import] |
| Exposure per unit | Customs base + customs duty + import VAT. |
| Average days in stock | Planned days from delivery to stock depletion ÷ 2. [^stock] |
| Transit basis | For AIR, customs base. For SEA, RAIL or TRUCK, purchase cost. |
| Transit financing | `Compound(transit basis, monthly capital rate, transit days)`. |
| Post-delivery financing | `Compound(exposure per unit, monthly capital rate, average days in stock)`. |
| Inflation | `Compound(exposure per unit, monthly inflation rate, transit days + average days in stock)`. |
| FBE preparation | `Gross(FBE processing fee)`. |
| Refusal cost | Refusal rate × FBE preparation. This estimate also applies to Minulescu when a refusal rate is entered. [^refusal] |
| Parcel preparation | For eMAG, FBE preparation. For Minulescu, the entered own-warehouse preparation cost. |
| Storage | For eMAG, `Gross(FBE storage fee)`. For Minulescu, zero. |
| SMS cost | `Gross(SMS fee)`. |
| EEE cost | `Gross(EEE fee)`. |
| Battery cost | `Gross(battery fee)`. |
| Packaging cost | `Gross(packaging fee)`. |
| Defective handling | For eMAG, parcel preparation + `Gross(FBE return fee)` + `Gross(FBE withdrawal fee)` + storage. For Minulescu, parcel preparation. |
| Defective services | Defective handling + EEE cost + battery cost + SMS cost. |
| Defective-product cost | Return rate × (exposure per unit + transit financing + post-delivery financing + defective services). [^defects] |
| Replacement withdrawal | For eMAG, the FBE withdrawal fee excluding VAT. For Minulescu, zero. |
| Replacement cost | Replacement rate × `Gross(replacement withdrawal + packing fee + 2 × courier fee)`. |
| eMAG commission cost | Price × commission rate. |
| Genius cost | Genius order share × `Gross(Genius fee)`. |
| eMAG Ads cost excluding VAT | Price × eMAG Ads budget rate. [^ads] |
| Total ads cost | `Gross(eMAG Ads cost excluding VAT + Google Ads cost + social media Ads cost)`. |
| Accounting cost | Monthly accounting cost ÷ projected group sales. |
| Employee cost | Monthly employee cost ÷ projected group sales. |
| Miscellaneous cost | `Gross(monthly miscellaneous cost ÷ projected group sales)`. |
| Loan interest cost | Monthly loan interest ÷ projected group sales. |
| Turnover tax | Under `Venit`, (price ÷ (1 + turnover-tax VAT rate) + courier fee) × income-tax rate. Under `Profit`, zero. |
| VAT fraction of a gross amount | VAT rate ÷ (1 + VAT rate). |
| Creditable expense base | Refusal cost + return rate × defective services + replacement cost + parcel preparation + storage + Genius cost + SMS cost + accounting cost + total ads cost + EEE cost + battery cost + packaging cost + miscellaneous cost. |
| Net VAT | For a VAT payer, VAT fraction × price − import VAT − VAT fraction × creditable expense base. For a nonpayer, zero. A negative balance represents a modeled credit. [^vat] |
| Base cost | Exposure per unit + refusal cost + defective-product cost + replacement cost + eMAG commission cost + parcel preparation + storage + Genius cost + SMS cost + accounting cost + total ads cost + entered review cost + EEE cost + battery cost + packaging cost + employee cost + miscellaneous cost + loan interest cost + turnover tax + net VAT. |
| Profit before tax | Price − base cost. |
| Profit tax | Under `Profit`, max(0, profit before tax) × profit-tax rate. Under `Venit`, zero. |
| Dividend tax | Under `Profit`, max(0, profit before tax − profit tax) × dividend-tax rate. Under `Venit`, zero. [^dividends] |
| Total cost per unit | Base cost + profit tax + dividend tax + transit financing + post-delivery financing + inflation. [^total] |
| Net profit per unit | Price − total cost per unit. |
| Cash retained per unit | Net profit per unit + purchase cost + freight cost + transit financing + post-delivery financing. |
| Profit margin | Net profit per unit ÷ price. |
| ROI | Net profit per unit ÷ exposure per unit. |
| Monthly exposure | Exposure per unit × projected monthly product units. |
| Monthly net profit | Net profit per unit × projected monthly product units. |

> For AIR, SEA, RAIL, and TRUCK, should we apply inflation to the purchase cost and inbound freight only, or should we also include customs duty and import VAT? The proposed formula uses exposure per unit, which includes all four costs.

[^import]: The workbook scenarios apply VAT to purchase plus freight and calculate duty on that amount including VAT. Simulation uses the [import dossier bases](stocuri.md#import-dossiers-and-landed-cost), which apply duty before VAT. The choice changes the duty and import VAT portions of landed cost.
[^stock]: The workbook lets the operator enter average days in stock directly. That accommodates front-loaded or slow initial sales, which can make financing differ from the steady sell-through estimate used here.
[^refusal]: A warehouse-specific model could use the own-warehouse handling fee as the basis for refusals fulfilled by Minulescu. That shifts the expected refusal cost when warehouse handling and the FBE processing fee differ.
[^defects]: The workbook applies the VAT multiplier to the entire defective loss. That also increases the already calculated landed and financing costs. The simulator applies VAT to service fees entered excluding VAT and carries already-gross amounts directly.
[^ads]: The Actual area uses monthly campaign spend per unit, adjusted for unaccounted reversals. That estimate varies with the budget and sales volume. The scenario's cost per unit varies with its selling price.
[^vat]: The workbook multiplies the selling price plus courier by the VAT rate, and multiplies listed expenses by that rate for the deduction. That treats those amounts as VAT-exclusive and assumes a courier charge in the taxable sales base. Simulation models VAT included in the entered sale price, and uses the modeled expense list to estimate credits. Adding separately billed delivery to the revenue and VAT bases, or allowing further expense credits such as recoverable VAT on commission, would change the result when those amounts apply.
[^dividends]: Multiplying the profit-tax charge by the dividend rate, as the workbook does, makes the tax charge itself the dividend base. A partial-distribution model would use the declared share of post-profit-tax earnings as the base.
[^total]: The workbook deducts dividend tax from net profit but excludes it from total cost. Including it in total cost reconciles the displayed price, cost, and net profit.
