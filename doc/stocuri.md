# Stocuri

Open **Stocuri → Categorii** for monthly stock by product and **Stocuri → Importuri** for shipment tracking and landed costs. [Category report inputs](../src/main/java/ro/sellfluence/db/StockCategoryTable.java) · [Shipment register](../src/main/java/ro/sellfluence/db/StockImportTable.java)

**Stocuri → Centralizator stoc** shows month-end balances from **Categorii** through December of the year containing the eighth month after today. **Luna epuizării** is the first month from now with a negative closing balance. Hover or focus to see when the first temporary shortage could occur under earlier and later receipts. **Atenție!** flags a continuing product with a negative base closing through the SEA month, inclusive. **Cerere ridicată** checks the same horizon using demand at least 30% above the automatic estimate, or the upper demand bound when it is higher. [Monthly indicators](../src/main/java/ro/sellfluence/db/StockCentralizer.java) · [Daily estimate](../src/main/java/ro/sellfluence/db/StockDepletionForecast.java)

The transport markers estimate arrival for an order placed today. From each group's **Setari**, AIR and SEA use the lead times in months. RAIL uses `AIR date + round(days between AIR and SEA dates × (RAIL transit days − AIR transit days) / (SEA transit days − AIR transit days))`. BF marks November. For legacy snapshots without access to Sheets, the original **S. Stocuri** workbook uses its settings captured on 8 December 2026.

## Stock categories and monthly estimates

### eMAG market history

Run **Importă rapoartele de piață eMAG** from Tasks to read the [market reports folder](https://drive.google.com/drive/folders/1Ft6ubWZcx50yP_fGoTqhA7H4sJG3nsPM). The import is manual. For a private offline capture, run `ImportEmagMarketReports --snapshot=/path/to/snapshots --db=emagLocal --apply`; use `--dry-run` to validate first. The importer accepts a workbook JSON file, its gzip equivalent, or a directory of these files.

`market_category_month` holds published category totals by report category, country and month. `market_product_month` holds reported net units by PNK, including signed adjustments. Both expose `mom_growth = (units − previous units) / previous units` for consecutive known months with a positive previous total. A zero over an empty column means missing data. Quarters and annual totals validate the monthly quantities.

Each selected month comes from one workbook. Importing a valid workbook in **Update** replaces reports outside Update with the same category code and normalized title, including older months. The import skips those reports on later runs. Use `ImportEmagMarketReports --prune-superseded --db=emagLocal --dry-run` to preview existing replacements and the months removed. The same command with `--apply` deletes the superseded data from PostgreSQL.

Source references and discrepancies are recorded with the import. These market quantities are separate from our finalized orders and the sales forecasts below.

Choose a group, category and period. The default covers the previous three months, the current month and the next six. The table shows monthly stock, arrivals and category totals. Click a product's stock in a month to open its available actions.

### Where the closing stock comes from

| Field | Source or calculation |
| --- | --- |
| Opening stock | A manually adjusted closing carries into the next month. Otherwise use the previous employee closing count, the first-of-month count in the workbook's `Stoc la data` tab, then the previous closing balance. Only inventory dates already reached qualify. |
| Importuri | Monthly base + units from the linked shipments. A saved manual base takes precedence over the worksheet value. |
| Retrageri and Corecții | Signed worksheet withdrawals and stock corrections. Previously saved employee stock corrections still take precedence over the sheet. Unspecified movements contribute zero. |
| Calculated closing | `opening stock + imports + signed withdrawals + signed correction − demand`. It stays blank if either opening stock or demand is unknown. |
| Stoc final | By default, use the employee closing count, then the worksheet count at the start of the next month when that date has arrived, then the calculated closing. After a direct edit, use the entered stock plus changes in opening stock and stock movements, minus changes in demand. Only changes with a known starting value count. When the monthly sales estimate is unavailable, the edit tracks known sales. |

**Stoc total** sums the product balances for the month. Stock and sales forecasts are displayed in whole units (40.25 appears as 40 and 40.5 as 41). Calculations and totals use the underlying quantities before rounding. [Stock calculation and count precedence](../src/main/java/ro/sellfluence/db/StockCategoryReport.java) · [Worksheet counts and movements](../src/main/java/ro/sellfluence/googleapi/StockCategorySheetReader.java)

### Sales, forecasts and risk colors

Hover over a product's stock to see estimated sales, finalized eMAG sales and any adjustments for that month. Finalized units come from orders for that PNK across the selected group's eMAG accounts. Zero means no finalized units in a covered month. A dash indicates missing data. [Finalized sales query](../src/main/java/ro/sellfluence/db/StockCategorySales.java)

**Piață** comes from row 3, `Tot. cat. sales/month`, in the category sheet. For past and current months, **Cota noastră de piață** is finalized category sales to date divided by monthly market volume. For future months, **≈** shows the sheet’s `Marketshare` percentage (row 6). A missing percentage appears as **—**. [Category sheet reader](../src/main/java/ro/sellfluence/googleapi/StockCategorySheetReader.java)

| Period | Demand used for closing stock |
| --- | --- |
| Completed month | Use verified sales if supplied, otherwise finalized quantities for a fully covered month. Partial database history alone leaves demand blank. |
| Current and future months, automatic estimate | Start with our sales in the same month of the previous year. If that history is missing, use the average of at least two covered months among the last three completed months. The existing worksheet month-to-month estimate is the final fallback. |
| Current month, after the waiting period | Use sales recorded so far plus the seasonal rate for the remaining effective days. When there is no seasonal estimate, the existing projection from sales to date is available after the waiting period. The current estimate has known sales to date as its lower bound. |

For categories linked to a confirmed Miki workbook and country, the forecast can adjust for actual market volume in the last three completed months relative to the same three months a year earlier. The change in the product's measured share further adjusts the seasonal estimate when both periods have comparable data. Rank follows sales volumes in that market. Older market observations are shown with their month for context. [Forecast rules](../src/main/java/ro/sellfluence/db/StockCategoryReport.java)

Open the details of a current or future month to see the demand interval, forecast inputs and the stock scenarios. The historical error margin uses the 80th percentile of absolute seasonal errors over up to 12 completed months. With fewer than six comparable months, the interval uses a 30% planning margin. Forecast confidence has its own green, yellow or red indicator. A direct monthly estimate is marked **Manual**. The stock scenarios carry imports, signed withdrawals and corrections through each month and use the same physical counts as the base.

Green marks an incoming shipment. Zero and negative closing stock appear in red. Yellow marks a positive balance with at most 30 days of stock at the month's sales rate. A category total stays blank if any product's quantity is unknown. [Coverage and overview totals](../src/main/resources/static/js/stocuri-categorii.js)

### Updating a product's month

| Edit | When and how it takes effect |
| --- | --- |
| **Adaugă import** | Available when the product has no import for the current or selected future month. Choose a new dossier or an editable one for that month. Today's dossiers appear first. A dossier without a planned month adopts the selected month. If it already contains the product, its recorded quantity is used. |
| **Șterge import** | Select the product's import. For a worksheet quantity, deletion sets the monthly amount to zero. For a shared dossier, it removes just that product. Removing its last product moves the dossier to **Importuri șterse**. |
| **Modifică stocul final** | Enter a whole number for a known stock balance. Changing **812** to **800**, then adding an import of 10, gives **810**. **Anulează ajustarea stocului** restores the underlying calculation or inventory. |
| **Modifică vânzările estimate** | For the current or a future month, enter a whole number, including zero. It takes precedence for projected stock and the next month's forecast until the month ends. Clearing it restores the usual calculation with any saved sales corrections. |
| **Ajustează vânzările** | In the current or a past month, set an exact total or enter a signed adjustment. A total of 47 with adjustments of +3 and +2 gives **52 units**. With an automatic forecast of 60, +3 gives **63 units**. |
| **Modifică importul** | Click **Import** in the product's month. Select the worksheet quantity to edit or reset it, or select a shipment to edit its dossier in **Importuri**. |

## Import dossiers and landed cost

**Categorii** and **Importuri** share each group's reference series. Accept the suggested number or enter your own reference, such as **49B** after **49A**. The next suggestion is **50**. New dossiers appear first in the register.

**Importuri șterse** keeps deleted dossiers and products removed from shared dossiers for three calendar months. **Restabilește** returns a dossier or restores a product's original quantities and prices to its dossier. If another import occupies the product's month, remove it before restoring the old one.

In the dossier, quantities are pieces, purchase prices are USD per piece, and packing measurements belong to this shipment. Use signed quantities for corrections and signed transfer amounts for refunds. Transfers record purchase, freight, duty or VAT, with a date, reference and RON/USD rate. Customs fields include DVI, NIR and TARIC entries. [Editor fields](../src/main/resources/static/js/importuri.js) · [Document and line fields](../src/main/java/ro/sellfluence/db/StockImport.java)

**De completat** lists the missing data. An undelivered dossier becomes **În curs** when it has a reference, company, order date, transport status and at least one product. Every line needs a model, PNK or product code, plus a quantity and unit price. For **Livrat**, enter the actual delivery date and NIR and complete the cost calculation. **De finalizat** means an employee can confirm the saved dossier. **Finalizat** records the employee and time and locks edits until the dossier is reopened. [Dossier rules](../src/main/java/ro/sellfluence/db/StockImportWorkflow.java)

| Calculation | Inputs and rule |
| --- | --- |
| Purchase | `quantity × unit USD` gives the line's purchase value in USD. Multiply by the purchase RON/USD rate for RON. Effective purchase and freight rates each use their own `total paid RON / total paid USD`, falling back to the entered rate. A transfer with one currency and a rate supplies the other currency. |
| Packing | `cartons = quantity / pieces per carton`. Multiply cartons by kg per carton and m³ per carton for line weight and volume. Shipment totals sum the available measurements. |
| Freight | Paid freight in RON takes priority over billed freight for costing. With both measures, allocate by weight if shipment kg/m³ **exceeds** the method's threshold, otherwise by volume. When only one positive measure is available, use it. `freight per unit = shipment freight × line share of selected measure / line quantity`. |
| Duty and VAT | For each unit, duty applies to purchase plus allocated freight. Use the line duty rate, or allocate an actual duty payment in proportion to this base. Apply VAT to purchase, freight and duty at the entered VAT rate, or allocate the actual VAT payment in proportion to the pre-VAT amount. Rates are fractions, e.g. `0.21` for 21%. |
| Landed cost and balances | Unit landed cost in RON includes purchase, freight, duty and VAT. Shipment total in RON sums the same four amounts. For each payment kind the balance is due minus paid. Freight balances use the billed invoice amount when recorded, falling back to transferred freight. |
| Dates | Transit ETA is dispatch date plus transit days. Production duration is dispatch date minus order date. Actual transit duration is receipt date minus dispatch date. All durations use calendar days. |

The default density thresholds (kg/m³) and transit days are **AIR** 200 / 12, **RAIL** 0 / 42, **SEA** 1000 / 90 and **TRUCK** 167 / 25. An entered or imported setting takes precedence. A missing denominator leaves the corresponding calculation blank. If shipment freight is known but a line lacks the selected packing measure, its freight cell can be blank while its landed cost uses zero allocated freight. Enter `0` for known free freight. Historical worksheet imports preserve the source's zero treatment for some missing sums, while finalization still checks for a recorded freight cost and a usable purchase rate when required. [Defaults, allocations and blank-value rules](../src/main/java/ro/sellfluence/db/StockImportCosts.java)

### Tracking and delivery dates

Under **Urmărirea transportului**, enter one reference. A recognized parcel opens its carrier link. For an ambiguous parcel reference select **AWB de colet**. Sea freight accepts a container, the shipping line's master bill of lading (MBL), or its booking number. With only a house bill or vessel name, ask the forwarder for one of those references. An explicit HTTP(S) link takes precedence and can also represent a shipment with several numbers.

Select **Activează sincronizarea pilot pentru acest import** and save to enroll it. ShipsGo can supply the discharge port, port ETA and a shipment map link. A new ShipsGo registration uses one tracking credit. 17TRACK can supply a courier delivery window and populate **Data livrării** from a dated final delivery to the recipient. For a two-stage shipment the employee confirms final receipt. An employee-edited receipt date takes priority. When a provider estimate is unavailable, the register can show the transit-based estimate. [Reference rules](../src/main/java/ro/sellfluence/tracking/ImportTrackingReference.java) · [Receipt date safeguards](../src/main/java/ro/sellfluence/db/ImportTrackingTable.java)

For the pilot, set `TRACK17_API_TOKEN` or `SHIPSGO_API_TOKEN` in the process environment or the service account's existing `~/Secrets/apikeys.txt` (`/var/lib/supplierdb/Secrets/apikeys.txt` on SiteBunker). In the file, put one exact alias and its token on each line, separated by one tab. File changes take effect when the tracking task next checks a shipment. [ShipsGo API](https://shipsgo.com/ocean/container-tracking-api) · [17TRACK API](https://api.17track.net/en/doc)

## Refreshing the source data

Manual sales forecasts require database migration 66, applied at application startup. Live reads require Viewer access for `~/Secrets/googleServiceAccount.json` and enabled Google Drive and Sheets APIs. Each workbook name must resolve to one non-trashed file visible to the service account. Separate service accounts can use the same name for a production original and a test copy. Keep private snapshots outside Git.

### Importuri register

The **ImportStocuriFromSheets** IntelliJ run configuration previews the `Importuri` tab of `S. Stocuri` against `emagLocal`. For a live preview of missing dossiers, run the following command. An alternate workbook requires its exact name and group. [Run configuration](../.run/ImportStocuriFromSheets.run.xml) · [Importer options](../src/main/java/ro/sellfluence/app/ImportStocuriFromSheets.java)

```sh
mvn compile exec:java -Dexec.mainClass=ro.sellfluence.app.ImportStocuriFromSheets -Dexec.args="--db=emagLocal --missing-only --dry-run"
```

For historical backfill use the same snapshot files locally and on the VPS, one per register. Each file contains `spreadsheetName`, the original `spreadsheetId`, the numeric `Importuri` `tabId`, and a `snapshot` of unformatted values. Its `imports` array starts with the label range (column 1), then whole shipment blocks from column 7, each with a one-based `firstColumn` and `rows`. The other grids are `products`, `cartons`, `transit` and `vat`. Preserve numeric Sheets date serials, numeric quantities and string identifiers. [Grid layout](../src/main/java/ro/sellfluence/googleapi/StockImportSheetReader.java) · [Field mapping](../src/main/java/ro/sellfluence/apphelper/StockImportSheetParser.java)

```sh
(
set -e
for group in S K Z; do
    mvn compile exec:java -Dexec.mainClass=ro.sellfluence.app.ImportStocuriFromSheets \
        "-Dexec.args=--db=emagLocal --group=$group --spreadsheet-name='$group. Stocuri' --snapshot='/private/path/$group.json' --missing-only --dry-run"
done
)
```

Review counts, skipped templates, warnings and reference collisions. Replace `--dry-run` with `--apply` to insert missing shipments in one transaction per register. `--missing-only` preserves existing employee edits and confirmations on reruns. A reference collision blocks that register. App-created shipments and earlier copies absent from the source remain available. Running reconciliation without `--missing-only` can replace employee edits on eligible previously copied imports. [Reconciliation rules](../src/main/java/ro/sellfluence/db/StockImportTable.java)

### Category snapshots

For each of `S. Stocuri`, `K. Stocuri` and `Z. Stocuri`, export its numbered category tabs to a separate private file. The exporter reads forecast settings from `Setari`, effective market and movement values, literal numeric sales entries for comparison, and first-of-month physical counts from `Stoc la data`. Named categories can contain zero products. The output is replaced atomically once the complete workbook validates. [Category exporter](../src/main/java/ro/sellfluence/app/ExportStockCategoriesFromSheets.java)

```sh
mvn compile exec:java -Dexec.mainClass=ro.sellfluence.app.ExportStockCategoriesFromSheets \
    "-Dexec.args=--group=S --output='/private/path/S-categories.json'"
```

The envelope contains the vendor `group`, original Google `spreadsheetId` and a `categories` array. Each category supplies its numeric `sheetId`, original `title`, tab `position` and `source`. Months use `YYYY-MM`. Quantities are JSON numbers and movements retain their worksheet signs. Snapshots store `sheetMarketShare` as a fraction per month. For older snapshots, the report reads percentages from the original tab and caches them for one hour.

```json
{
  "group": "S",
  "spreadsheetId": "example_workbook_id",
  "categories": [{
    "sheetId": 123,
    "title": "Trimmers",
    "position": 3,
    "source": {
      "firstMonth": "2026-01",
      "lastMonth": "2027-12",
      "startAfterDays": 5,
      "delayDays": 0.5,
      "marketUnits": {"2026-02": 240, "2026-03": 300},
      "sheetMarketShare": {"2026-02": 0.125},
      "products": [{
        "name": "Example product",
        "company": "Example seller",
        "pnk": "EXAMPLEPNK",
        "withdrawn": false,
        "months": {"2026-03": {"openingStock": 22, "imports": 10, "withdrawals": -2, "offset": 1}}
      }]
    }
  }]
}
```

Preview the category counts before replacing `--dry-run` with `--apply` to commit one workbook. Reruns update only changed tab metadata and source data. Omitted tabs remain available. Employee observations, plans and corrections survive reimport. A sheet ID already tied to a different source workbook in the same group blocks the transaction. [Category snapshot importer](../src/main/java/ro/sellfluence/app/ImportStockCategoriesFromSnapshot.java)

```sh
mvn compile exec:java -Dexec.mainClass=ro.sellfluence.app.ImportStockCategoriesFromSnapshot \
    "-Dexec.args=--db=emagLocal --snapshot='/private/path/S-categories.json' --dry-run"
```
