# SupplierDB server package

The package installs a systemd service and scripts that fetch SupplierDB from Git, build it with Maven, and run it with Java 25, PostgreSQL, and Playwright Chromium.

## Build

On macOS, install the archive tool once with `brew install dpkg`. On Debian or Ubuntu, use the system's `dpkg-deb`. Run these commands from the repository root.

```sh
./debian/build.sh
dpkg-deb --info target/debian/supplierdb-server_0.0.1-1_all.deb
```

The build runs as a regular user. The package has architecture `all`, so the same archive can be built on Apple Silicon and installed on an Ubuntu host with the required dependencies. Installation and systemd testing use Ubuntu 26.04.

The source tree is under `debian/package/`. Update the version in `debian/package/DEBIAN/control` for a new release. The build generates the package's checksum manifest and writes the archive under `target/debian/`.

## Install and configure on Ubuntu

Copy the archive to the Ubuntu host and install it from the directory containing the file.

```sh
sudo apt install ./supplierdb-server_0.0.1-1_all.deb
sudoedit /etc/supplierdb/supplierdb.conf
```

Set `RP_ID`, `ORIGIN`, and `PUBLIC_HTTPS_ORIGIN` for the intended hostname. The shipped template uses `server.sellfusion.ro`. Leave `APP_REF` empty to follow `master`, or set it to a full Git commit SHA. Keep host credentials on the server.

A fresh package install leaves SupplierDB inactive. Run setup when the host configuration is ready.

```sh
sudo /usr/lib/supplierdb/setup-systemd-service.sh --start
systemctl status supplierdb.service
```

The shipped configuration starts in loopback-only rehearsal mode, which generates a local TLS certificate when the host has no application keystore. Setup without `--start` prepares the service account and local PostgreSQL database without starting SupplierDB.
