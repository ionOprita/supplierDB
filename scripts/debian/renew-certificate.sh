#!/usr/bin/env bash
set -euo pipefail
umask 077

fail() {
    printf 'supplierdb certificate: %s\n' "$*" >&2
    exit 1
}

[[ $EUID -eq 0 ]] || fail 'Run this script as root.'
config=/etc/supplierdb/supplierdb.conf
tls=/etc/supplierdb/tls
keystore=$tls/server.p12
password_file=$tls/pkcs12.pw
webroot=/var/lib/supplierdb/acme
rehearsal=/etc/systemd/system/supplierdb.service.d/rehearsal.conf

[[ -f $config && ! -L $config ]] || fail "Missing regular file $config."
read -r config_owner config_mode < <(stat -c '%u %a' "$config")
[[ $config_owner == 0 && $((8#$config_mode & 022)) == 0 ]] || fail "$config must be writable only by root."
PORT=80
PORT_SECURE=443
# shellcheck source=/dev/null
source "$config"
[[ ${RP_ID:-} =~ ^[a-zA-Z0-9.-]+$ && ${ORIGIN:-} == "https://$RP_ID" ]] || fail 'RP_ID and ORIGIN must identify the same HTTPS hostname.'
[[ $PORT =~ ^[0-9]{1,5}$ && $PORT_SECURE =~ ^[0-9]{1,5}$ ]] &&
    (( 10#$PORT >= 1 && 10#$PORT <= 65535 && 10#$PORT_SECURE >= 1 && 10#$PORT_SECURE <= 65535 && 10#$PORT != 10#$PORT_SECURE )) ||
    fail 'PORT and PORT_SECURE must be distinct port numbers from 1 to 65535.'
http_port=$((10#$PORT))
https_port=$((10#$PORT_SECURE))
[[ -s $password_file && ! -L $password_file ]] || fail 'Run setup-systemd-service.sh to prepare the keystore password.'

case "${1:-}" in
    '')
        [[ $# -eq 0 && -n ${RENEWED_LINEAGE:-} ]] || fail "Usage: $0 issue | import PFX PASSWORD_FILE"
        # Certbot runs this hook for every renewed certificate on the host.
        [[ " ${RENEWED_DOMAINS:-} " == *" $RP_ID "* ]] || exit 0
        lineage=$RENEWED_LINEAGE
        ;;
    issue)
        [[ $# -eq 1 && -n ${CERTBOT_EMAIL:-} ]] || fail "Set CERTBOT_EMAIL in $config, then run $0 issue."
        [[ ${SUPPLIERDB_BACKGROUND_JOBS:-false} == true && ! -e $rehearsal ]] ||
            fail 'Webroot issuance requires the publicly reachable live service.'
        systemctl is-active --quiet supplierdb.service || fail 'Start the live service before webroot issuance.'
        certbot certonly --non-interactive --agree-tos --email "$CERTBOT_EMAIL" --keep-until-expiring \
            --cert-name "$RP_ID" --domains "$RP_ID" --webroot --webroot-path "$webroot"
        systemctl enable --now certbot.timer
        lineage=/etc/letsencrypt/live/$RP_ID
        ;;
    import)
        [[ $# -eq 3 && -s $2 && -f $3 ]] || fail "Usage: $0 import PFX PASSWORD_FILE"
        source_pfx=$2
        source_password=$3
        ;;
    *) fail "Usage: $0 issue | import PFX PASSWORD_FILE" ;;
esac

# Serialize the handoff with service setup, after any Certbot hooks have run.
exec 9>/run/lock/supplierdb-setup.lock
flock -x 9
scratch=$(mktemp -d "$tls/.certificate.XXXXXX")
trap 'rm -rf -- "$scratch"' EXIT

if [[ -n ${source_pfx:-} ]]; then
    pfx_options=(-in "$source_pfx" -passin "file:$source_password")
    if ! openssl pkcs12 "${pfx_options[@]}" -info -noout 2>/dev/null; then
        pfx_options+=(-legacy)
    fi
    openssl pkcs12 "${pfx_options[@]}" -clcerts -nokeys -out "$scratch/leaf.pem"
    openssl pkcs12 "${pfx_options[@]}" -cacerts -nokeys -out "$scratch/chain.pem"
    openssl pkcs12 "${pfx_options[@]}" -nocerts -noenc -out "$scratch/key.pem"
    leaf=$scratch/leaf.pem
    chain=$scratch/chain.pem
    key=$scratch/key.pem
else
    leaf=$lineage/cert.pem
    chain=$lineage/chain.pem
    key=$lineage/privkey.pem
fi

verify_options=(-purpose sslserver -verify_hostname "$RP_ID" -CAfile /etc/ssl/certs/ca-certificates.crt)
export_options=(-name jetty -in "$leaf" -inkey "$key" -passout "file:$password_file" -out "$scratch/server.p12")
if [[ -s $chain ]] && grep -q -- '-----BEGIN CERTIFICATE-----' "$chain"; then
    verify_options+=(-untrusted "$chain")
    export_options+=(-certfile "$chain")
fi
openssl verify "${verify_options[@]}" "$leaf" || fail "The certificate chain is invalid for $RP_ID."
fingerprint=$(openssl x509 -in "$leaf" -noout -fingerprint -sha256)
openssl pkcs12 -export "${export_options[@]}"
openssl pkcs12 -in "$scratch/server.p12" -passin "file:$password_file" -noout
chown root:supplierdb "$scratch/server.p12"
chmod 0640 "$scratch/server.p12"

certificate_chain() {
    openssl pkcs12 -in "$1" -passin "file:$password_file" -nokeys |
        sed -n '/^-----BEGIN CERTIFICATE-----$/,/^-----END CERTIFICATE-----$/p'
}

keystore_changed=true
if [[ -f $keystore ]]; then
    # Certbot may already have applied the same chain via its deploy hook.
    if certificate_chain "$keystore" > "$scratch/current-chain.pem" &&
        certificate_chain "$scratch/server.p12" > "$scratch/new-chain.pem" &&
        cmp -s "$scratch/current-chain.pem" "$scratch/new-chain.pem"; then
        keystore_changed=false
    else
        cp -p -- "$keystore" "$scratch/previous.p12"
    fi
fi
if [[ $keystore_changed == true ]]; then
    mv -T -- "$scratch/server.p12" "$keystore"
fi

# An isolated service with its own certificate does not yet read the live keystore.
if [[ -f $rehearsal ]] && grep -Fxq 'Environment=TLS_KEYSTORE_PATH=/etc/supplierdb/rehearsal-tls/server.p12' "$rehearsal"; then
    printf 'Installed the validated TLS certificate for %s. Rerun setup with --start to use it in rehearsal.\n' "$RP_ID"
    exit 0
fi

backend_healthy() {
    local served_fingerprint
    [[ $(curl --silent --fail --noproxy '*' --max-time 3 \
        --connect-to "$RP_ID:80:127.0.0.1:$http_port" "http://$RP_ID/health") == ok ]] &&
        [[ $(curl --silent --fail --noproxy '*' --max-time 3 \
            --connect-to "$RP_ID:443:127.0.0.1:$https_port" "$ORIGIN/health") == ok ]] &&
        served_fingerprint=$(timeout 4 openssl s_client -connect "127.0.0.1:$https_port" -servername "$RP_ID" \
            -CAfile /etc/ssl/certs/ca-certificates.crt -verify_hostname "$RP_ID" -verify_return_error </dev/null 2>/dev/null |
            openssl x509 -noout -fingerprint -sha256 2>/dev/null) && [[ $served_fingerprint == "$fingerprint" ]]
}

wait_for_tls() {
    local attempt
    for ((attempt = 0; attempt < 30; attempt++)); do
        if systemctl is-active --quiet supplierdb.service && backend_healthy; then
            return 0
        fi
        sleep 2
    done
    return 1
}

if systemctl is-active --quiet supplierdb.service && { [[ $keystore_changed == true ]] || ! backend_healthy; }; then
    if ! systemctl restart supplierdb.service || ! wait_for_tls; then
        [[ $keystore_changed == true ]] || fail 'The service did not become healthy with its existing TLS keystore.'
        if [[ -f $scratch/previous.p12 ]]; then
            mv -T -- "$scratch/previous.p12" "$keystore"
        else
            rm -f -- "$keystore"
        fi
        systemctl restart supplierdb.service || true
        fail 'The service did not become healthy over HTTPS. Restored the previous keystore state.'
    fi
fi

if [[ $keystore_changed == true ]]; then
    printf 'Installed the validated TLS certificate for %s.\n' "$RP_ID"
else
    printf 'The validated TLS certificate for %s is already installed.\n' "$RP_ID"
fi
