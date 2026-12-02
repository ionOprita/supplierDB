#!/bin/sh
set -eu
umask 022

if ! command -v dpkg-deb >/dev/null 2>&1; then
    printf '%s\n' 'dpkg-deb is required. On macOS, install it with brew install dpkg.' >&2
    exit 1
fi

script_dir=$(CDPATH= cd "$(dirname "$0")" && pwd)
source_dir="$script_dir/package"
output_dir="$script_dir/../target/debian"
mkdir -p "$output_dir"
output_dir=$(CDPATH= cd "$output_dir" && pwd)

work_dir=$(mktemp -d "$output_dir/.build.XXXXXX")
trap 'rm -rf "$work_dir"' EXIT
trap 'exit 1' HUP INT TERM
stage="$work_dir/package"
export COPYFILE_DISABLE=1

while read -r mode path; do
    mkdir -p "$stage/${path%/*}"
    install -m "$mode" "$source_dir/$path" "$stage/$path"
done <<'PACKAGE_FILES'
0644 DEBIAN/control
0644 DEBIAN/conffiles
0755 DEBIAN/postinst
0755 DEBIAN/postrm
0755 DEBIAN/prerm
0644 etc/logrotate.d/supplierdb-server
0644 etc/supplierdb/supplierdb.conf
0755 usr/lib/supplierdb/renew-certificate.sh
0755 usr/lib/supplierdb/restart-java-service.sh
0755 usr/lib/supplierdb/run-java-app.sh
0755 usr/lib/supplierdb/setup-systemd-service.sh
0644 usr/lib/systemd/system/supplierdb.service
PACKAGE_FILES

(
    cd "$stage"
    find etc usr -type f > "$work_dir/payload"
    LC_ALL=C sort -o "$work_dir/payload" "$work_dir/payload"
    while IFS= read -r path; do
        if command -v md5sum >/dev/null 2>&1; then
            md5sum "$path"
        else
            checksum=$(md5 -q "$path")
            printf '%s  %s\n' "$checksum" "$path"
        fi
    done < "$work_dir/payload"
) > "$stage/DEBIAN/md5sums"

dpkg-deb --root-owner-group --build "$stage" "$work_dir"
set -- "$work_dir"/*.deb
mv -f "$1" "$output_dir/"
printf 'Built %s/%s\n' "$output_dir" "${1##*/}"
