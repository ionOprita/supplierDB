# Deploy SupplierDB to SiteBunker

Use this guide to prepare a VPS, restore PostgreSQL, rehearse in isolation and deploy application updates. For the one-time Windows production move, follow the [cutover and rollback runbook](ServerMigration.md).

## Install and prepare

1. Build on macOS or Linux with Bash and Python 3.9 or newer. Run `./scripts/build-deb.sh 0.0.1-1` as a regular user. Copy `target/supplierdb-server_0.0.1-1_all.deb` to the VPS and install it with `sudo apt install ./supplierdb-server_0.0.1-1_all.deb`. For upgrades choose a version higher than the installed package. A fresh install leaves the service stopped.
2. Install JDK 25 and the distribution PostgreSQL server and client. Check `pg_lsclusters` and `pg_restore --version`. The rehearsed VPS used PostgreSQL 18 on `127.0.0.1:5432`. Keep the dump off-host. The 6.62 GB source database also needed space for WAL, temporary files, Chromium and logs. Allow 2 vCPUs, 4 GB RAM and 50 GB storage as a starting point.
3. Edit the root-owned `/etc/supplierdb/supplierdb.conf`. Pin `APP_REF` to the full 40-character commit SHA. For rehearsal set `RP_ID=testserver.sellfusion.ro`, `ORIGIN=https://testserver.sellfusion.ro`, `PUBLIC_HTTPS_ORIGIN=https://testserver.sellfusion.ro` and `SUPPLIERDB_BACKGROUND_JOBS=false`.
4. Run `sudo timedatectl set-timezone Europe/Bucharest` and check clock synchronization for eMAG OTP. Run `sudo /usr/lib/supplierdb/setup-systemd-service.sh` to prepare the `supplierdb` service account, PostgreSQL owner, UTF-8 `emag` database (Romanian ICU locale), local `emagLocal` connection and TLS paths.

## Rehearse with an isolated restore

Take a full custom-format dump from Windows, including `app_user` and `webauthn_credential`. Record the source encoding, extensions, schema version and row counts. If writers are active, take the counts in a `REPEATABLE READ READ ONLY` transaction, call `SELECT pg_export_snapshot()` there and keep that transaction open while `pg_dump --snapshot=ID` runs. Verify the archive with `pg_restore --list` and compare its SHA-256 after transfer. [Database backup](Overview.md#backup)

### Stream the restore in two passes

Stop `supplierdb.service`. Start with an empty `emag` database owned by `supplierdb`. Restoring `returns_linked` before PostgreSQL had planner statistics exhausted rehearsal disk space. The following Bash procedure restores tables, indexes and view definitions first. It then runs `ANALYZE` and populates each materialized view in archive order, analyzing each result before dependents run.

Run on the machine holding the private dump. Set `vps` to a host-key-verified SSH login with noninteractive sudo as `supplierdb` and `postgres`. Set `archive` to the verified dump and use a `pg_restore` client that can read it.

```bash
(
  set -euo pipefail
  umask 077
  vps=operator@VPS_IP
  archive=emag-rehearsal.dump
  work=$(mktemp -d)
  remote_list=
  cleanup() {
    if [[ -n $remote_list ]]; then
      ssh -nT "$vps" "sudo -n -u supplierdb rm -f -- $remote_list" || true
    fi
    rm -rf -- "$work"
  }
  trap cleanup EXIT

  pg_restore --list "$archive" > "$work/archive.list"
  view_pattern='^[0-9]+;[[:space:]]+[0-9]+[[:space:]]+[0-9]+[[:space:]]+MATERIALIZED VIEW DATA[[:space:]]'
  awk -v pattern="$view_pattern" '$0 !~ pattern' "$work/archive.list" > "$work/base.list"
  awk -v pattern="$view_pattern" '$0 ~ pattern' "$work/archive.list" > "$work/views.list"

  path=$(ssh -nT "$vps" 'sudo -n -u supplierdb mktemp /tmp/supplierdb-restore.XXXXXXXXXX')
  [[ $path =~ ^/tmp/supplierdb-restore\.[[:alnum:]]{10}$ ]]
  remote_list=$path
  ssh -T "$vps" "sudo -n -u supplierdb tee '$remote_list' >/dev/null" < "$work/base.list"
  ssh -T "$vps" "sudo -n -u supplierdb env PGOPTIONS='-c max_parallel_maintenance_workers=0' \
    pg_restore --dbname=emag --use-list='$remote_list' --single-transaction --exit-on-error \
      --no-owner --no-acl --no-tablespaces" < "$archive"
  ssh -nT "$vps" 'sudo -n -u supplierdb psql -X -v ON_ERROR_STOP=1 -d emag -c ANALYZE'

  while IFS= read -r entry; do
    printf 'Populating %s\n' "$entry"
    printf '%s\n' "$entry" > "$work/view.list"
    {
      printf '%s\n' "SET temp_file_limit = '2GB';" "SET work_mem = '32MB';" \
        'SET max_parallel_workers_per_gather = 0;' 'SET max_parallel_maintenance_workers = 0;' \
        'SET ROLE supplierdb;'
      pg_restore --use-list="$work/view.list" --no-owner --no-acl --no-tablespaces \
        --file=- "$archive" || exit 1
      cat <<'SQL'
SELECT pg_catalog.format('ANALYZE %I.%I', schemaname, matviewname)
FROM pg_catalog.pg_matviews
WHERE ispopulated
\gexec
SQL
    } | ssh -T "$vps" 'sudo -n -u postgres psql -X -v ON_ERROR_STOP=1 -d emag -f -'
  done < "$work/views.list"
)
```

Monitor `df -h` during both passes. If a view hits the 2 GiB temporary-file limit, keep the service stopped and inspect free space and its plan. The base restore can be reused. Before startup, compare source counts (including users and passkeys) and `SELECT max(version) FROM version_info`. Check the query below returns each expected materialized view with `ispopulated = true`.

```sql
SELECT schemaname, matviewname, ispopulated
FROM pg_catalog.pg_matviews ORDER BY schemaname, matviewname;
```

### Serve staging over HTTPS

On a fresh VPS, run `sudo /usr/lib/supplierdb/setup-systemd-service.sh --start` with background jobs disabled before switching the Java listener ports for Nginx. Setup prepares Git, Maven and Chromium, generates a rehearsal certificate if needed, and starts Java with cached dependencies, loopback-only networking and production eMAG/Google credential paths masked. Keep these rehearsal restrictions while testing.

For the Nginx preview set `PORT=8080` and `PORT_SECURE=8443` for Java. Nginx owns public 80/443. Configure `supplierdb-test-http` to serve HTTP-01 from `/var/www/supplierdb-acme` and redirect other HTTP requests. Configure `supplierdb-preview` to verify `testserver.sellfusion.ro` on the HTTPS upstream `127.0.0.1:8443`. These host-specific sites live under `/etc/nginx/sites-available/`. The `supplierdb` Certbot hook installs the Java keystore. The `zz-supplierdb-test-nginx` hook checks the backend fingerprint before reloading Nginx.

On a previously configured preview, start `supplierdb.service` with its saved staging ports and restrictions after the restore. Once staging DNS and the HTTP-01 webroot are reachable, issue the certificate and test renewal.

```bash
sudo certbot certonly --webroot -w /var/www/supplierdb-acme \
  --cert-name testserver.sellfusion.ro -d testserver.sellfusion.ro
sudo certbot renew --cert-name testserver.sellfusion.ro --dry-run --run-deploy-hooks
sudo systemctl status certbot.timer
```

From the VPS, verify the backend with `curl --fail --resolve testserver.sellfusion.ro:8443:127.0.0.1 https://testserver.sellfusion.ro:8443/health`. From a separate client verify `curl --fail https://testserver.sellfusion.ro/health`. Both should return `ok`.

### Enroll a staging passkey

Open `https://testserver.sellfusion.ro/register.html`, register a distinct staging username, create a passkey and sign in. Confirm the username and successful pending sign-in with the tester. A staging administrator can assign `user` from **Admin → Users**.

For the first approved account, run the following in the staging database. Replace the sample username and ID with the verified pair. Use `admin` only for an approved administrator.

```sql
SELECT u.id, u.username, u.role, count(c.id) AS active_passkeys
FROM app_user u
LEFT JOIN webauthn_credential c ON c.user_id = u.id AND NOT c.is_revoked
WHERE u.username = 'stage_yourname'
GROUP BY u.id;

UPDATE app_user u
SET role = 'user'
WHERE u.id = 123 AND u.username = 'stage_yourname' AND u.role IS NULL
  AND EXISTS (
    SELECT FROM webauthn_credential c WHERE c.user_id = u.id AND NOT c.is_revoked
  )
RETURNING u.id, u.username, u.role;
```

Confirm one row changed, sign out, sign back in and open a protected report. Check Romanian sorting, representative figures and the restored reporting views. Production passkeys remain scoped to `server.sellfusion.ro`.

## Refresh a local development database from the VPS

Generate a dedicated local SSH key with `ssh-keygen -t ed25519 -f ~/.ssh/supplierdb-refresh`. If it has a passphrase, load the key into the SSH agent available to IntelliJ. Generate a dedicated random ASCII database password, store it privately and enter it at the local prompt to create its SCRAM verifier.

```bash
python3 - <<'PY'
from base64 import b64encode
from getpass import getpass
from hashlib import pbkdf2_hmac, sha256
from hmac import digest
from secrets import token_bytes

password = getpass('Dedicated refresh database password: ').encode('ascii')
salt = token_bytes(16)
iterations = 4096
salted = pbkdf2_hmac('sha256', password, salt, iterations)
stored = sha256(digest(salted, b'Client Key', 'sha256')).digest()
server = digest(salted, b'Server Key', 'sha256')
def encode(value):
    return b64encode(value).decode('ascii')
print(f'SCRAM-SHA-256${iterations}:{encode(salt)}${encode(stored)}:{encode(server)}')
PY
```

Send the public SSH key and verifier to the VPS administrator through a trusted channel. From the VPS panel console in the checkout, run `sudo ./scripts/debian/setup-refresh-access.sh < PRIVATE_INPUT`. Put the key on line 1 and verifier on line 2. Use mode `0600` and remove the input after provisioning. The SSH user `supplierdb-refresh` may forward only to `127.0.0.1:5432`. The PostgreSQL role `supplierdb_refresh` has read access for `pg_dump`, including the locks needed on authentication tables.

Configure `~/.ssh/config` with the VPS host key verified through the panel and pinned in `~/.ssh/known_hosts`. Leave port 15432 free. IntelliJ opens the forward itself.

```sshconfig
Host supplierdb-refresh
    HostName VPS_IP_OR_DNS
    User supplierdb-refresh
    IdentityFile ~/.ssh/supplierdb-refresh
    IdentitiesOnly yes
    StrictHostKeyChecking yes
```

In `~/Secrets/dbpass.txt`, keep `emagLocal` pointing to the local database owner. Add the following entry with literal tabs and substitute the dedicated refresh password.

```text
emagRefreshVps	jdbc:postgresql://127.0.0.1:15432/emag	supplierdb_refresh	REFRESH_PASSWORD
```

Stop the local Java server and disconnect clients from `emagLocal`. Run **RefreshLocalDB** in IntelliJ with PostgreSQL tools at least as new as both databases. It refreshes schema and business data, preserves local users and passkeys, saves backups and logs in `~/Backups/postgres/refresh-local`, and closes the tunnel. Restart the app and check sign-in. Without `emagRefreshVps`, the tool uses the existing `emagRemote` entry. [RefreshLocalDB](../src/main/java/ro/sellfluence/app/RefreshLocalDB.java)

## Deploy application changes from IntelliJ

Configure the OpenSSH alias `supplierdb-deploy` for the VPS administrator. Use a user-only private key, `IdentitiesOnly yes` and strict checking against the verified VPS host key. The server must accept that key and allow noninteractive sudo.

Commit the revision to deploy. Run `bash scripts/deploy-to-vps.sh --check` from the repository root to preview. Run **DeployToVps** in IntelliJ to send the Git bundle. The tool waits for idle tasks, checks the release marker and systemd service, then verifies public HTTPS. An already-deployed revision completes without a restart. GitHub publication is separate.

After the VPS health check passes, deployment trims cached Git worktrees in `/var/lib/supplierdb/releases` to 30, including the active and previous releases. It removes the oldest eligible worktrees first and skips worktrees with local changes or unexpected files. If those worktrees prevent cleanup from reaching the limit, the deploy reports a warning. The Git release refs and shared caches are kept.

For a divergent live release the tool uses the previous deployment's source revision as its merge base. A conflict or unknown baseline stops promotion. Resolve it on a branch based on the displayed live commit. If a deployment fails after the marker advances, inspect the service and database before attempting recovery. A newly started version may already have migrated data. [Deployment script](../scripts/deploy-to-vps.sh)

### Enable PostgreSQL usage collection

Before deploying the release with **System → Usage**, build and install a newer `supplierdb-server` Debian package on the VPS using the installation steps above. This installs the PostgreSQL usage socket and its helper. `supplierdb.service` starts the socket, which invokes the helper as `postgres` when the hourly local task requests a sample.

On staging, verify the socket with `sudo systemctl is-active supplierdb-postgresql-usage.socket`. Then connect as the application account and check that both readings are present. The first is proportional resident RAM in bytes and the second is allocated directory bytes. A `-` indicates an unavailable reading. Check `sudo journalctl -u 'supplierdb-postgresql-usage@*.service'` for probe errors.

```bash
sudo -u supplierdb python3 - <<'PY'
import socket

with socket.socket(socket.AF_UNIX) as connection:
    connection.settimeout(60)
    connection.connect('/run/supplierdb-postgresql-usage.sock')
    with connection.makefile() as response:
        print(response.readline().strip())
PY
```

After the app deploy, run **Collect system usage** from **System → Tasks** if the first scheduled sample has yet to run. Compare the latest values on **System → Usage** with `top`, `df -B1 /`, and `sudo -u postgres du -s -B1 -- /var/lib/postgresql`. The Java reading corresponds to the JVM's `Pss` in `/proc/<pid>/smaps_rollup`. The PostgreSQL reading sums that field across the `postgres` processes. The kernel reports those fields in KiB. Confirm another hourly sample appears and both samples remain visible after a restart.

## Operating checks

- Restart a pinned release with `sudo /usr/lib/supplierdb/restart-java-service.sh`. An empty `APP_REF` selects fast-forward updates from `origin/master` and may start the last cached build if preparation fails. The launcher rejects older or divergent revisions after startup. A package upgrade can restart an active service.
- Read `sudo journalctl -u supplierdb.service -n 100 --no-pager`, `/var/log/supplierdb` and `/var/lib/supplierdb/tmp/EmagDBLogs` for startup and application failures. Keep a verified database backup off-host and test restoration.
- Check `df -h` and `du -sh /var/lib/supplierdb/{releases,.m2,AdsJSON} /var/cache/supplierdb/browsers /var/log/supplierdb`. Before reclaiming a release, stop the service and list `sudo -u supplierdb git -C /var/lib/supplierdb/app worktree list`. Retain the configured pin, `/var/lib/supplierdb/releases/.last-started`, recovery releases and their cached Maven/Chromium dependencies. In an obsolete worktree inspect `git status --short --ignored --untracked-files=all` and preserve operator files. Remove its `AdsJSON` symlink only after checking that it points to `/var/lib/supplierdb/AdsJSON`, then run `sudo -u supplierdb git -C /var/lib/supplierdb/app worktree remove RELEASE_PATH`.
