# Profit calculator maintenance notes

The [formula reference](ProfitCalculator.md) covers the values currently shown in **By Category**, their units and their blank or zero behavior. Workbook row numbers refer to the **Actual** area. Product overrides are shared, reviewable inputs. Manual replacements of individual worksheet formulas do not define a product-specific rule in the application.

## Decisions awaiting confirmation

| Original question | Current behavior | Decision needed |
| --- | --- | --- |
| 4. Settings ownership and dates | Date Calcul keeps current settings per vendor group. The turnover-tax VAT and the FBE tariff grid are shared. | Who owns each setting, and should a calculation for an earlier month use effective-dated values? |
| 5. Import costs and timing | USD purchase/freight overrides × a manual exchange rate supply rows 49/50 and 77/78. The calculator does not assign a sale to an import lot. | Which register entries or invoices identify the lot, unit quantities, allocations, currency, import VAT, customs and arrival date for a product sold? Validate the link and allocation before deriving cost or exposure. |
| 6. Operating expenses | The application stores FBE processing tariffs and selected group expenses. Other rows, including eMAG advertising, have incomplete coverage or attribution. | Identify the owner, source and period for FBE storage, environmental fees, packaging, SMS, review acquisition and lending. For advertising, confirm which monthly report and PNK matching rules reproduce the relevant spend. |
| 7. FBE tier selection | Each dimension selects its nearest covering threshold, and the highest selected ID wins. Identical dimensional limits on the four extra-large tiers therefore select tier 12. | Confirm whether tier selection should also use weight, girth, orientation or a requirement that every axis fit. The existing dimension rule applies until a replacement is approved. |

## Dependencies and checks

The daily replacement-rate import needs service-account read access to the central returns overview. The stored import fields for a product are mapped by the [product importer](../src/main/java/ro/sellfluence/apphelper/PopulateProductsTableFromSheets.java). Keep workbook row numbers stable when updating field labels or formulas. [Replacement-rate importer](../src/main/java/ro/sellfluence/app/ImportProfitCalculatorReplacementRates.java) · [UI row mapping](../src/main/resources/static/js/profit-calculator-table.js)

Run `mvn '-Dtest=*ProfitCalculator*Test' test` and `node --test src/test/js/profit-*.test.mjs`. Set `ADS_TEST_DB_URL` to a disposable database for PostgreSQL integration tests. Cover missing inputs, known zeroes and products ineligible for calculation.
