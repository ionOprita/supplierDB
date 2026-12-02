#!/usr/bin/env bash
set -euo pipefail
umask 077

fail() {
    printf 'supplierdb setup: %s\n' "$*" >&2
    exit 1
}

case "${1:-}" in
    '') start=false ;;
    --start) start=true ;;
    -h|--help) printf 'Usage: %s [--start]\n' "$0"; exit 0 ;;
    *) fail "Usage: $0 [--start]" ;;
esac
[[ $# -le 1 && $EUID -eq 0 ]] || fail "Run as root: $0 [--start]"

service_home=/var/lib/supplierdb
secrets=$service_home/Secrets
dbpass=$secrets/dbpass.txt
db_url=jdbc:postgresql://127.0.0.1:5432/emag
config=/etc/supplierdb/supplierdb.conf
tls=/etc/supplierdb/tls
rehearsal_tls=/etc/supplierdb/rehearsal-tls
rehearsal=/etc/systemd/system/supplierdb.service.d/rehearsal.conf
marker=/etc/supplierdb/enabled
hook=/etc/letsencrypt/renewal-hooks/deploy/supplierdb
renew_script=/usr/lib/supplierdb/renew-certificate.sh

exec 9>/run/lock/supplierdb-setup.lock
flock -x 9

[[ -f $config && ! -L $config ]] || fail "Missing regular file $config. Install the SupplierDB package first."
read -r config_owner config_mode < <(stat -c '%u %a' "$config")
[[ $config_owner == 0 && $((8#$config_mode & 022)) == 0 ]] || fail "$config must be writable only by root."
PORT=80
PORT_SECURE=443
# shellcheck source=/dev/null
source "$config"
[[ ${RP_ID:-} =~ ^[a-zA-Z0-9.-]+$ && ${ORIGIN:-} == "https://$RP_ID" && ${PUBLIC_HTTPS_ORIGIN:-} == "$ORIGIN" ]] ||
    fail 'Set RP_ID, ORIGIN, and PUBLIC_HTTPS_ORIGIN to the same HTTPS hostname.'
[[ $PORT =~ ^[0-9]{1,5}$ && $PORT_SECURE =~ ^[0-9]{1,5}$ ]] &&
    (( 10#$PORT >= 1 && 10#$PORT <= 65535 && 10#$PORT_SECURE >= 1 && 10#$PORT_SECURE <= 65535 && 10#$PORT != 10#$PORT_SECURE )) ||
    fail 'PORT and PORT_SECURE must be distinct port numbers from 1 to 65535.'
http_port=$((10#$PORT))
https_port=$((10#$PORT_SECURE))
case "${SUPPLIERDB_BACKGROUND_JOBS:-false}" in
    false) live=false ;;
    true) live=true ;;
    *) fail 'SUPPLIERDB_BACKGROUND_JOBS must be true or false.' ;;
esac

getent group supplierdb >/dev/null || groupadd --system supplierdb
getent passwd supplierdb >/dev/null || useradd --system --gid supplierdb --home-dir "$service_home" --shell /usr/sbin/nologin supplierdb
[[ $(getent passwd supplierdb | cut -d: -f6) == "$service_home" && $(id -gn supplierdb) == supplierdb ]] ||
    fail 'The existing supplierdb account has an unexpected home or primary group.'

install -d -o root -g supplierdb -m 0750 "$service_home" "$secrets" "$tls" /var/log/supplierdb
install -d -o supplierdb -g supplierdb -m 0750 \
    "$service_home/app" "$service_home/releases" "$service_home/AdsJSON" "$service_home/.m2" "$service_home/tmp" \
    "$service_home/.java" "$service_home/.cache" "$service_home/.config" \
    /var/cache/supplierdb /var/cache/supplierdb/browsers
install -d -o root -g root -m 0755 "$service_home/acme" "$service_home/acme/.well-known" \
    "$service_home/acme/.well-known/acme-challenge" "$(dirname "$hook")"

supervisor_log=/var/log/supplierdb/supervisor.log
if [[ ! -e $supervisor_log && ! -L $supervisor_log ]]; then
    install -o supplierdb -g supplierdb -m 0640 /dev/null "$supervisor_log"
fi
[[ -f $supervisor_log && ! -L $supervisor_log && $(stat -c '%U:%G:%h' "$supervisor_log") == supplierdb:supplierdb:1 ]] ||
    fail "Unexpected file ownership or type at $supervisor_log."

write_private_file() {
    local destination=$1 temporary
    temporary=$(mktemp "${destination}.XXXXXX")
    cat > "$temporary"
    chown root:supplierdb "$temporary"
    chmod 0640 "$temporary"
    mv -T -- "$temporary" "$destination"
}

if [[ ! -e $tls/pkcs12.pw && ! -L $tls/pkcs12.pw ]]; then
    [[ ! -e $tls/server.p12 ]] || fail 'The TLS keystore exists without its password file.'
    openssl rand -hex 32 | write_private_file "$tls/pkcs12.pw"
fi
[[ -s $tls/pkcs12.pw && ! -L $tls/pkcs12.pw ]] || fail 'Invalid TLS keystore password file.'
if [[ ! -e $hook && ! -L $hook ]]; then
    ln -s "$renew_script" "$hook"
fi
[[ -L $hook && $(readlink "$hook") == "$renew_script" ]] || fail "Unexpected Certbot deploy hook at $hook."

systemctl start postgresql.service
psql_as_postgres() {
    runuser -u postgres -- psql -X --no-password -v ON_ERROR_STOP=1 -d postgres "$@"
}

role_exists=$(psql_as_postgres -qAtc "SELECT 1 FROM pg_roles WHERE rolname = 'supplierdb'")
if [[ ! -e $dbpass && ! -L $dbpass ]]; then
    [[ -z $role_exists ]] || fail "The supplierdb role already exists. Supply its local connection in $dbpass."
    db_password=$(openssl rand -hex 32)
    printf 'emagLocal\t%s\tsupplierdb\t%s\n' "$db_url" "$db_password" | write_private_file "$dbpass"
fi
[[ -f $dbpass && ! -L $dbpass ]] || fail "Expected a regular file at $dbpass."
db_password=$(awk -F '\t' -v url="$db_url" '
    $1 == "emagLocal" {
        if (++matches != 1 || NF != 4 || $2 != url || $3 != "supplierdb" || $4 == "") exit 1
        password = $4
    }
    END { if (matches != 1 || password == "") exit 1; print password }
' "$dbpass") || fail "$dbpass must contain one emagLocal entry for $db_url as supplierdb."

if [[ -z $role_exists ]]; then
    sql_password=${db_password//\'/\'\'}
    printf "SET standard_conforming_strings = on; SET password_encryption = 'scram-sha-256'; CREATE ROLE supplierdb LOGIN PASSWORD '%s';\n" \
        "$sql_password" | psql_as_postgres -q
    unset sql_password
fi

database_owner=$(psql_as_postgres -qAtc "SELECT pg_get_userbyid(datdba) FROM pg_database WHERE datname = 'emag'")
if [[ -z $database_owner ]]; then
    psql_as_postgres -q \
        -c "CREATE DATABASE emag OWNER supplierdb TEMPLATE template0 ENCODING 'UTF8'
            LOCALE_PROVIDER icu ICU_LOCALE 'ro-RO' LC_COLLATE 'C' LC_CTYPE 'C'" \
        -c "ALTER DATABASE emag SET TimeZone TO 'Europe/Bucharest'"
elif [[ $database_owner != supplierdb ]]; then
    fail 'The existing emag database belongs to another role. Verify and reconcile ownership manually.'
fi

PGPASSWORD=$db_password psql -X --no-password -h 127.0.0.1 -U supplierdb -d emag -qAtc 'SELECT 1' >/dev/null ||
    fail "The emagLocal credentials in $dbpass cannot connect."
unset db_password
runuser -u supplierdb -- test -r "$dbpass" || fail "The supplierdb account cannot read $dbpass."

if [[ $start == false ]]; then
    printf 'SupplierDB local database and service account are ready. Start explicitly with %s --start.\n' "$0"
    exit 0
fi

if [[ $live == true ]]; then
    for file in userpws.txt googleServiceAccount.json; do
        runuser -u supplierdb -- test -s "$secrets/$file" && runuser -u supplierdb -- test -r "$secrets/$file" ||
            fail "Provide readable production credentials at $secrets/$file before live startup."
    done
fi

if [[ -e $rehearsal || -L $rehearsal ]]; then
    [[ -f $rehearsal && ! -L $rehearsal ]] && grep -Fxq '# Managed by SupplierDB setup.' "$rehearsal" ||
        fail "Found an unmanaged systemd drop-in at $rehearsal. Preserve it and move it to a different name before continuing."
fi

keystore=$tls/server.p12
ca_certificate=/etc/ssl/certs/ca-certificates.crt
expected_fingerprint=
keystore_fingerprint() {
    openssl pkcs12 -in "$1" -passin "file:$tls/pkcs12.pw" -clcerts -nokeys 2>/dev/null |
        openssl x509 -noout -fingerprint -sha256 2>/dev/null
}

if [[ -e $keystore || -L $keystore ]]; then
    expected_fingerprint=$(keystore_fingerprint "$keystore") || fail 'Cannot read the configured TLS keystore.'
fi

prepare_rehearsal_tls() (
    local cert=$rehearsal_tls/server.crt leaf=$rehearsal_tls/leaf.crt bundle=$rehearsal_tls/server.p12
    local password=$tls/pkcs12.pw fingerprint bundle_fingerprint scratch
    install -d -o root -g supplierdb -m 0750 "$rehearsal_tls"
    if [[ -s $cert && -s $leaf && -s $bundle ]] &&
        openssl x509 -in "$leaf" -noout -checkend 86400 >/dev/null 2>&1 &&
        openssl verify -CAfile "$cert" -verify_hostname "$RP_ID" -purpose sslserver "$leaf" >/dev/null 2>&1 &&
        fingerprint=$(openssl x509 -in "$leaf" -noout -fingerprint -sha256 2>/dev/null) &&
        bundle_fingerprint=$(openssl pkcs12 -in "$bundle" -passin "file:$password" -clcerts -nokeys 2>/dev/null |
            openssl x509 -noout -fingerprint -sha256 2>/dev/null) && [[ $fingerprint == "$bundle_fingerprint" ]]; then
        exit 0
    fi

    scratch=$(mktemp -d "$rehearsal_tls/.certificate.XXXXXX")
    trap 'rm -rf -- "$scratch"' EXIT
    openssl req -x509 -newkey rsa:2048 -noenc -days 8 -subj '/CN=SupplierDB rehearsal CA' \
        -addext 'basicConstraints=critical,CA:TRUE,pathlen:0' -addext 'keyUsage=critical,keyCertSign,cRLSign' \
        -keyout "$scratch/ca.key" -out "$scratch/server.crt" 2> "$scratch/openssl.log" ||
        fail 'Could not create the rehearsal certificate authority.'
    openssl req -new -newkey rsa:2048 -noenc -subj "/CN=$RP_ID" \
        -keyout "$scratch/leaf.key" -out "$scratch/leaf.csr" 2> "$scratch/openssl.log" ||
        fail 'Could not create the rehearsal certificate request.'
    printf '%s\n' "subjectAltName=DNS:$RP_ID" 'extendedKeyUsage=serverAuth' > "$scratch/leaf.ext"
    openssl x509 -req -in "$scratch/leaf.csr" -CA "$scratch/server.crt" -CAkey "$scratch/ca.key" \
        -CAcreateserial -days 7 -extfile "$scratch/leaf.ext" -out "$scratch/leaf.crt"
    openssl pkcs12 -export -name jetty -in "$scratch/leaf.crt" -inkey "$scratch/leaf.key" \
        -certfile "$scratch/server.crt" -passout "file:$password" -out "$scratch/server.p12"
    chown root:supplierdb "$scratch/server.crt" "$scratch/leaf.crt" "$scratch/server.p12"
    chmod 0640 "$scratch/server.crt" "$scratch/leaf.crt" "$scratch/server.p12"
    mv -T -- "$scratch/server.p12" "$bundle"
    mv -T -- "$scratch/leaf.crt" "$leaf"
    mv -T -- "$scratch/server.crt" "$cert"
)

# The running service holds the same exclusive checkout lock as --prepare.
systemctl stop supplierdb.service
(
    cd "$service_home"
    runuser -u supplierdb -- env HOME="$service_home" PLAYWRIGHT_BROWSERS_PATH=/var/cache/supplierdb/browsers \
        TMPDIR="$service_home/tmp" LOG_DIRECTORY=/var/log/supplierdb APP_REF="${APP_REF:-}" \
        APP_REPOSITORY_URL="${APP_REPOSITORY_URL:-}" JAVA_HOME="${JAVA_HOME:-}" SUPPLIERDB_OFFLINE=false \
        /usr/lib/supplierdb/run-java-app.sh --prepare
)

using_rehearsal_tls=false
if [[ $live == false ]]; then
    if [[ -z $expected_fingerprint ]]; then
        prepare_rehearsal_tls
        using_rehearsal_tls=true
        ca_certificate=$rehearsal_tls/server.crt
        expected_fingerprint=$(keystore_fingerprint "$rehearsal_tls/server.p12") ||
            fail 'Cannot read the rehearsal TLS keystore.'
    fi
    install -d -o root -g root -m 0755 "$(dirname "$rehearsal")"
    dropin=$(mktemp "${rehearsal}.XXXXXX")
    cat > "$dropin" <<'EOF'
# Managed by SupplierDB setup.
[Service]
Environment=SUPPLIERDB_OFFLINE=true
IPAddressDeny=any
IPAddressAllow=localhost
InaccessiblePaths=-/var/lib/supplierdb/Secrets/userpws.txt -/var/lib/supplierdb/Secrets/googleServiceAccount.json
EOF
    if [[ $using_rehearsal_tls == true ]]; then
        printf 'Environment=TLS_KEYSTORE_PATH=%s/server.p12\n' "$rehearsal_tls" >> "$dropin"
    fi
    chmod 0644 "$dropin"
    mv -T -- "$dropin" "$rehearsal"
else
    rm -f -- "$rehearsal"
fi
systemctl daemon-reload
touch "$marker"
systemctl start supplierdb.service

https_healthy() {
    local served_fingerprint
    [[ $(curl --silent --fail --noproxy '*' --max-time 3 --cacert "$ca_certificate" \
        --connect-to "$RP_ID:443:127.0.0.1:$https_port" "$ORIGIN/health") == ok ]] &&
        served_fingerprint=$(timeout 4 openssl s_client -connect "127.0.0.1:$https_port" -servername "$RP_ID" \
            -CAfile "$ca_certificate" -verify_hostname "$RP_ID" -verify_return_error </dev/null 2>/dev/null |
            openssl x509 -noout -fingerprint -sha256 2>/dev/null) && [[ $served_fingerprint == "$expected_fingerprint" ]]
}

for ((attempt = 0; attempt < 30; attempt++)); do
    if systemctl is-active --quiet supplierdb.service &&
        [[ $(curl --silent --fail --noproxy '*' --max-time 3 \
            --connect-to "$RP_ID:80:127.0.0.1:$http_port" "http://$RP_ID/health") == ok ]]; then
        if [[ -z $expected_fingerprint ]] || https_healthy; then
            break
        fi
    fi
    sleep 2
done
((attempt < 30)) || fail 'The service did not become healthy. Check journalctl -u supplierdb.service.'
systemctl enable supplierdb.service
if [[ $live == false ]]; then
    printf 'SupplierDB started in loopback-only rehearsal mode. Connect through an SSH tunnel.\n'
    if [[ $using_rehearsal_tls == true ]]; then
        printf 'Rehearsal TLS trust certificate: %s/server.crt\n' "$rehearsal_tls"
    fi
elif [[ ! -s $tls/server.p12 ]]; then
    printf 'SupplierDB started on HTTP for certificate bootstrap. After DNS points here, run %s issue.\n' "$renew_script"
fi
