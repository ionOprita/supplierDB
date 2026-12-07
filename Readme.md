# eMAG -> Google Drive

### Product import background tasks

The server updates product data in two independent background tasks. `Populate products from sheets` reads
`Cons. Date Prod.` and preserves the existing `employee_sheet_tab` value. The lower-priority
`Update employee sheet tabs from sheets` task reads each employee spreadsheet's `Setari` tab and updates only
`employee_sheet_tab`. Successful employee spreadsheets are committed independently; failures are recorded and retried
after one hour without blocking the main product import or other higher-priority jobs.

### Background-task lanes, eMAG Ads, and offers

The server schedules background jobs in independent serial lanes. eMAG API transfers use `emagApiLane`, Google Drive
and Sheets transfers use `googleApiLane`, and each dashboard account has its own `emagDashboardLane:<account>` lane shared
by Ads and offers. Only one task can be active in a lane, preventing parallel logins for the same account, while tasks
in different lanes can run at the same time.

Automatic scheduling measures intervals from the latest attempt's start time. Its outcome selects the normal interval
after success or the failure interval after failure; an omitted failure interval defaults to the normal interval.
Tasks must finish before another attempt can start, and their time predicates can defer a due attempt until an allowed
window. Startup recovery preserves completed attempts' start times and clears interrupted attempts.

Migration 46 changes `tasks.error` to `TEXT` so large aggregated failures can be recorded along with task completion.
The Tasks page shows errors longer than 60 characters as a clickable preview. Open it to read the full error or
download the original text as a UTF-8 `.txt` file. The dialog keeps the selected error while the table refreshes.

Ad imports start before 07:00 in the server JVM's local timezone. After success, they wait one day from the attempt's
start; after failure, one hour. Each run uses the completed 31-day interval `[today - 31 days, today)`. Among Ads tasks,
campaigns and ad sets run first; keywords, search phrases, and targeted products are eligible only after a newer
successful campaigns run.

`Fetch offers for <account>` runs throughout the day, at least one hour after the previous attempt's start, whether it
succeeded or failed. It has priority when the account's lane becomes free; an already-running Ads task can delay it.
The existing task controls allow pausing automatic runs and requesting a manual run, while still preventing simultaneous
logins for the same account.

Migration 41 creates the `offers_` tables. An offer fetch downloads every page before atomically replacing the snapshot
for that vendor and date, including all nested records. The date is captured after fetching completes using
`Europe/Bucharest`. The last successful fetch of the day wins: absent offers are removed, and a successful empty result
clears that day's offers. Earlier dates and other vendors remain unchanged. Failed or incomplete fetches preserve the
previous snapshot. Migration 48 also stores the live visits capture timestamp and the rolling Last14/Last30
counters; imports without live provenance cannot supply report Clicks. Earlier daily snapshots are retained
permanently. See [eMAG dashboard API](doc/EmagDashboardAPI.md) and [Task history](doc/TaskHistory.md).

Production setup is documented in the [SiteBunker deployment guide](doc/SiteBunkerDeployment.md) and the [Windows deployment instructions](#windows-production-with-lets-encrypt).

- At startup, Ads and offers tasks are registered for every account returned by `EmagAccounts.getOTPAccounts`, with duplicate aliases
  registered once. There is no account filter; restart the server after changing the available accounts. If no accounts are
  returned, other background jobs continue without dashboard tasks.
- Each Ads account must match exactly one `vendor.account`. All Ad rows, keys, imports, and reports include that vendor's
  UUID, so different vendors can use identical campaign and ad-set IDs. Migration 39 assigns historical Ads to the vendor
  whose account is `sellfusion` in the database being upgraded and fails atomically if populated Ads cannot be assigned
  unambiguously.
- The campaign overview lists vendors with stored campaigns. Its vendor selector sits beside the period controls;
  drill-downs retain that vendor, and browser Back returns to the selected campaign overview. Report URLs require
  `vendorId`; old detail bookmarks without it must be reopened from the campaign overview.
- Ads, Offers and Reviews launch Chromium in headed mode. The Debian service uses Xvfb to supply a display.
  Playwright's Chromium binary must be installed in a location readable by the server account.
  The Windows run script sets `PLAYWRIGHT_BROWSERS_PATH` to its shared `playwright-browsers` directory and ensures that
  the matching binary is installed before starting the server. For other launch methods, run
  `mvn exec:java -Dexec.mainClass=com.microsoft.playwright.CLI -Dexec.args="install chromium"` under the server account.
- Set `ads.offline=true` only for cache-backed diagnostic runs. Cache files are read from and written under
  `AdsJSON/<alias>/`; old flat `AdsJSON/*.json` files are left untouched and are not reused. Offers always require fresh
  data and reject offline mode before opening a browser.
- Missing credentials, HTTP/API errors, malformed responses, and interrupted waits fail the task and are recorded in the
  task history rather than being reported as successful imports.

### Inspect offers through the direct eMAG API

`ro.sellfluence.test.FetchProductOffer` reads every page of `/product_offer/read` using the existing API credentials,
without opening Playwright or updating the database. Run it with a configured account alias:

```sh
mvn compile exec:java -Dexec.mainClass=ro.sellfluence.test.FetchProductOffer -Dexec.args='--account=sellfusion'
```

Use `--output=<path>` to change the default `target/product-offers.json`, or `--help` for usage. The output file is
overwritten on each run and contains a JSON array of the raw API response envelopes. Every HTTP 200
response is saved and flushed before decoding, so captured pages remain available if a later request or decoding fails.
A malformed response is retained verbatim and can make the archive invalid JSON. Java `ProductOffer` records are
printed to stdout only after every page succeeds; the count and output path are printed to stderr.

The API account needs API rights, and the machine's public IP must be whitelisted by eMAG. No status filter is applied,
so inactive and End of Life offers can be inspected too. Prices returned as `sale_price` exclude VAT. The endpoint
returns your own submitted product content; dashboard performance metrics, supply recommendations, and canonical
product content are not guaranteed by the specification. This utility supports comparing the two sources; production
offers snapshots continue to use the dashboard until their required fields and meanings have been verified.

### Explore campaign APIs

`ro.sellfluence.test.FetchCampaigns` samples the campaign APIs without initializing the database or issuing API writes.
It uses the same credential aliases as `FetchProductOffer`:

```sh
mvn compile exec:java -Dexec.mainClass=ro.sellfluence.test.FetchCampaigns -Dexec.args='--account=sellfusion --pnk=DDHSVQMBM'
```

The defaults are account `sellfusion` and PNK `DDHSVQMBM`; use `--help` for usage. Each run creates a fresh
`/tmp/emag-campaigns-<unique>/` directory. Response files preserve original JSON, including undocumented fields and
error responses; non-JSON bodies are retained as a `rawBody` string in a JSON capture. `index.json` records requests,
HTTP statuses, response filenames, outcomes, skipped calls, and assumptions, without credentials or authorization headers.

The explorer reads the full campaign catalog without status/date filters and samples the first 50 eligible offers per
campaign. It reads a categories baseline, then probes `campaign_id` for campaigns with restricted categories. A
`product_offer/read` lookup filtered by PNK resolves seller offer IDs for the badge-timeline and Smart Deals calls.
Eligible-offer samples have no documented product filter: absence of the selected PNK does not establish ineligibility.
The categories `campaign_id` selector and the use of the seller offer ID as Smart Deals `productId` are exploratory
assumptions, not verified API guarantees. Endpoint failures retain their responses and do not prevent unrelated calls;
the completion summary identifies failures and incomplete pagination.

### Product reviews

`Fetch product reviews from eMAG` starts in its own `emagReviewsLane` from 19:00 through 23:59 server-local time.
`Transfer product reviews to Google Sheets` starts in `googleApiLane` from 00:00 through 06:59 server-local time,
ahead of the other Google API tasks. Each task waits one day from the previous attempt's start after success, or one hour
after failure. Attempts start only within their allowed window. The transfer reads the database snapshot available when
it starts, so a fetch that runs past midnight can overlap it. The Tasks page provides manual-run and pause/resume controls.

The transfer replaces review values in `Date Recenzii` → `Introducere date`, beginning at B3. It preserves column A,
rows 1–2, and formatting, and clears stale values below the new data when the export shrinks.

The task reads products from the database and selects those with `continueToSell == true`, `retracted == false`,
and a nonblank PNK. It strips surrounding whitespace, fetches each distinct PNK once, and processes products
sequentially. A refresh with eligible products opens one fresh Chromium session, navigates to `https://emag.ro/`
once, and uses Playwright API requests for review pages. Each complete response is committed independently; an
individual failure is reported after the remaining products have been attempted. HTTP 500, 501, 502, and 504 responses
and Playwright transport failures receive up to four retries, with waits of 10, 20, 40, and 80 seconds. Chromium must
be installed for the server account as described above.

Migration 42 creates the `review` and `review_` tables. Reviews are identified by `(pnk, review_id)` and store
the latest observed contents, including related comments, users, products, prices, and images in relational tables.
Only reviews whose nested product PNK exactly matches the queried PNK are stored. Reviews shared from similar
products are skipped; reviews with a missing product or null/blank product PNK are skipped with a warning containing
the review ID and queried PNK. Migration 44 removes existing reviews without a matching product PNK, together with
their dependent data, and drops the redundant `review_product.part_number_key` column. Review exports use `pnk`.
`first_fetched_at` records the first observation, `last_fetched_at` the latest observation, and `last_changed_at`
the latest detected content change. A fingerprint of the complete parsed record detects changes, including votes
and comments, independently of eMAG's `modified` and `deleted` fields. Previous versions of edited content are
not archived.

Reviews and comments absent from later responses are retained. Compare `review.last_fetched_at` with
`review_fetch.last_successful_fetch_at` for the same PNK to identify reviews absent from the latest successful
fetch. For comments, compare their timestamp with their parent review's `last_fetched_at`. Successful empty
responses advance product fetch status; failed or incomplete responses preserve existing data and timestamps.
Fetch totals and summary metadata describe the complete API response, including reviews excluded by the PNK filter.
The first-review reference is cleared when that review is excluded.

### Product performance

The product-performance dashboard uses consecutive 14-day intervals and 30-day windows ending at each
month-end, plus a separately labelled rolling preview. Orders, Total Sales (fara TVA), Ads and average gross offer prices
use each row's explicit dates; Clicks uses the corresponding raw eMAG visits capture with its approximate
source-window alignment explained in the tooltip. Sales Price is labelled (cu TVA), Spend/CPC use
the net-credit convention, and Ads Sales is labelled (fara TVA), as confirmed in the eMAG platform.
The report scopes Orders and Total Sales to the selected eMAG account, matching Ads and product visits.
TACOS is available for each Ads group; Total also shows Ads Clicks / product Clicks and
Ads Sales / Total Sales. Their denominators must be positive; missing data remains unavailable.
The original Ads values are retained without additional VAT conversion. Existing GMV pages
retain VAT-inclusive amounts. See [Product performance calculations](doc/ProductPerformance.md)
for product matching, sources, formulas, unavailable columns, and partial-report errors.

### Stock imports

Employees can open **Stocuri → Importuri** to select a vendor group, create a shipment, or update its products, payments and receiving details. Each register can contain several selling companies. The editor calculates costs using the shipment's own packing measurements, transfer amounts and rates. A separate dossier indicator shows **De completat**, **În curs**, **De finalizat** or **Finalizat**. Employees can save drafts, confirm a delivered shipment when its receiving details and costs are complete, and reopen it for corrections.

Enter one shipment number under **Urmărirea transportului**. A parcel number opens the carrier or 17TRACK link immediately. For an ambiguous reference, select its type from the transport document. For sea freight, use the container, the shipping line's master bill of lading or its booking number. If you have only a house bill or vessel name, ask the forwarder for one of those references. An explicit HTTP(S) tracking link takes precedence.

To try automatic dates on a new shipment, select **Activează sincronizarea pilot pentru acest import** and save. ShipsGo supplies the discharge port, its ETA and a shipment map link when available. 17TRACK supplies the parcel delivery estimate and can fill **Data livrării** from a dated final delivery to the recipient. Employees retain control of the receipt date on two-stage shipments and of any date they edit manually. The register identifies estimates calculated from the dispatch date and transit time.

Configure the required provider in the service account's existing `~/Secrets/apikeys.txt` (`/var/lib/supplierdb/Secrets/apikeys.txt` on SiteBunker). Use one line per provider with the exact alias, one tab and its API token. The aliases are `TRACK17_API_TOKEN` and `SHIPSGO_API_TOKEN`. The process also accepts environment variables with those names. File changes are picked up when the tracking task next checks a shipment. Each new ShipsGo registration uses one tracking credit. [ShipsGo tracking API](https://shipsgo.com/ocean/container-tracking-api) · [17TRACK API](https://api.17track.net/en/doc)

The standalone **ImportStocuriFromSheets** IntelliJ run configuration previews the `Importuri` tab of `S. Stocuri` against `emagLocal`. On each run it looks up the exact workbook name in Google Drive and the tab name in Google Sheets. The workbook must be the only non-trashed Drive file with that exact name visible to the configured service account. Production and testing can use the same name because the production account sees the original workbook and the testing account sees the developer’s copy.

For a live Sheets import, the service account in `~/Secrets/googleServiceAccount.json` needs Viewer access to the workbook, with the Drive and Sheets APIs enabled. Apply the stock dossier migration to the target database before running the importer.

```sh
mvn compile exec:java -Dexec.mainClass=ro.sellfluence.app.ImportStocuriFromSheets -Dexec.args="--db=emagLocal --missing-only --dry-run"
```

For the historical backfill, use one private JSON snapshot per register. Keep the same files for the local and VPS runs. Each file contains the exact workbook name (`spreadsheetName`), its original `spreadsheetId`, the numeric `Importuri` `tabId`, and a `snapshot` object with the unformatted value grids used by `StockImportSheetReader`. Its `imports` array starts with the label range (column 1), then whole shipment blocks from column 7, each with a one-based `firstColumn` and `rows`. The lookup grids are `products`, `cartons`, `transit` and `vat`. Keep Sheets dates as numeric serials, numeric cells as numbers and text identifiers as strings. Store the files outside Git.

Preview all three historical registers, substituting the directory containing the private snapshots:

```sh
(
set -e
for group in S K Z; do
    mvn compile exec:java -Dexec.mainClass=ro.sellfluence.app.ImportStocuriFromSheets \
        "-Dexec.args=--db=emagLocal --group=$group --spreadsheet-name='$group. Stocuri' --snapshot='/private/path/$group.json' --missing-only --dry-run"
done
)
```

Review the counts, skipped templates, warnings and reference collisions. Run the same command with `--apply` to insert missing shipments in one transaction per register. A repeat with `--missing-only` preserves employee edits and confirmations. Reference collisions block the register. App-created shipments and previously copied records absent from the source remain available. The original reconciliation mode (without `--missing-only`) updates eligible previously copied imports and can replace employee edits.

### Stock categories and monthly estimates

Open **Stocuri → Categorii** and select a vendor group and category. Actual sales count the current line quantities on orders whose latest known eMAG status is **Finalizată** (4). A subsequent cancellation or reversal removes the order from its original sales month. A product's PNK identifies its sales across the selected group's eMAG accounts.

The category worksheet supplies market volumes, stock counts, imports, withdrawals and corrections. At the start of the month, the forecast scales the preceding month's units by the change in monthly market volume. Known month-to-date sales set a lower bound. If the preceding demand or the market ratio is unavailable, the full-month estimate stays blank. After the configured waiting period the report projects month-to-date sales using the elapsed days adjusted for reporting delay. Future months follow the market ratios. The worksheet's manual sales plans appear for comparison.

The monthly overview shows each product across the selected month and the next six. The legend marks incoming shipments in green. Red indicates a zero or negative closing balance. Yellow indicates a positive closing balance covering at most 30 days at that product’s sales rate for the month. Coverage uses the sales quantity used in the stock calculation divided by the calendar days in the month. A missing balance or missing or zero sales rate cannot establish low-stock coverage. In the product’s month cell, employees can change the total incoming units planned for the current or a future month. This replaces the category worksheet’s quantity for that product and month. Enter zero to plan no arrival or restore the worksheet amount to discard the override. Changes recalculate the closing balance and carry into subsequent months until the next physical inventory.

Employees can reconcile the current month or an earlier month using a signed stock correction for the product. For example, if the existing correction is −2 and three more damaged units must be removed, enter −5. The saved total replaces the worksheet offset. Zero explicitly cancels the correction, and restoring the worksheet amount reinstates the source value. The corrected balance carries forward until the next physical inventory. Enter only movements that have not already been counted in withdrawals.

Employees can enter a verified finalized-sales count for a past or current month. An entry for the current month records the count to date. Later changes to finalized order quantities adjust that count. The eMAG total remains visible separately. Employees can enter a physical closing stock starting on the last day of the month. That count becomes the next month's opening stock. Clearing an entry restores the automatic calculation.

After applying database migration 61, import a saved JSON snapshot for each group's workbook. Keep the private snapshots outside the repository. The envelope contains the vendor `group`, the original Google `spreadsheetId` and an array of `categories`. Each category supplies its numeric Google `sheetId`, original `title`, tab `position` and `source`. Use calendar months in `YYYY-MM` format, JSON numbers for quantities and the worksheet's signs for movements. For example:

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

To refresh a snapshot, give the service account Viewer access to the exact group workbook and run:

```sh
mvn compile exec:java -Dexec.mainClass=ro.sellfluence.app.ExportStockCategoriesFromSheets \
    "-Dexec.args=--group=S --output='/private/path/S-categories.json'"
```

Use the corresponding group letter and a separate output file for each workbook. The exporter reads the numbered tabs from `S. Stocuri`, `K. Stocuri` or `Z. Stocuri` and the forecast parameters from `Setari`. It captures effective market and movement values, literal numeric sales entries for comparison, and opening inventories recorded on the first of a month in `Stoc la data`. A named category may have zero products. The output file is replaced atomically once the complete workbook passes the importer's validation.

Preview the category counts against the configured database:

```sh
mvn compile exec:java -Dexec.mainClass=ro.sellfluence.app.ImportStockCategoriesFromSnapshot \
    "-Dexec.args=--db=emagLocal --snapshot='/private/path/S-categories.json' --dry-run"
```

Run the same command with `--apply` to commit that workbook. Repeated imports compare tab metadata and source JSON, updating only changed categories. An absent tab stays in the database. Employee observations are stored separately and survive a reimport. A sheet ID that already belongs to a different source workbook in the same group blocks the transaction.

### Ads, offers, and reviews database tests

The PostgreSQL migration and storage tests require `ADS_TEST_DB_URL` pointing to a disposable PostgreSQL database,
with optional `ADS_TEST_DB_USER` and `ADS_TEST_DB_PASSWORD`. They create and remove isolated schemas and run with
`mvn test`; without the URL, these integration tests are skipped. They do not use the application's configured databases.
Run the Ads browser-script tests with `node --test src/test/js/ads-*.test.mjs`.
Run the Tasks UI tests with `node --test src/test/js/tasks-*.test.mjs`.

# eMAG Mirror to DB

[PostgreSQL](https://www.postgresql.org/) is used as the database system the eMAG mirror DB.
The most important commands for setup, backup, etc. are listed below.
For further information see the [PostgreSQL documentation](https://www.postgresql.org/docs/current/index.html).

## Database setup

These instructions work for the development environment of claudio. Maybe they need to be modified for other environments.

```
psql -X -c "CREATE DATABASE emag WITH OWNER = $(id -nu) TEMPLATE template0"
psql -1 -X -c "CREATE ROLE emag WITH LOGIN PASSWORD 'password'; GRANT SELECT,INSERT,UPDATE,DELETE ON ALL TABLES IN SCHEMA public TO emag"
```

Substitute *password* with the real password.

The `-X` aka `--no-psqlrc` option tells psql to not read any start-up files like `~/.psqlrc`.
It makes sense to add this option if you do not know what is in your start-up file and prefer to run the command in a reproducible way.
You better omit this option if you know that your startup-file contains special configurations that you need.

The `-c` aka `--command=` option is used to execute a single command.

The `-1` aka `--single-transaction` option is used to execute all the commands in single transaction mode.

Then add the following line to $HOME/Secrets/dbpass.txt again putting the password instead of the word *password*.

```
emag    jdbc:postgresql://127.0.0.1:5432/emag       emag        password
```

Make sure each field is separated by a single TAB character.

### Backup and restore

The following instructions use the command line tools.

If you prefer to use pgAdmin to back up and restore your database, read the
[Backup/Restore](https://www.pgadmin.org/docs/pgadmin4/latest/backup_and_restore.html)
chapter in its documentation.

#### Backup

Create a backup of the database using the command (will contain date and hour in name)

<details>
<summary>MacOS/Linux</summary>
<pre>
pg_dump -Fc -f db_emag_$(date +%Y-%m-%dT%H).dump emag
</pre>
</details>

<details>
<summary>Windows cmd.exe</summary>
<pre>
set FILENAME=db_emag_%date%_%time%.dump
:: Remove colons from time for safe filename (requires a bit more logic)
set FILENAME=%FILENAME::=%
pg_dump -Fc -f "%FILENAME%" emag
</pre>
</details>

<details>
<summary>Windows Powershell</summary>
<pre>
$timestamp = Get-Date -Format "yyyy-MM-ddTHH"
pg_dump -Fc -f "db_emag_$timestamp.dump" emag
</pre>
</details>

#### Restore into the existing database

Restore from a specific backup using the command (substituting date and time for your latest backup)
```
pg_restore -d emag -1 -C -c --if-exists db_emag_2025-05-15T16.dump
```

The `-1` aka `--single-transaction` option is used to restore the database in single transaction mode.

The `-C` aka `--create` option is used to create the database if it does not exist.

The `-c` aka `--clean` option is used to drop all the objects before restoring them.

The `--if-exists` option avoids errors when an object to be DROPed does not exist.

Combining -C and -c has the effect of dropping and recreating the database.

#### Restore into a new database

Before the very first time you need to create the user that will own the new database.
```
pw=$(grep emag_test $HOME/Secrets/dbpass.txt | cut -f 4)
psql -d emag_test -1 -X -c "CREATE ROLE emag_test WITH LOGIN PASSWORD '$pw';"
```

This needs to be done only once. Then you can create the database and restore the backup into it.

```
psql -c "CREATE DATABASE emag_test WITH OWNER = emag_test TEMPLATE template0"
pg_restore -d emag_test -1 -c -O --if-exists --role=emag_test db_emag_2025-05-15T16.dump
```

Once the test database is not needed any more, drop it:
```
psql -c "DROP DATABASE emag_test"
```
#### Transfer from a remote database to a local (test) database

```
pwremote=$(grep emagOprita $HOME/Secrets/dbpass.txt | cut -f 4)
pwlocal=$(grep emag_test $HOME/Secrets/dbpass.txt | cut -f 4)
dumpfile=/tmp/db_remote_$(date +%Y-%m-%dT%H).dump
PGPASSWORD=$pwremote pgdump -v -Fc -h 86.124.84.214 -U emag -d emag -f "$dumpfile"
PGPASSWORD=$pwlocale pg_restore -v -d emag_test -1 -c -O --if-exists --role=emag_test "$dumpfile"
```

#### Inspect the dump file

The restore command can also be used to get a human-readable version of the dump file using this command:
```
pg_restore -f - db_emag_2025-05-15T16.dump | less
```

To see only the DDL commands, add the options `-s` aka `--schema-only`.

### Drop all tables for testing

To quickly drop all tables for testing, execute this:

```
psql -t -d emag -c "SELECT 'DROP TABLE IF EXISTS ' || tablename || ' CASCADE;' FROM pg_tables WHERE schemaname = 'public';" | psql -d emag
```
for the remote database use

```
psql -t -h 86.124.84.214 -U emag -d emag -c "SELECT 'DROP TABLE IF EXISTS ' || tablename || ' CASCADE;' FROM pg_tables WHERE schemaname = 'public';" | psql -h 86.124.84.214 -U emag -d emag
```
### Some useful SQL statements

To see if there are missing dates, this SQL statement can be used:

```
WITH ranked_orders AS (
    SELECT 
        emag_login, 
        order_start, 
        order_end, 
        LEAD(order_start) OVER (PARTITION BY emag_login ORDER BY order_start) AS next_order_start
    FROM emag_fetch_log
)
SELECT 
    emag_login, 
    order_end AS gap_start, 
    next_order_start AS gap_end
FROM 
    ranked_orders
WHERE 
    order_end < next_order_start;
```

What the LEAD... does:

The LEAD function in SQL is a window function that allows you to access data from subsequent rows in your result set. It can be particularly useful for comparing values in a sequence, like detecting gaps in time ranges.
Here's a breakdown of the part "LEAD(order_start) OVER (PARTITION BY emag_login ORDER BY order_start) AS next_order_start":

- LEAD(order_start): This part of the function tells SQL to look at the order_start value in the next row. Essentially, it retrieves the order_start value of the subsequent record.
- OVER (PARTITION BY emag_login ORDER BY order_start): This clause is critical because it defines how the LEAD function should be applied:
  - PARTITION BY emag_login: This partitions the data by emag_login, meaning the function is applied separately to each emag_login group. It ensures that comparisons are only made within the same emag_login.
  - ORDER BY order_start: Within each partition, the data is ordered by order_start. This ordering is necessary for the LEAD function to correctly identify the next order_start for comparison.
- AS next_order_start: This gives the result of the LEAD function a name, next_order_start, which you can then reference in your main query.

Putting it all together, the LEAD(order_start) OVER (PARTITION BY emag_login ORDER BY order_start) AS next_order_start part of the query calculates the order_start value for the next row in the same emag_login group. This calculated value is then used to detect if there are any gaps in the order_start and order_end times for each emag_login.

## Certificates

The server can load a production Let's Encrypt `PKCS#12`/PFX file or fall back to a local development certificate.

For Debian setup, certificates and cutover, see the [SiteBunker deployment guide](doc/SiteBunkerDeployment.md).

Windows production defaults:

- Host name: `server.sellfusion.ro`
- Public URL: `https://server.sellfusion.ro`
- Public router forwarding: `443 -> Windows machine port 8443`
- Required for automatic Let's Encrypt renewal: `80 -> Windows machine port 8080`

The Windows scripts use win-acme for ACME account handling, certificate issuance, and scheduled renewal. A dedicated listener started by the Java server serves only HTTP-01 challenge files from `ACME_CHALLENGE_WEBROOT` and by loading the generated PFX configured through `TLS_KEYSTORE_PATH` and `TLS_KEYSTORE_PASSWORD_FILE`.

### Installing win-acme (`wacs.exe`)

1. Open https://www.win-acme.com/ on the Windows server.
2. Download the latest recommended `win-acme.v2.x.x.x.x64.trimmed.zip` release. Use the `x86` ZIP only for 32-bit Windows. Use the larger/pluggable ZIP only if you need extra validation plugins.
3. Create a permanent install directory:

```powershell
New-Item -ItemType Directory -Force -Path "C:\Program Files\win-acme"
```

4. Extract the ZIP contents into `C:\Program Files\win-acme`. After extraction, this file should exist:

```powershell
C:\Program Files\win-acme\wacs.exe
```

5. Verify the executable from an Administrator PowerShell:

```powershell
& "C:\Program Files\win-acme\wacs.exe" --version
```

The setup script automatically looks for `wacs.exe` in `PATH`, `C:\Program Files\win-acme`, and `C:\ProgramData\win-acme`. If you install it somewhere else, set `$WinAcmeExecutable` in `scripts/setup-scheduled-task.ps1` to the full path of `wacs.exe`.

### Windows production with Let's Encrypt

1. Make sure DNS for `server.sellfusion.ro` points to `86.124.84.214`.
2. Configure the router:
   - public TCP `443` to the Windows machine TCP `8443`
   - public TCP `80` to the Windows machine TCP `8080`
3. Install win-acme (`wacs.exe`) on the Windows machine.
4. Edit `scripts/setup-scheduled-task.ps1` and set:
   - `$LetsEncryptEmail`
   - `$WinAcmeExecutable`, only if `wacs.exe` is not on `PATH` or in one of the common install locations
5. Run PowerShell as Administrator and execute `scripts/setup-scheduled-task.ps1`.

The application requires an existing TLS keystore to start. For a first installation, provision a temporary PKCS#12 certificate at the configured certificate path and its matching password file, then set `$ForceLetsEncryptSetup = $true`. The setup script starts the Java scheduled task, waits for `https://localhost:8443/health`, then asks win-acme to create `C:\Users\Oprita\Desktop\JavaServer\certs\server.sellfusion.ro.pfx`. win-acme also creates its own renewal task and runs `scripts/restart-java-task.ps1` after successful issuance or renewal so Jetty reloads the new PFX on process restart.

The scheduled task runs `C:\Users\Oprita\Desktop\JavaServer\app\scripts\run-java-app.ps1`, in the checkout that it updates. Restart the task after changing that script, so PowerShell loads its new contents.

Tasks registered by an older setup script may still run the separate `Desktop\supplierDB` copy. After the `JavaServer\app` checkout has the updated runner, change the existing task action once from an Administrator PowerShell session:

```powershell
$ErrorActionPreference = 'Stop'
$taskName = 'Java Web App'
$workDirectory = 'C:\Users\Oprita\Desktop\JavaServer'
$scriptPath = Join-Path $workDirectory 'app\scripts\run-java-app.ps1'
if (-not (Test-Path -LiteralPath $scriptPath -PathType Leaf)) { throw "Missing script: $scriptPath" }
if (-not (Select-String -LiteralPath $scriptPath -SimpleMatch 'Compiling Java application via Maven.' -Quiet)) { throw "Script is still old: $scriptPath" }
$task = Get-ScheduledTask -TaskName $taskName
if (@($task.Actions).Count -ne 1) { throw 'Expected exactly one task action.' }
$taskArguments = '-NoProfile -ExecutionPolicy Bypass -File "{0}"' -f $scriptPath
$action = New-ScheduledTaskAction -Execute 'powershell.exe' -Argument $taskArguments -WorkingDirectory $workDirectory
Set-ScheduledTask -TaskName $taskName -Action $action | Out-Null
Stop-ScheduledTask -TaskName $taskName -ErrorAction SilentlyContinue
Start-ScheduledTask -TaskName $taskName
(Get-ScheduledTask -TaskName $taskName).Actions | Format-List Execute,Arguments,WorkingDirectory
```

If the supervisor fails before it can pull an update, stop the task, run `git -C 'C:\Users\Oprita\Desktop\JavaServer\app' pull --ff-only` in Administrator PowerShell, and start the task after the pull succeeds. A running PowerShell process continues using the script version it loaded at startup.

If public port `80` cannot be forwarded, this HTTP-01 setup will not work. Use a DNS-01 win-acme plugin for your DNS provider instead, or use a TLS-ALPN-01 setup that can temporarily answer public port `443`.

### Local development certificate

Use these commands to generate a local certificate for `localhost` and convert it to a password-protected `PKCS#12` file (`.p12`) usable by Jetty.

### macOS

```
brew install mkcert nss
mkcert -install
mkdir -p ~/Secrets/Certs
cd ~/Secrets/Certs
mkcert localhost
openssl rand -base64 -out localhost.pw 24
openssl pkcs12 -export -in localhost.pem -inkey localhost-key.pem -out localhost.p12 -name jetty -passout file:localhost.pw
```

What each command does:

- `brew install mkcert nss`: Installs `mkcert` and NSS tools.
- `mkcert -install`: Creates and trusts a local development Certificate Authority (CA) on your machine.
- `mkdir -p ~/Secrets/Certs`: Creates a folder to store the generated certificate files.
- `cd ~/Secrets/Certs`: Moves into that folder so all generated files are written there.
- `mkcert localhost`: Generates `localhost.pem` (certificate) and `localhost-key.pem` (private key).
- `openssl rand -base64 24 -out localhost.pw`: Creates a random password and saves it in `localhost.pw` directly from OpenSSL output.
- `openssl pkcs12 ...`: Bundles certificate and key into `localhost.p12` using alias `jetty`, protected by the password from `localhost.pw`.

### Windows 11 (PowerShell)

```powershell
winget install -e --id FiloSottile.mkcert
winget install -e --id ShiningLight.OpenSSL.Light
mkcert -install
New-Item -ItemType Directory -Force -Path "$env:USERPROFILE\Secrets\Certs"
Set-Location "$env:USERPROFILE\Secrets\Certs"
mkcert localhost
openssl rand -base64 24 -out localhost.pw
openssl pkcs12 -export -in localhost.pem -inkey localhost-key.pem -out localhost.p12 -name jetty -passout file:localhost.pw
```

What each command does:

- `winget install -e --id FiloSottile.mkcert`: Installs `mkcert`.
- `winget install -e --id ShiningLight.OpenSSL.Light`: Installs `openssl` command-line tools.
- `mkcert -install`: Creates and trusts a local development Certificate Authority (CA) in Windows.
- `New-Item -ItemType Directory -Force -Path "$env:USERPROFILE\Secrets\Certs"`: Creates the target folder for certificates (or keeps it if it already exists).
- `Set-Location "$env:USERPROFILE\Secrets\Certs"`: Changes to the certificates folder.
- `mkcert localhost`: Generates `localhost.pem` (certificate) and `localhost-key.pem` (private key).
- `openssl rand -base64 -out localhost.pw 24`: Creates a random password and saves it in `localhost.pw` directly from OpenSSL output (ASCII text, UTF-8 compatible, no PowerShell UTF-16 redirection issues).
- `openssl pkcs12 ...`: Exports `localhost.pem` + `localhost-key.pem` to `localhost.p12` with alias `jetty`, protected by the password from `localhost.pw`.

If `openssl` is not found right after installation, close and reopen the PowerShell window so `PATH` is refreshed.
On Windows PowerShell, avoid `>` redirection for password files because it may write UTF-16LE; `openssl ... -out` avoids this.
