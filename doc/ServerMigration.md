# Move SupplierDB from Windows to the VPS

Use this runbook to move production `server.sellfusion.ro` to the VPS currently serving `testserver.sellfusion.ro` at `81.181.199.108`. Keep the production hostname exactly as written, including `.ro`, so existing passkeys continue to use the same identity.

The installed `supplierdb-server` package is sufficient. Today Nginx serves the test hostname on ports 80 and 443 and proxies HTTPS to SupplierDB on 8443. After cutover, the packaged systemd service gives Java permission to bind ports 80 and 443 directly while running as `supplierdb`. The migration uses the existing Windows certificate to make HTTPS work before DNS moves, then sets up renewal on the VPS.

## 1. Prepare before the maintenance window

- Confirm that you can log in from your Mac with `ssh testserver` and that the VPS address is still `81.181.199.108`.
- In the DNS control panel, record the existing `server.sellfusion.ro` A record and its TTL for rollback. The last observed TTL was four hours. If possible, lower it to 300 seconds at least one **old** TTL before cutover. Verify whether a production AAAA record exists. If there is one, it must also route to the VPS or be removed for this IPv4-only cutover.
- Confirm that the VPS provider allows inbound TCP 80 and 443. Review `sudo nginx -T` on the VPS before the window. The stop command later assumes Nginx serves only the SupplierDB preview. If you find another site, resolve how it will be served before proceeding.
- Confirm the production application revision, the tested PostgreSQL restore procedure, and who will run it. The VPS must have the production integration credentials in `/var/lib/supplierdb/Secrets/`, readable by `supplierdb`. Use the [database backup instructions](../Readme.md#backup) for the final dump. Use the rehearsed restore procedure for the VPS so that the restored `emag` database belongs to `supplierdb`.
- On Windows, locate `server.sellfusion.ro.pfx` and its matching `server.sellfusion.ro.pw` in `C:\Users\Oprita\Desktop\JavaServer\certs`. Keep the originals in place. If either file is unavailable, arrange a trusted production certificate before scheduling the DNS switch. [Windows certificate setup](../Readme.md#windows-production-with-lets-encrypt) · [Let's Encrypt validation options](https://letsencrypt.org/docs/challenge-types/)

Transfer the two certificate files to the VPS using a trusted machine and SSH. The PFX contains the private key. Keep both files outside the Git checkout. For example, if the files are in a private folder on your Mac, open a terminal **in that folder** and run these commands.

```sh
ssh testserver 'umask 077; mkdir "$HOME/.supplierdb-cutover-cert"' &&
  scp server.sellfusion.ro.pfx server.sellfusion.ro.pw testserver:.supplierdb-cutover-cert/
```

If the upload directory already exists, check its contents and permissions before reusing it. Keep DNS pointing to Windows throughout the preparation.

## 2. Freeze Windows and restore the final data

1. Start the maintenance window. On Windows, open PowerShell as Administrator and disable and stop the scheduled task.

   ```powershell
   Disable-ScheduledTask -TaskName 'Java Web App'
   Stop-ScheduledTask -TaskName 'Java Web App'
   Get-NetTCPConnection -State Listen -LocalPort 8080,8443 -ErrorAction SilentlyContinue
   ```

   The last command should show no listeners. Also stop any separate jobs or integrations that can write to the Windows database. Keep the Windows task disabled through the cutover.
2. Take the final PostgreSQL dump after the writes have stopped. On the VPS, stop SupplierDB and back up the rehearsal database before restoring the final dump.

   ```sh
   sudo systemctl stop supplierdb.service
   ```

3. Restore into the VPS's `emag` database using the rehearsed procedure. Check that the restore succeeded, that the expected production data is present, and that `supplierdb` can connect. Complete these checks before starting the VPS service in live mode.

## 3. Back up the preview configuration and set the production name

On the VPS, save the preview configuration, keystore, and systemd override. Record the printed directory so you can find it during rollback.

```sh
BACKUP_DIR=$(sudo mktemp -d /root/supplierdb-cutover.XXXXXX) &&
  sudo cp -a /etc/supplierdb/supplierdb.conf \
    /etc/supplierdb/tls/server.p12 \
    /etc/systemd/system/supplierdb.service.d/rehearsal.conf "$BACKUP_DIR/" &&
  printf 'Preview backup: %s\n' "$BACKUP_DIR"
```

Open the VPS configuration with `sudoedit /etc/supplierdb/supplierdb.conf`. Replace the existing hostname and origin assignments with these values.

```ini
RP_ID=server.sellfusion.ro
ORIGIN=https://server.sellfusion.ro
PUBLIC_HTTPS_ORIGIN=https://server.sellfusion.ro
```

- Remove the `PORT=8080` and `PORT_SECURE=8443` lines so the service uses ports 80 and 443.
- Set `CERTBOT_EMAIL` to a monitored email address.
- Keep `APP_REF` pinned to the full commit SHA approved for this migration.
- Leave `SUPPLIERDB_BACKGROUND_JOBS=false` until you have imported the certificate and are ready to start live mode.

## 4. Import the production certificate and start SupplierDB

With SupplierDB still stopped and the production hostname saved, run this on the VPS as the SSH user who uploaded the files.

```sh
sudo /usr/lib/supplierdb/renew-certificate.sh import \
  "$HOME/.supplierdb-cutover-cert/server.sellfusion.ro.pfx" \
  "$HOME/.supplierdb-cutover-cert/server.sellfusion.ro.pw"
```

Proceed only if the import succeeds. It validates the certificate for `server.sellfusion.ro` and creates the Java keystore using the VPS's own keystore password. Remove the temporary upload copies once the import succeeds.

```sh
rm -- "$HOME/.supplierdb-cutover-cert/server.sellfusion.ro.pfx" \
      "$HOME/.supplierdb-cutover-cert/server.sellfusion.ro.pw"
rmdir -- "$HOME/.supplierdb-cutover-cert"
```

When the final restore and production credential checks have passed, disable the preview Nginx service so it releases ports 80 and 443 and stays off at reboot.

```sh
sudo systemctl disable --now nginx.service
sudo ss -ltnp '( sport = :80 or sport = :443 )'
```

The listener list should be empty. If any process still owns either port, resolve that before continuing. Set `SUPPLIERDB_BACKGROUND_JOBS=true` with `sudoedit /etc/supplierdb/supplierdb.conf`, then run the packaged setup.

```sh
sudo /usr/lib/supplierdb/setup-systemd-service.sh --start
sudo systemctl is-active supplierdb.service
sudo ss -ltnp '( sport = :80 or sport = :443 )'
```

Expect `active` and Java listeners on both ports. The setup removes the rehearsal restrictions and starts the live application, including background jobs. If it fails, leave DNS pointing to Windows and inspect `sudo journalctl -u supplierdb.service -n 100 --no-pager` before continuing.

## 5. Verify HTTPS, then change DNS

From your Mac, test the VPS using the production hostname before touching DNS. Keep TLS verification enabled.

```sh
curl --fail --silent --show-error --max-time 15 --noproxy '*' \
  --resolve server.sellfusion.ro:443:81.181.199.108 \
  https://server.sellfusion.ro/health
```

The response should be `ok`. If it fails or reports a certificate error, stop here. A successful check confirms that the VPS presents a trusted certificate for the production hostname.

In the DNS control panel, change the **production** A record for `server.sellfusion.ro` to `81.181.199.108`. Cached DNS may continue pointing some clients at Windows until the old record expires. Keep the Windows app and its writers stopped.

From your Mac, check where ordinary HTTPS requests now go.

```sh
dig +short server.sellfusion.ro A
curl --fail --silent --show-error --max-time 15 --noproxy '*' \
  --write-out '\nConnected to %{remote_ip}\n' \
  https://server.sellfusion.ro/health
```

Expect `ok` and `Connected to 81.181.199.108`. Once public DNS resolves to the VPS, sign in with an existing production passkey and check that the expected data appears.

## 6. Set up certificate renewal on the VPS

After public DNS routes `server.sellfusion.ro` to the VPS, run these commands on the VPS in order. Stop and investigate if any command fails.

```sh
sudo /usr/lib/supplierdb/renew-certificate.sh issue
sudo certbot renew --cert-name server.sellfusion.ro --dry-run
systemctl is-active certbot.timer
```

The first command gets a production certificate from Let's Encrypt and loads it into Java. The dry run checks future renewal, and the timer should report `active`. Keep public TCP 80 reachable so Let's Encrypt can repeat HTTP-01 validation. If issuance fails, check public DNS and port 80 first. The imported Windows certificate keeps HTTPS available while it is valid. [Let's Encrypt HTTP-01](https://letsencrypt.org/docs/challenge-types/)

Repeat the ordinary HTTPS health check after issuance. The old test certificate uses a separate renewal configuration tied to the preview Nginx webroot. Retire that renewal configuration separately once you have confirmed the preview hostname is no longer needed.

## If you need to roll back

1. Run `sudo systemctl stop supplierdb.service` on the VPS to prevent further writes or background jobs.
2. Determine whether the VPS has accepted any production writes or run any production jobs. If it has, or if you are unsure, keep Windows stopped and reconcile the data and job effects before reopening it.
3. If Windows still has the authoritative data, restore the saved production DNS record if you changed it. On Windows, run the following commands in Administrator PowerShell, then check production HTTPS and sign-in, allowing for cached DNS.

   ```powershell
   Enable-ScheduledTask -TaskName 'Java Web App'
   Start-ScheduledTask -TaskName 'Java Web App'
   ```

4. If you need the VPS preview back, restore its rehearsal database first. In the following commands, replace `/root/supplierdb-cutover.REPLACE_ME` with the directory printed in step 3. The saved override restores the preview's restrictions before SupplierDB starts.

   ```sh
   BACKUP_DIR=/root/supplierdb-cutover.REPLACE_ME
   sudo cp -a "$BACKUP_DIR/supplierdb.conf" /etc/supplierdb/supplierdb.conf &&
     sudo cp -a "$BACKUP_DIR/server.p12" /etc/supplierdb/tls/server.p12 &&
     sudo cp -a "$BACKUP_DIR/rehearsal.conf" /etc/systemd/system/supplierdb.service.d/rehearsal.conf &&
     sudo systemctl daemon-reload &&
     sudo systemctl enable --now nginx.service &&
     sudo systemctl start supplierdb.service
   ```

   Verify that `https://testserver.sellfusion.ro/health` returns `ok`.
