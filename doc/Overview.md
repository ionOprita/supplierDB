# SupplierDB

SupplierDB brings eMAG orders, offers, Ads and reviews into PostgreSQL. The web app uses these records for reporting, inventory and employee workflows. Background tasks exchange selected data with Google Sheets.

## Guides

| What you need | Guide |
| --- | --- |
| Receive an import, track a shipment or forecast stock | [Stocuri](stocuri.md) |
| Look up a Profit Calculator field, input or override | [Profit Calculator formulas](ProfitCalculator.md) · [Open decisions](TASK_NOTES.md) |
| Understand units, net sales, advertising, visits or ratings | [Product Performance](ProductPerformance.md) · [Import historical observations](ProductPerformanceHistory.md) |
| Reconcile gross sales or returns | [GMV Dashboard](GMVDashboard.md) · [Rolling Return Rate](RollingReturnRate.md) |
| Check a background job or missing daily snapshot | [Task history and coverage](TaskHistory.md) |
| Compare the sources of eMAG offer data | [Offer fields](OffersCompare.md) · [Marketplace API snapshots](ProductOfferAPI.md) · [Dashboard API](EmagDashboardAPI.md) |
| Deploy from IntelliJ, refresh a local database or operate the VPS | [SiteBunker deployment](SiteBunkerDeployment.md) · [Windows-to-VPS migration and rollback](ServerMigration.md) |

## Run locally

1. Open `pom.xml` with Maven and JDK 25. Configure a local PostgreSQL database owned by the application role. To copy an existing dataset, use the `RefreshLocalDB` instructions in the [SiteBunker guide](SiteBunkerDeployment.md).
2. In `~/Secrets/dbpass.txt`, add an entry with four **tab-separated** fields: alias, JDBC URL, username and password. The default alias is `emagLocal`. Use development credentials for eMAG and Google Sheets jobs.
3. For local HTTPS, create a trusted `localhost` certificate. Run `mkcert -install` once, then run the following in `~/Secrets/Certs` with `mkcert` and OpenSSL installed. The server reads `localhost.p12` and its matching `localhost.pw`.

```sh
mkcert localhost
openssl rand -base64 -out localhost.pw 24
openssl pkcs12 -export -in localhost.pem -inkey localhost-key.pem -out localhost.p12 -name jetty -passout file:localhost.pw
```

4. Run the IntelliJ **Server** configuration from the project root and open `https://localhost:8443`. For browser-backed collectors, install Chromium under the account that runs the server.

```sh
mvn compile exec:java -Dexec.mainClass=com.microsoft.playwright.CLI -Dexec.args="install chromium"
```

## Tests

| Suite | Command or prerequisite |
| --- | --- |
| Java | `mvn test`. PostgreSQL cases use a disposable `ADS_TEST_DB_URL`, with optional `ADS_TEST_DB_USER` and `ADS_TEST_DB_PASSWORD`. Cases without their fixtures are skipped. |
| Database refresh | Supply two separate loopback databases with `refresh_test` in their names via `REFRESH_TEST_SOURCE_URL` and `REFRESH_TEST_TARGET_URL`. Set `REFRESH_TEST_PG_BIN` to the PostgreSQL utilities directory and supply `REFRESH_TEST_DB_USER` and `REFRESH_TEST_DB_PASSWORD` as needed. The tests recreate the fixture schemas. |
| Browser | With Playwright Chromium installed, run `mvn -DstockImports.browser=true -DstockCategories.browser=true -Dproducts.browser=true test`. |
| JavaScript | `node --test src/test/js/*.test.mjs` |
| Python | In a virtual environment with `src/main/python/alibaba-bot/requirements.txt` installed, run `python -m unittest discover -s src/main/python/alibaba-bot`. |
| Offline deployment | `bash scripts/test-deploy-to-vps.sh` exercises deployment against temporary Git repositories. |

## Inspect offers through the direct eMAG API

The [scheduled API collector](ProductOfferAPI.md) saves daily offers and original response pages in PostgreSQL. The following standalone inspector works independently of those tables.

Use an account with API access and an eMAG-allowlisted IP. This read-only command archives all pages in `/tmp/product-offers.json` and prints decoded records. Use `--output=<path>` for a separate capture. The direct API returns the seller's submitted content and VAT-exclusive `sale_price`. [Offer field comparison](OffersCompare.md)

```sh
mvn compile exec:java -Dexec.mainClass=ro.sellfluence.test.FetchProductOffer -Dexec.args="--account=sellfusion"
```

For product performance ratings, [inspect campaign and catalog hotness](OffersCompare.md#product-hotness-and-visits) with `FetchProductHotness`.

## Explore campaign APIs

`FetchCampaigns` reads the campaign catalog, samples the first 50 eligible offers per campaign, and probes category, badge-timeline and Smart Deals data. Each run writes raw responses and an `index.json` with errors and pagination status to a new directory under `/tmp`. A missing PNK in the sample leaves eligibility unknown. The category selector and Smart Deals product-ID mapping are exploratory.

```sh
mvn compile exec:java -Dexec.mainClass=ro.sellfluence.test.FetchCampaigns -Dexec.args="--account=sellfusion --pnk=DDHSVQMBM"
```

## Backup

Create a PostgreSQL custom-format dump using a role with read access to all application tables, including users and passkeys. Check the command's exit status and inspect the archive with `pg_restore --list`. For a production cutover, follow the write freeze, two-pass restore and verification in [Server migration](ServerMigration.md).

```sh
# macOS or Linux
dump="db_emag_$(date +%Y-%m-%dT%H%M).dump"
pg_dump -Fc -f "$dump" emag && pg_restore --list "$dump"
```

```powershell
# Windows PowerShell
$dump = "db_emag_$(Get-Date -Format yyyy-MM-ddTHHmm).dump"
pg_dump -Fc -f $dump emag
if ($LASTEXITCODE -eq 0) { pg_restore --list $dump }
```

## Windows production with Let's Encrypt

On the Windows host, forward public TCP 80 to 8080 and 443 to 8443. Install win-acme and set `$LetsEncryptEmail` in `scripts/setup-scheduled-task.ps1`. For a first installation, put a temporary PKCS#12 certificate and matching password file at the configured paths and enable `$ForceLetsEncryptSetup`. The script checks local HTTPS before issuing the first public certificate.

Run `.\scripts\setup-scheduled-task.ps1` from an Administrator PowerShell. The scheduled **Java Web App** task runs the supervisor from the `JavaServer\app` checkout. win-acme invokes the restart script after renewal so Jetty loads the new certificate. [Setup script](../scripts/setup-scheduled-task.ps1) · [Application supervisor](../scripts/run-java-app.ps1)
