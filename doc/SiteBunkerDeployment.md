# Deploy SupplierDB to SiteBunker

The SiteBunker VPS runs Ubuntu 26.04 with 1 vCPU, 2 GB RAM and 20 GB of storage. The Windows PostgreSQL 17.4 source database was measured at 6.62 GB. The November 26 full backup yielded 835,016 order records, 197 products, eight vendors and three populated reporting views on the VPS, with 8.8 GiB of disk free. It included production users and passkey records. The isolated VPS passed a synthetic passkey sign-in, a dashboard check, an admin restart and a reboot with this dataset.

For production, allow 2 vCPUs, 4 GB RAM and 50 GB storage as a starting point. Peak usage during overlapping live imports still needs measuring. Keep the full dump off the VPS, use one restored database at a time and leave space for PostgreSQL WAL, temporary files, Chromium and logs.

## Install and prepare

1. Build the package with `./scripts/build-deb.sh 0.0.1-1`. Copy `target/supplierdb-server_0.0.1-1_all.deb` to the VPS and install it there with `sudo apt install ./supplierdb-server_0.0.1-1_all.deb`. The package installs the systemd unit and deployment scripts. Initial configuration and startup are explicit.
2. Use the distribution defaults for `postgresql` and `postgresql-client`. The VPS has PostgreSQL 18. Check `pg_lsclusters` and `pg_restore --version` to confirm the active cluster on `127.0.0.1:5432` and the installed client. The package also requires OpenJDK or Temurin 25 from the configured APT repositories.
3. In `/etc/supplierdb/supplierdb.conf`, set `APP_REF` to the full SHA identified in the Windows `JavaServer/app` checkout. Confirm the exact running revision in the cutover window. For staging, set `RP_ID=testserver.sellfusion.ro`, `ORIGIN=https://testserver.sellfusion.ro`, `PUBLIC_HTTPS_ORIGIN=https://testserver.sellfusion.ro` and `SUPPLIERDB_BACKGROUND_JOBS=false`. Keep the config root-owned and writable only by root. Windows continues to use `server.sellfusion.ro`.
4. Run `sudo timedatectl set-timezone Europe/Bucharest` and check clock synchronization for eMAG OTP. Run `sudo /usr/lib/supplierdb/setup-systemd-service.sh` to create the `supplierdb` service account, local DB role, `emagLocal` connection and TLS paths. Setup creates a fresh UTF-8 `emag` database with the Romanian `ro-RO` ICU locale and Bucharest timezone. Windows uses `Romanian_Romania.1252`. The VPS app runs Java with the Bucharest timezone and headed Chromium under Xvfb.

## Rehearse with an isolated restore

1. Create a full custom-format rehearsal dump using `pg_dump -Fc --dbname=emag --file=emag-rehearsal.dump` against Windows production with its installed tools. Include the production users and passkey records. Record the source database encoding, extensions, schema version and counts for the tables being copied. For counts while the old app is still writing, run the counts and `SELECT pg_export_snapshot()` in a `REPEATABLE READ READ ONLY` transaction. Pass its ID to `pg_dump --snapshot=ID` and keep the transaction open until the dump finishes. Verify the archive with `pg_restore --list` and compare its SHA-256 after copying it to the off-host backup location.
2. Use [the streamed restore below](#stream-the-restore-in-two-passes) with the VPS service stopped and a freshly prepared `emag` database. Compare table counts, including `app_user` and `webauthn_credential`, and `SELECT max(version) FROM version_info` before starting the app. Check Romanian sorting, representative reports and materialized views after the restore. [`RefreshLocalDB`](../src/main/java/ro/sellfluence/app/RefreshLocalDB.java) is the development-database refresh tool.
3. On a fresh host, run `sudo /usr/lib/supplierdb/setup-systemd-service.sh --start` with `SUPPLIERDB_BACKGROUND_JOBS=false` before switching the Java listener ports for Nginx. Setup prepares Git, Maven and Chromium online, then starts the service with cached dependencies, loopback-only networking and the production eMAG and Google credential paths masked. On the configured staging VPS, keep the staging settings below and start `supplierdb.service` after restoring the database. Windows can keep serving production throughout rehearsal.

### Stream the restore in two passes

The first restore filled the VPS disk with PostgreSQL temporary files while populating `returns_linked` before the planner had statistics. Delay only `MATERIALIZED VIEW DATA` entries. Restore the table data, indexes and view definitions first, analyze the database, and populate each materialized view in the archive's order. After each refresh, analyze the populated views so dependent refreshes see their statistics.

Run this in Bash on the machine holding the verified dump. Use a `pg_restore` client that can read the archive. Set `vps` to your SSH login and use the rehearsal or final archive as appropriate. Verify the SSH host key. The SSH account needs noninteractive sudo for the indicated operations as `supplierdb` and `postgres`. The archive and the temporary local lists can contain production information. Keep the archive private and retain it intact off-host. The VPS receives the archive over SSH and stores only a small temporary list outside PostgreSQL.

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

The refresh sessions run one at a time, and their 2 GiB temporary-file limit applies only to these connections. Watch VPS disk space during both passes. Confirm every expected materialized view has `ispopulated = true` in `pg_catalog.pg_matviews` before starting the app. If a refresh hits the limit, keep the service stopped and check disk space and query plans. Increase storage before raising the limit if free space is tight. The completed base restore is still available for another refresh attempt.

### Serve staging over HTTPS

Use `https://testserver.sellfusion.ro/` in a normal browser once its DNS points to the VPS and its Let's Encrypt certificate is installed. Production remains at `https://server.sellfusion.ro/` on Windows. The staging site has its own relying party and passkeys.

- Nginx owns public ports `80` and `443`. The `supplierdb-test-http` site serves HTTP-01 validation from `/var/www/supplierdb-acme` and redirects other requests to HTTPS. The `supplierdb-preview` site uses the Let's Encrypt certificate for `testserver.sellfusion.ro` and verifies that hostname on its HTTPS connection to `127.0.0.1:8443`. These VPS-specific sites live under `/etc/nginx/sites-available/`.
- `/etc/supplierdb/supplierdb.conf` sets `PORT=8080` and `PORT_SECURE=8443` for Java. Keep the rehearsal drop-in in place with `SUPPLIERDB_BACKGROUND_JOBS=false`, loopback-only Java access and integration credentials masked. The browser reaches Java through Nginx. PostgreSQL remains local.
- To provision the staging certificate, verify the staging hostname resolves to the VPS and public port `80` serves the webroot. With Certbot and the VPS deploy hooks configured, run the scoped issuance and renewal checks below. The `supplierdb` deploy hook installs the renewed Java keystore. The `zz-supplierdb-test-nginx` hook verifies the renewed certificate fingerprint on the Java backend before validating the Nginx configuration and reloading Nginx.

```bash
sudo certbot certonly --webroot -w /var/www/supplierdb-acme \
  --cert-name testserver.sellfusion.ro -d testserver.sellfusion.ro
sudo certbot renew --cert-name testserver.sellfusion.ro --dry-run --run-deploy-hooks
sudo systemctl status certbot.timer
```

After issuance, verify public HTTPS from a client and the HTTPS backend from the VPS. Both health checks should return `ok`.

```bash
curl --fail https://testserver.sellfusion.ro/health
curl --fail --resolve testserver.sellfusion.ro:8443:127.0.0.1 \
  https://testserver.sellfusion.ro:8443/health
```

### Enroll a staging passkey

1. Open `https://testserver.sellfusion.ro/register.html`. Register a new staging username such as `stage_yourname` that is distinct from all restored usernames, then create a staging passkey. Sign in at the staging hostname and verify that the account is waiting for activation.
2. Confirm the exact username and successful sign-in with the intended tester before granting a role. A staging administrator can grant `user` from **Admin → Users**. Grant `admin` only for an approved staging administrator.
3. For the first approved staging account, use the VPS database console if there is no staging administrator. Inspect the row and its active passkey, then update the confirmed ID and username. Use `user` in the update for reports or `admin` only to bootstrap an approved staging administrator.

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

Substitute the confirmed ID for `123` and check that exactly one row changed. Sign out and back in to pick up the role, then open a protected report. The production passkeys remain scoped to `server.sellfusion.ro`.

## Cut over

Use the scheduled cutover window to retire staging on this VPS or move it to a separate instance with its own database, certificate and ports. For the packaged direct-Jetty production setup, free public ports `80` and `443` before starting live Java. Disable the two staging Nginx sites and `/etc/letsencrypt/renewal-hooks/deploy/zz-supplierdb-test-nginx`. If Nginx serves only staging, stop and disable it. Remove `PORT=8080` and `PORT_SECURE=8443` from `/etc/supplierdb/supplierdb.conf` to use the packaged defaults. Verify the ports are free. Keep the production hostname on Windows until the planned DNS switch.

1. Add the VPS's public outbound IP to the eMAG API allowlist before running integrations there. Keep the Windows IP on the allowlist through the rollback window. Keep TCP 80 and 443 available for the website and certificate renewal, and PostgreSQL accessible locally. Check DNS A and any AAAA records so every published address will reach the VPS at cutover.
2. Stop the Windows app and any other writers, including the Windows scheduled restart path, and keep its database available for rollback. Gather fresh source counts with writes stopped, including counts for the production users and passkeys. Take a new full custom-format dump with the authentication tables, verify it and keep it off-host. Stop the VPS rehearsal service. After confirming its rehearsal database is expendable, reclaim its space on the **VPS** with `sudo -u postgres dropdb emag`. Recreate the empty database with `sudo /usr/lib/supplierdb/setup-systemd-service.sh`, use [the same two-pass restore](#stream-the-restore-in-two-passes) with the final archive, then compare counts and schema version again.
3. Set `RP_ID=server.sellfusion.ro`, `ORIGIN=https://server.sellfusion.ro` and `PUBLIC_HTTPS_ORIGIN=https://server.sellfusion.ro`. Set `CERTBOT_EMAIL` for the packaged production certificate command. If `/etc/supplierdb/tls/server.p12` contains the staging certificate, move it to private staging storage before starting live Java. If using an imported production PFX to verify before switching DNS, import it only after setting the production hostname. Securely stage `userpws.txt` and `googleServiceAccount.json` under `/var/lib/supplierdb/Secrets` with owner `root:supplierdb` and mode `0640`. Keep the VPS's generated `dbpass.txt` for the local database. Set `SUPPLIERDB_BACKGROUND_JOBS=true` and run `sudo /usr/lib/supplierdb/setup-systemd-service.sh --start`. Keep the production `APP_REF` pinned through verification. Run only this instance against live integrations.
4. At the planned DNS switch, point `server.sellfusion.ro` at the VPS. Once public port `80` reaches it, run `sudo /usr/lib/supplierdb/renew-certificate.sh issue` to request the production certificate. Check `sudo certbot renew --cert-name server.sellfusion.ro --dry-run --run-deploy-hooks` and `sudo systemctl status certbot.timer`. Verify the production HTTP redirect and trusted HTTPS. Sign in with an existing production passkey, open reports, and verify successful eMAG API, Ads, Offers, Reviews and Google Sheets jobs on the Tasks page.

If you roll back before the VPS accepts writes, stop its service, restore the prior DNS and restart Windows from its preserved database. If the VPS has accepted writes, stop it and reconcile its database and any external updates with Windows before restarting Windows.

## Updates and operating checks

- `sudo /usr/lib/supplierdb/restart-java-service.sh` restarts `supplierdb.service`. With `APP_REF` set, the launcher uses that exact commit. With an empty `APP_REF`, restarts fetch `origin/master`, prepare its fast-forward revision and use the last started cached build if fetching or preparing the new one fails. Once a revision starts, it may migrate the database. The launcher rejects a later request to start an older or divergent revision. Package upgrades can restart an active unit.
- The launcher keeps prepared worktrees and browser downloads for reuse. Check `df -h` and `du -sh /var/lib/supplierdb/{releases,.m2,AdsJSON} /var/cache/supplierdb/browsers /var/log/supplierdb`. To reclaim space, stop the service and list releases with `sudo -u supplierdb git -C /var/lib/supplierdb/app worktree list`. Keep the SHA in `/var/lib/supplierdb/releases/.last-started`, the configured pin and any release you need for rehearsal or database recovery. For an obsolete worktree, inspect `git status --short --ignored --untracked-files=all` inside it. Preserve any operator files. Remove its `AdsJSON` symlink after checking that it points to `/var/lib/supplierdb/AdsJSON`, then remove the worktree with `sudo -u supplierdb git -C /var/lib/supplierdb/app worktree remove RELEASE_PATH`. Preserve the Chromium executable identified in each retained worktree's `target/.supplierdb-browser` and its Maven dependencies for offline starts.
- Use `sudo journalctl -u supplierdb.service -n 100` for service output. The admin Logs page reads the supervisor's files in `/var/log/supplierdb` and application logs under `/var/lib/supplierdb/tmp/EmagDBLogs`. The package's logrotate configuration checks `supervisor.log` daily, rotates at a 10 MB size threshold when logrotate runs, and retains seven rotated files. Keep verified database backups off the VPS and test restores against a disposable database.
