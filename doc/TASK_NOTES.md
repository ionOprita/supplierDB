# Profit calculator maintenance notes

The formula reference covers **By Category** calculations, including pending formulas, and identifies which rows appear in both views. Workbook row numbers refer to the **Actual** area. **By Category** reads product and import data. Use **Simulation** for hypothetical inputs. [Formula reference](ProfitCalculator.md) · [Simulation](PC-Simulation.md)

## Decisions awaiting confirmation

| Original question | Current behavior | Decision needed |
| --- | --- | --- |
| 4. Settings ownership and dates | Date Calcul keeps current settings per vendor group. The turnover-tax VAT and the FBE tariff grid are shared. | Who owns each setting, and should a calculation for an earlier month use effective-dated values? |
| 5. Import costs and timing | Stocuri dossiers supply landed costs. Estimated FIFO uses the product stock balance to select the current lot. Prior-month exposure values gross units at the current estimated landed cost. | Which source can identify the actual lot for each sale if historical lot-level costing is needed? |
| 6. Operating expenses | The application stores FBE processing tariffs and selected group expenses. Other rows, including eMAG advertising, have incomplete coverage or attribution. | Identify the owner, source and period for FBE storage, environmental fees, packaging, SMS, review acquisition and lending. For advertising, confirm which monthly report and PNK matching rules reproduce the relevant spend. |
| 7. FBE tier selection | Each dimension selects its nearest covering threshold, and the highest selected ID wins. Identical dimensional limits on the four extra-large tiers therefore select tier 12. | Confirm whether tier selection should also use weight, girth, orientation or a requirement that every axis fit. The existing dimension rule applies until a replacement is approved. |
| Fulfillment source | Parcel preparation and storage stay blank. Replacement cost is zero for a known zero replacement rate. Other fulfillment-dependent branches need the dispatch source. | Identify a reliable source for how each product is fulfilled. |

## Dependencies and checks

The daily replacement-rate import needs service-account read access to the central returns overview. The estimated import lots use PostgreSQL records from **Stocuri → Categorii** and **Stocuri → Importuri**. Keep workbook row numbers stable when updating field labels or formulas. [Stock records and historical imports](stocuri.md) · [Replacement-rate importer](../src/main/java/ro/sellfluence/app/ImportProfitCalculatorReplacementRates.java) · [UI row mapping](../src/main/resources/static/js/profit-calculator-table.js)

Run `mvn '-Dtest=*ProfitCalculator*Test' test` and `node --test src/test/js/profit-*.test.mjs`. Set `ADS_TEST_DB_URL` to a disposable database for PostgreSQL integration tests. Cover missing or overlapping receipts, separate purchase and freight rates, missing inputs, known zeroes and products ineligible for calculation.
