#!/usr/bin/env bash
set -euo pipefail

if [[ "${1:-}" == "-h" || "${1:-}" == "--help" ]]; then
    printf 'Usage: %s [package-version]\n' "$0"
    exit 0
fi
if (( $# > 1 )); then
    printf 'Usage: %s [package-version]\n' "$0" >&2
    exit 2
fi

repo_root=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)
python3 - "$repo_root" "${1:-}" <<'PY'
from gzip import GzipFile
from hashlib import md5
from io import BytesIO
from pathlib import Path, PurePosixPath
from tempfile import TemporaryDirectory
from xml.etree import ElementTree
import re
import sys
import tarfile

repo = Path(sys.argv[1])
version = sys.argv[2]
if not version:
    project = ElementTree.parse(repo / "pom.xml").getroot()
    version = (project.findtext("{*}version") or "").replace("-SNAPSHOT", "~snapshot")
if not re.fullmatch(r"[0-9][A-Za-z0-9.+~]*(?:-[A-Za-z0-9.+~]+)*", version):
    sys.exit(f"Invalid Debian package version: {version!r}")

data_files = {
    "etc/logrotate.d/supplierdb-server": ("packaging/debian/logrotate.conf", 0o644),
    "etc/supplierdb/supplierdb.conf": ("packaging/linux/supplierdb.conf", 0o644),
    "usr/lib/systemd/system/supplierdb.service": ("packaging/linux/supplierdb.service", 0o644),
    "usr/lib/systemd/system/supplierdb-postgresql-usage.socket": ("packaging/linux/supplierdb-postgresql-usage.socket", 0o644),
    "usr/lib/systemd/system/supplierdb-postgresql-usage@.service": ("packaging/linux/supplierdb-postgresql-usage@.service", 0o644),
}
for name in (
    "setup-systemd-service.sh",
    "run-java-app.sh",
    "restart-java-service.sh",
    "renew-certificate.sh",
    "postgresql-usage.sh",
):
    data_files[f"usr/lib/supplierdb/{name}"] = (f"scripts/debian/{name}", 0o755)

inputs = repo / "packaging/debian"
try:
    payload = {
        path: ((repo / source).read_bytes(), mode)
        for path, (source, mode) in data_files.items()
    }
    control = {
        "control": ((inputs / "control.in").read_text().replace("@VERSION@", version).encode(), 0o644),
        "conffiles": ((inputs / "conffiles").read_bytes(), 0o644),
    }
    for name in ("postinst", "prerm", "postrm"):
        control[name] = ((inputs / name).read_bytes(), 0o755)
except FileNotFoundError as error:
    sys.exit(f"Package input is missing: {error.filename}")

checksums = "".join(
    f"{md5(content, usedforsecurity=False).hexdigest()}  {path}\n"
    for path, (content, _) in sorted(payload.items())
)
control["md5sums"] = (checksums.encode(), 0o644)


def tar_gz(files):
    result = BytesIO()
    directories = {PurePosixPath(".")}
    for name in files:
        directories.update(PurePosixPath(name).parents)
    with GzipFile(filename="", mode="wb", fileobj=result, mtime=0) as compressed:
        with tarfile.open(fileobj=compressed, mode="w", format=tarfile.USTAR_FORMAT) as archive:
            for directory in sorted(directories):
                entry = tarfile.TarInfo(f"./{directory}" if directory.parts else "./")
                entry.type = tarfile.DIRTYPE
                entry.mode = 0o755
                entry.uname = entry.gname = "root"
                archive.addfile(entry)
            for name, (content, mode) in sorted(files.items()):
                entry = tarfile.TarInfo(f"./{name}")
                entry.mode = mode
                entry.uname = entry.gname = "root"
                entry.size = len(content)
                archive.addfile(entry, BytesIO(content))
    return result.getvalue()


def write_ar_member(archive, name, content):
    # Fixed-width ar header, followed by an even-byte-aligned member.
    header = f"{name:<16}{0:<12}{0:<6}{0:<6}{'100644':<8}{len(content):<10}`\n"
    archive.write(header.encode("ascii"))
    archive.write(content)
    if len(content) % 2:
        archive.write(b"\n")


target = repo / "target"
target.mkdir(exist_ok=True)
package = target / f"supplierdb-server_{version}_all.deb"
with TemporaryDirectory(dir=target) as work:
    staging = Path(work) / package.name
    with staging.open("wb") as archive:
        archive.write(b"!<arch>\n")
        write_ar_member(archive, "debian-binary", b"2.0\n")
        write_ar_member(archive, "control.tar.gz", tar_gz(control))
        write_ar_member(archive, "data.tar.gz", tar_gz(payload))
    staging.replace(package)
print(package)
PY
