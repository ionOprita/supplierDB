#!/usr/bin/env bash
set -euo pipefail
set +x
umask 077

fail() {
    printf 'supplierdb refresh access: %s\n' "$*" >&2
    exit 1
}

if [[ ${1:-} == --help ]]; then
    printf 'Usage: sudo %s < INPUT\nINPUT contains an ssh-ed25519 public key and a PostgreSQL SCRAM verifier, one per line.\n' "$0"
    exit 0
fi
[[ $# == 0 && $EUID == 0 ]] || fail "Run as root. See $0 --help."

IFS= read -r public_key || fail 'Expected the SSH public key on the first input line.'
IFS= read -r verifier || fail 'Expected the SCRAM verifier on the second input line.'
key_pattern='^ssh-ed25519 ([A-Za-z0-9+/]{68})([[:blank:]].*)?$'
[[ ${public_key%$'\r'} =~ $key_pattern ]] || fail 'Expected a plain ssh-ed25519 public key.'
key_line="ssh-ed25519 ${BASH_REMATCH[1]}"
scram_pattern='^SCRAM-SHA-256\$([1-9][0-9]{0,5}):([A-Za-z0-9+/]+={0,2})\$([A-Za-z0-9+/]{43}=):([A-Za-z0-9+/]{43}=)$'
verifier=${verifier%$'\r'}
[[ ${#verifier} -le 256 && $verifier =~ $scram_pattern && ${BASH_REMATCH[1]} -ge 4096 ]] ||
    fail 'Expected a SCRAM-SHA-256 verifier with at least 4096 iterations.'
for component in "${BASH_REMATCH[@]:2}"; do
    canonical=$(printf '%s' "$component" | base64 --decode | base64 --wrap=0) || fail 'Invalid SCRAM base64 component.'
    [[ $canonical == "$component" ]] || fail 'Invalid SCRAM base64 component.'
done
unset canonical component

account=supplierdb-refresh
account_home=/var/lib/supplierdb-refresh
ssh_config=/etc/ssh/sshd_config.d/00-supplierdb-refresh.conf
authorized_keys=/etc/ssh/supplierdb-refresh.authorized_keys
psql=(runuser -u postgres -- psql -X --no-password -h /var/run/postgresql -p 5432 -v ON_ERROR_STOP=1 -d emag)

exec 9>/run/lock/supplierdb-refresh-access.lock
flock -x 9
work=$(mktemp -d)
ssh_added=false
hba_dirty=false
pending_hba=
pending_key=
key_changed=false
cleanup() {
    if [[ $hba_dirty == true ]]; then
        if [[ -f $hba && ! -L $hba ]] && cmp -s "$work/hba.expected" "$hba"; then
            mv -T -- "$work/hba.original" "$hba"
        else
            printf 'Refresh HBA changed concurrently. Inspect %s before retrying.\n' "$hba" >&2
        fi
    fi
    if [[ $ssh_added == true ]]; then
        rm -f -- "$ssh_config"
    fi
    if [[ $key_changed == true ]]; then
        if [[ -f $work/key.original ]]; then
            mv -T -- "$work/key.original" "$authorized_keys"
        else
            rm -f -- "$authorized_keys"
        fi
    fi
    if [[ -n $pending_hba ]]; then
        rm -f -- "$pending_hba"
    fi
    if [[ -n $pending_key ]]; then
        rm -f -- "$pending_key"
    fi
    rm -rf -- "$work"
}
trap cleanup EXIT

printf '%s\n' "$key_line" > "$work/public-key"
ssh-keygen -l -f "$work/public-key" >/dev/null 2>&1 || fail 'The SSH public key is malformed.'
/usr/sbin/sshd -t
/usr/sbin/sshd -T > "$work/sshd.before"
grep -Fxiq 'usepam yes' "$work/sshd.before" || fail 'The locked SSH account requires Ubuntu OpenSSH with UsePAM yes.'
systemctl is-active --quiet ssh.service || systemctl is-active --quiet ssh.socket || fail 'OpenSSH is not running.'

[[ $("${psql[@]}" -qAtc 'SELECT pg_get_userbyid(datdba) FROM pg_database WHERE datname=current_database()') == supplierdb ]] ||
    fail 'Expected the local emag database to be owned by supplierdb.'
hba=$("${psql[@]}" -qAtc 'SHOW hba_file')
[[ $hba == /* && -f $hba && ! -L $hba ]] || fail 'Expected a regular PostgreSQL HBA configuration file.'
[[ $("${psql[@]}" -qAtc 'SELECT count(*) FROM pg_hba_file_rules WHERE error IS NOT NULL') == 0 ]] ||
    fail 'Resolve the existing PostgreSQL HBA configuration errors first.'

if ! getent passwd "$account" >/dev/null; then
    useradd --system --user-group --no-create-home --home-dir "$account_home" --shell /usr/sbin/nologin "$account"
fi
[[ $(getent passwd "$account" | cut -d: -f6-7) == "$account_home:/usr/sbin/nologin" &&
    $(id -u "$account") != 0 && $(id -Gn "$account") == "$account" &&
    $(passwd -S "$account" | awk '{print $2}') == L ]] || fail 'Existing SSH account is not a dedicated, locked account.'
[[ ! -L $account_home ]] || fail "Unexpected symlink at $account_home."
install -d -o root -g root -m 0755 "$account_home"

cat > "$work/sshd.conf" <<'EOF'
# Managed by setup-refresh-access.sh.
Match User supplierdb-refresh
    AuthenticationMethods publickey
    PubkeyAuthentication yes
    PubkeyAcceptedAlgorithms ssh-ed25519
    AuthorizedKeysFile /etc/ssh/supplierdb-refresh.authorized_keys
    AuthorizedKeysCommand none
    TrustedUserCAKeys none
    PasswordAuthentication no
    KbdInteractiveAuthentication no
    AllowTcpForwarding local
    PermitOpen 127.0.0.1:5432
    PermitListen none
    AllowStreamLocalForwarding no
    AllowAgentForwarding no
    X11Forwarding no
    MaxSessions 0
    PermitTTY no
    PermitTunnel no
    PermitUserRC no
Match all
EOF
if [[ -e $ssh_config || -L $ssh_config ]]; then
    [[ -f $ssh_config && ! -L $ssh_config ]] && cmp -s "$work/sshd.conf" "$ssh_config" ||
        fail "Unexpected SSH configuration at $ssh_config."
else
    install -o root -g root -m 0644 "$work/sshd.conf" "$ssh_config"
    ssh_added=true
fi
/usr/sbin/sshd -t
/usr/sbin/sshd -T > "$work/sshd.after"
cmp -s "$work/sshd.before" "$work/sshd.after" || fail 'The SSH change would affect global settings.'
/usr/sbin/sshd -T -C "user=$account,host=localhost,addr=198.51.100.1,laddr=192.0.2.1,lport=22" > "$work/sshd.user"
for setting in 'authenticationmethods publickey' 'pubkeyauthentication yes' 'pubkeyacceptedalgorithms ssh-ed25519' \
    "authorizedkeysfile $authorized_keys" 'authorizedkeyscommand none' 'trustedusercakeys none' \
    'passwordauthentication no' 'kbdinteractiveauthentication no' 'allowtcpforwarding local' \
    'permitopen 127.0.0.1:5432' 'permitlisten none' 'allowstreamlocalforwarding no' 'allowagentforwarding no' \
    'x11forwarding no' 'maxsessions 0' 'permittty no' 'permittunnel no' 'permituserrc no' 'disableforwarding no'; do
    grep -Fxiq "$setting" "$work/sshd.user" || fail "Unexpected effective SSH setting: $setting."
done

key_options='restrict,port-forwarding,permitopen="127.0.0.1:5432"'
if [[ -e $authorized_keys || -L $authorized_keys ]]; then
    [[ -f $authorized_keys && ! -L $authorized_keys && $(stat -c '%u:%a' "$authorized_keys") == 0:644 &&
        $(wc -l < "$authorized_keys") -eq 1 ]] && grep -Fq "$key_options ssh-ed25519 " "$authorized_keys" ||
        fail "Unexpected authorized-keys file at $authorized_keys."
    cp -p -- "$authorized_keys" "$work/key.original"
fi

cat > "$work/hba.prefix" <<'EOF'
# BEGIN supplierdb-refresh
host    emag         supplierdb_refresh    127.0.0.1/32    scram-sha-256
host    all          supplierdb_refresh    0.0.0.0/0      reject
host    all          supplierdb_refresh    ::/0           reject
local   all          supplierdb_refresh                   reject
# END supplierdb-refresh
EOF
if grep -Fxq '# BEGIN supplierdb-refresh' "$hba"; then
    cp -- "$hba" "$work/hba.expected"
    head -n 6 "$work/hba.expected" | cmp -s "$work/hba.prefix" - || fail 'The managed HBA rules must be first and match the original settings.'
else
    cp -p -- "$hba" "$work/hba.original"
    cat "$work/hba.prefix" "$work/hba.original" > "$work/hba.expected"
    pending_hba=$(mktemp "${hba}.XXXXXX")
    chown --reference="$hba" "$pending_hba"
    chmod --reference="$hba" "$pending_hba"
    cat "$work/hba.expected" > "$pending_hba"
    [[ -f $hba && ! -L $hba ]] && cmp -s "$work/hba.original" "$hba" || fail 'The HBA changed while preparing the refresh rules.'
    mv -T -- "$pending_hba" "$hba"
    hba_dirty=true
fi
[[ $("${psql[@]}" -qAtc 'SELECT count(*) FROM pg_hba_file_rules WHERE error IS NOT NULL') == 0 ]] || fail 'PostgreSQL rejected the HBA addition.'
cmp -s "$work/hba.expected" "$hba" || fail 'The HBA changed while validating the refresh rules.'

# Once validated, the restrictive rules stay on disk even if a later step fails.
hba_dirty=false
before_reload=$("${psql[@]}" -qAtc 'SELECT pg_conf_load_time()')
[[ $("${psql[@]}" -qAtc 'SELECT pg_reload_conf()') == t ]] || fail 'Could not request the PostgreSQL configuration reload.'
for ((attempt = 0; attempt < 30; attempt++)); do
    now_loaded=$("${psql[@]}" -qAtc 'SELECT pg_conf_load_time()')
    if [[ -n $now_loaded && $now_loaded != "$before_reload" ]]; then
        break
    fi
    sleep 0.1
done
((attempt < 30)) || fail 'Could not verify the PostgreSQL configuration reload.'

printf '%s %s\n' "$key_options" "$key_line" > "$work/authorized_keys"
pending_key=$(mktemp "${authorized_keys}.XXXXXX")
install -o root -g root -m 0644 "$work/authorized_keys" "$pending_key"
mv -T -- "$pending_key" "$authorized_keys"
key_changed=true
if systemctl is-active --quiet ssh.service; then
    systemctl reload ssh.service
fi
[[ -f $hba && ! -L $hba ]] && cmp -s "$work/hba.expected" "$hba" || fail 'The HBA changed before activating the database login.'

# The database transaction is the final durable step. Its outcome can be
# uncertain if interrupted, so retain every verified access restriction.
ssh_added=false
key_changed=false

{
    printf "\\\\set scram_verifier '%s'\n" "$verifier"
    cat <<'SQL'
BEGIN;
SET LOCAL log_statement = 'none';
SET LOCAL log_min_duration_statement = -1;

DO $provision$
DECLARE refresh_oid oid;
BEGIN
    SELECT oid INTO refresh_oid FROM pg_catalog.pg_roles WHERE rolname = 'supplierdb_refresh';
    IF refresh_oid IS NULL THEN
        CREATE ROLE supplierdb_refresh NOLOGIN NOINHERIT;
    ELSIF EXISTS (SELECT FROM pg_catalog.pg_roles WHERE oid = refresh_oid
        AND (rolsuper OR rolinherit OR rolcreatedb OR rolcreaterole OR rolreplication OR rolbypassrls))
        OR EXISTS (SELECT FROM pg_catalog.pg_auth_members WHERE member = refresh_oid OR roleid = refresh_oid)
        OR EXISTS (SELECT FROM pg_catalog.pg_shdepend
            WHERE refclassid = 'pg_catalog.pg_authid'::regclass AND refobjid = refresh_oid AND deptype = 'o') THEN
        RAISE EXCEPTION 'Existing supplierdb_refresh role is not a dedicated unprivileged role';
    END IF;

    IF pg_catalog.has_database_privilege('supplierdb_refresh', 'emag', 'CREATE')
        OR pg_catalog.has_schema_privilege('supplierdb_refresh', 'public', 'CREATE')
        OR EXISTS (SELECT FROM pg_catalog.pg_class WHERE relnamespace = 'public'::regnamespace
            AND CASE WHEN relkind = 'S' THEN pg_catalog.has_sequence_privilege('supplierdb_refresh', oid, 'USAGE,UPDATE')
                WHEN relkind IN ('r', 'p', 'v', 'm', 'f') THEN pg_catalog.has_table_privilege(
                    'supplierdb_refresh', oid, 'INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER,MAINTAIN')
                ELSE false END) THEN
        RAISE EXCEPTION 'supplierdb_refresh has existing write grants in emag';
    END IF;
END
$provision$;

GRANT CONNECT ON DATABASE emag TO supplierdb_refresh;
GRANT USAGE ON SCHEMA public TO supplierdb_refresh;
SELECT pg_catalog.format('GRANT SELECT ON %s %I.%I TO supplierdb_refresh',
    CASE c.relkind WHEN 'S' THEN 'SEQUENCE' ELSE 'TABLE' END, n.nspname, c.relname)
FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
WHERE n.nspname = 'public' AND c.relowner = 'supplierdb'::regrole AND c.relkind IN ('r', 'p', 'v', 'm', 'f', 'S')
\gexec
ALTER DEFAULT PRIVILEGES FOR ROLE supplierdb IN SCHEMA public GRANT SELECT ON TABLES TO supplierdb_refresh;
ALTER DEFAULT PRIVILEGES FOR ROLE supplierdb IN SCHEMA public GRANT SELECT ON SEQUENCES TO supplierdb_refresh;
ALTER ROLE supplierdb_refresh IN DATABASE emag SET default_transaction_read_only = on;
ALTER ROLE supplierdb_refresh LOGIN PASSWORD :'scram_verifier';
SELECT (rolpassword = :'scram_verifier') AS verifier_stored
FROM pg_catalog.pg_authid WHERE rolname = 'supplierdb_refresh'
\gset
\if :verifier_stored
COMMIT;
\else
DO $$ BEGIN RAISE EXCEPTION 'PostgreSQL rejected the supplied SCRAM verifier'; END $$;
\endif
SQL
} | "${psql[@]}" --quiet --file=- >/dev/null
unset verifier
printf 'Refresh access is ready for %s and supplierdb_refresh.\n' "$account"
