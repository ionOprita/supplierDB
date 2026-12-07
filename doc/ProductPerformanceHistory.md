# Import historical Product Performance data

`ImportProductPerformanceHistory` reads the approved Sellfusion, Zoopie, Koppel and Judios spreadsheets into an auditable PostgreSQL history. Use it when importing or correcting historical observations. Live collection runs independently.

| Source tab | What it supplies |
| --- | --- |
| `Date Organic/W.` | Weekly observations of rolling 30-day visits and source conversion/GMV, plus stock, VAT-inclusive offer price and classification. Source GMV and conversion are retained for audit. |
| `eMAG ADS/W.` | Rolling 30-day impressions, clicks, spend, sales, units and sales count for each Ads group. Spend and sales exclude VAT. |
| `Nr. Rew. Fam./W.` and `Rating Fam./W.` | Family-level counts and ratings with their source dates. The live report calculates reviews from individually dated publications for the selected PNK. |

**Matching.** Source rows must match the `Date Prod.` catalogue by exact PNK, name and company where supplied, then the database product by code, PNK and mapped selling account. A unique code/account may resolve a missing database PNK. Conflicts and ambiguities go to the audit report. Weekly snapshots can overlap. Adding them double-counts activity. [Approved sources and identity rules](../src/main/java/ro/sellfluence/apphelper/ProductPerformanceHistoryImporter.java)

**Blanks and corrections.** A blank Ads value becomes zero only when raw records match the product and category, sum to zero and cover the full source window. A corrected, explicitly blank dated cell can withdraw an earlier value. Removing the entire row or all headers for a date and domain leaves the previous revision in effect. If a date still has other metrics, the new snapshot replaces the old one, including any newly missing metric. Each revision retains its source spreadsheet, tab, range and hash.

## Preview and apply

1. Choose the database alias and an inclusive cutoff date. Run the preview and review the generated `<sha256>-report.json` for coverage, unresolved products, recovered zeroes and errors. The adjacent `<sha256>.json` contains private source data.

```sh
mvn compile exec:java -Dexec.mainClass=ro.sellfluence.app.ImportProductPerformanceHistory \
  -Dexec.args="--db=emagLocal --through=2026-11-06 --out=/tmp/product-performance-history"
```

2. To limit the run, add `--only=Judios` (or another approved report). To replay recorded ranges, add `--capture-file=file1.json,file2.json`. Each capture supplies sheet metadata and bounded, typed `UNFORMATTED_VALUE` or `FORMULA` ranges. [Capture reader](../src/main/java/ro/sellfluence/apphelper/ProductPerformanceHistoryCaptureReader.java)
3. To apply, repeat the same command with the same cutoff, reports and captures, adding `--apply --expected-hash=REVIEWED_SHA256` inside `-Dexec.args`. The importer refuses incomplete or changed input. One transaction stores the batch and observations. Repeating the same hash is idempotent.
4. A local apply accepts schema 49 or newer and can upgrade 48 to 49. A remote write also requires `--allow-remote` and the current CLI requires **exactly schema 49**. It refuses newer remote schemas. [CLI checks](../src/main/java/ro/sellfluence/app/ImportProductPerformanceHistory.java) · [Report formulas and fallback rules](ProductPerformance.md)
