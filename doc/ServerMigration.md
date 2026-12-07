# Move SupplierDB from Windows to the VPS

Use this runbook for a cutover from Windows to the rehearsed SiteBunker VPS. Keep `server.sellfusion.ro` as the production hostname and WebAuthn relying party so existing passkeys continue to work. The preview uses `testserver.sellfusion.ro`, Nginx on 80/443 and Java on 8080/8443. Production Java takes ports 80/443 directly. Keep one production writer throughout the move. For routine releases use [Deploy application changes from IntelliJ](SiteBunkerDeployment.md#deploy-application-changes-from-intellij).

## Prepare the maintenance window

- Rehearse the full restore, confirm the approved commit SHA and verify the host and address behind `ssh testserver`. Examples below use the original VPS IPv4 address, `81.181.199.108`. Record the current production A/AAAA records and TTL for rollback. Lower the TTL to 300 seconds at least one previous TTL before the switch if possible. Ensure every published production address will reach the VPS.
- Allow inbound TCP 80/443 and keep PostgreSQL local. Add the VPS outbound IP to the eMAG allowlist and retain the Windows IP through rollback. Inspect `sudo nginx -T`. The stop step assumes Nginx serves only the preview.
- Locate `server.sellfusion.ro.pfx` and its matching `server.sellfusion.ro.pw` in `C:\Users\Oprita\Desktop\JavaServer\certs`. Keep the originals and transfer private copies from a trusted machine outside the repository. Arrange a trusted production certificate first if these files are unavailable. [Windows certificate setup](../Readme.md#windows-production-with-lets-encrypt)

```sh
ssh testserver 'umask 077; mkdir "$HOME/.supplierdb-cutover-cert"' &&
  scp server.sellfusion.ro.pfx server.sellfusion.ro.pw testserver:.supplierdb-cutover-cert/
```

If that directory exists, check its ownership, permissions and contents before reuse. Leave DNS on Windows during preparation.

## Freeze Windows and restore production data

1. On Windows, stop all database writers, including the scheduled Java task. Run in Administrator PowerShell and confirm the last command shows no listeners.

   ```powershell
   Disable-ScheduledTask -TaskName 'Java Web App'
   Stop-ScheduledTask -TaskName 'Java Web App'
   Get-NetTCPConnection -State Listen -LocalPort 8080,8443 -ErrorAction SilentlyContinue
   ```

2. Record source counts, including `app_user` and `webauthn_credential`, and `SELECT max(version) FROM version_info`. Take and verify a fresh full custom-format dump with authentication tables included. Retain the dump off-host and preserve the Windows database. [Database backup](../Readme.md#backup)
3. On the VPS, stop `supplierdb.service` and back up the rehearsal database. Once the **VPS rehearsal copy** is confirmed expendable and the backup verified, recreate an empty `emag` database owned by `supplierdb`.

   ```sh
   sudo systemctl stop supplierdb.service
   sudo -u postgres dropdb emag
   sudo /usr/lib/supplierdb/setup-systemd-service.sh
   ```

4. Restore the final dump using the [two-pass VPS restore](SiteBunkerDeployment.md#stream-the-restore-in-two-passes). Compare the authentication and business counts, schema version and populated views with the source. Keep Windows disabled.

## Switch the VPS to production

On the VPS, back up the preview configuration, keystore and systemd override. Record the printed backup directory. If the preview uses the `zz-supplierdb-test-nginx` Certbot deploy hook, move it into this backup before cutover so a later renewal cannot reload the retired proxy.

```sh
BACKUP_DIR=$(sudo mktemp -d /root/supplierdb-cutover.XXXXXX) &&
  sudo cp -a /etc/supplierdb/supplierdb.conf /etc/supplierdb/tls/server.p12 \
    /etc/systemd/system/supplierdb.service.d/rehearsal.conf "$BACKUP_DIR/" &&
  printf 'Preview backup: %s\n' "$BACKUP_DIR"
```

Use `sudoedit /etc/supplierdb/supplierdb.conf`. Set `RP_ID=server.sellfusion.ro` and both `ORIGIN` and `PUBLIC_HTTPS_ORIGIN` to `https://server.sellfusion.ro`. Set a monitored `CERTBOT_EMAIL`, retain the approved full `APP_REF` and remove the preview `PORT=8080` and `PORT_SECURE=8443` overrides. Leave `SUPPLIERDB_BACKGROUND_JOBS=false` until live startup.

Stage the production `userpws.txt` and `googleServiceAccount.json` in `/var/lib/supplierdb/Secrets/` with owner `root:supplierdb` and mode `0640`. Keep the VPS-generated `dbpass.txt` for its local database. Import the production certificate as the SSH user who uploaded it. Once import succeeds, remove only the temporary copies.

```sh
sudo /usr/lib/supplierdb/renew-certificate.sh import \
  "$HOME/.supplierdb-cutover-cert/server.sellfusion.ro.pfx" \
  "$HOME/.supplierdb-cutover-cert/server.sellfusion.ro.pw" &&
  rm -- "$HOME/.supplierdb-cutover-cert/server.sellfusion.ro.pfx" \
        "$HOME/.supplierdb-cutover-cert/server.sellfusion.ro.pw" &&
  rmdir -- "$HOME/.supplierdb-cutover-cert"
```

Stop preview Nginx with `sudo systemctl disable --now nginx.service`. Confirm `sudo ss -ltnp '( sport = :80 or sport = :443 )'` shows neither port in use. Set `SUPPLIERDB_BACKGROUND_JOBS=true` and start production. This removes rehearsal restrictions and enables live integrations, including before DNS switches.

```sh
sudo /usr/lib/supplierdb/setup-systemd-service.sh --start
sudo systemctl is-active supplierdb.service
sudo ss -ltnp '( sport = :80 or sport = :443 )'
```

Expect `active` and Java listeners on both ports. If startup fails, leave DNS in place and inspect `sudo journalctl -u supplierdb.service -n 100 --no-pager`.

## Verify HTTPS and change DNS

From a separate machine, verify the production certificate and health on the intended VPS IP before changing DNS. The body must be `ok`.

```sh
curl --fail --silent --show-error --max-time 15 --noproxy '*' \
  --resolve server.sellfusion.ro:443:81.181.199.108 https://server.sellfusion.ro/health
```

Change the production A record to the verified VPS address. Update or remove stale AAAA records. Keep Windows writers stopped while cached DNS expires. Confirm ordinary HTTPS reaches the VPS, then sign in with an existing production passkey. Check representative reports and eMAG API, Ads, Offers, Reviews and Google Sheets jobs on the Tasks page.

```sh
dig +short server.sellfusion.ro A
curl --fail --silent --show-error --max-time 15 --noproxy '*' \
  --write-out '\nConnected to %{remote_ip}\n' https://server.sellfusion.ro/health
```

Once public port 80 reaches the VPS, enable and test production renewal. Verify the HTTP redirect and trusted HTTPS health again after issuance. Keep TCP 80 reachable for HTTP-01. Retire preview certificate renewal once the preview hostname is no longer needed.

```sh
sudo /usr/lib/supplierdb/renew-certificate.sh issue
sudo certbot renew --cert-name server.sellfusion.ro --dry-run --run-deploy-hooks
systemctl is-active certbot.timer
```

## Roll back

1. Stop further VPS writes with `sudo systemctl stop supplierdb.service`. If the VPS accepted production writes, ran production jobs or its state is uncertain, reconcile its database and external effects before restarting Windows.
2. When Windows has the authoritative data, restore its saved production DNS records if changed. Run `Enable-ScheduledTask -TaskName 'Java Web App'` and `Start-ScheduledTask -TaskName 'Java Web App'` in Administrator PowerShell. Verify production HTTPS and sign-in after DNS propagation.
3. To reinstate the VPS preview, restore its rehearsal database first. Set `BACKUP_DIR` to the recorded directory. Restore the staging Certbot hook if it was moved. Restore the config and override before starting Java so the rehearsal remains isolated.

```sh
BACKUP_DIR=/root/supplierdb-cutover.REPLACE_ME
sudo cp -a "$BACKUP_DIR/supplierdb.conf" /etc/supplierdb/supplierdb.conf &&
  sudo cp -a "$BACKUP_DIR/server.p12" /etc/supplierdb/tls/server.p12 &&
  sudo cp -a "$BACKUP_DIR/rehearsal.conf" /etc/systemd/system/supplierdb.service.d/rehearsal.conf &&
  sudo systemctl daemon-reload &&
  sudo systemctl enable --now nginx.service &&
  sudo systemctl start supplierdb.service
```

Verify `https://testserver.sellfusion.ro/health` returns `ok`.
