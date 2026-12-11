#!/bin/bash
# Invoked as root by DeployToVps over SSH. Only the bundle is sent on stdin.
set -euo pipefail
umask 077

config=/etc/supplierdb/supplierdb.conf
app_home=/var/lib/supplierdb
releases_dir=$app_home/releases
marker=$releases_dir/.last-started
checkout=$app_home/app
release_limit=30
unit=supplierdb.service
hostname=server.sellfusion.ro
source_ref=refs/heads/supplierdb-deploy

log() { printf '%s\n' "$*" >&2; }
fail() { log "$*"; exit 1; }
sha() { [[ $1 =~ ^[0-9a-fA-F]{40}$ ]]; }
lower_sha() { printf '%s\n' "$1" | tr 'A-F' 'a-f'; }
repo_git() { runuser -u supplierdb -- git -C "$checkout" "$@"; }

read_pin() {
    # Never source the deployment configuration or print its other settings.
    awk '/^APP_REF=/ { n++; value=substr($0,9) } END { if (n != 1) exit 1; print value }' "$config"
}

read_marker() {
    local value
    value=$(cat -- "$marker") && sha "$value" || return 1
    lower_sha "$value"
}

healthy() {
    local result
    systemctl is-active --quiet "$unit" || return 1
    result=$(curl -q --silent --fail --noproxy '*' --proto '=https' --max-time 4 \
        --resolve "$hostname:443:127.0.0.1" --write-out ' %{response_code}' "https://$hostname/health") || return 1
    [[ $result == 'ok 200' ]]
}

inspect() {
    local current pin
    current=$(read_marker) || fail 'Cannot determine the last started release.'
    pin=$(read_pin) && sha "$pin" && [[ $(lower_sha "$pin") == "$current" ]] || fail 'APP_REF does not match the running release marker.'
    repo_git cat-file -e "$current^{commit}" || fail 'The marked release is missing from the server Git checkout.'
    healthy || fail 'Production service or HTTPS health check is unavailable.'
    printf '%s\n' "$current"
}

remove_release() {
    local release=$1 excludes_file=$2 changes
    if [[ -e "$release/AdsJSON" || -L "$release/AdsJSON" ]]; then
        [[ -L "$release/AdsJSON" && $(readlink -- "$release/AdsJSON") == "$app_home/AdsJSON" ]] || return 1
    fi

    # Preserve local changes and ignored operator files outside Maven's build output.
    changes=$(repo_git -C "$release" status --porcelain --ignored --untracked-files=normal |
        sed -e '/^!! target\/$/d' -e '/^?? AdsJSON$/d' -e '/^!! AdsJSON$/d') || return 1
    [[ -z $changes ]] || return 1
    repo_git -c "core.excludesFile=$excludes_file" worktree remove -- "$release"
}

prune_releases() {
    local active=$1 previous=$2 worktrees ordered release modified entry revision remaining pin
    local excludes_file=$scratch/release-excludes

    # Only consider registered detached worktrees at the launcher's exact SHA paths.
    worktrees=$(repo_git worktree list --porcelain |
        awk -v root="$releases_dir" '
            /^worktree / { path = substr($0, 10); revision = "" }
            /^HEAD / { revision = $2 }
            /^detached$/ && revision ~ /^[0-9a-f]+$/ && length(revision) == 40 && path == root "/" revision { print path }
        ') || return 1
    ordered=$(
        while IFS= read -r release; do
            [[ -d $release && ! -L $release && -f $release/.git && ! -L $release/.git ]] || continue
            # The linked worktree's .git file records when the release was created.
            modified=$(TZ=UTC0 stat -c '%y' -- "$release/.git") || exit 1
            printf '%s\t%s\n' "$modified" "$release"
        done <<< "$worktrees" | LC_ALL=C sort
    ) || return 1
    [[ -n $ordered ]] || return 0
    remaining=$(wc -l <<< "$ordered") || return 1
    (( remaining > release_limit )) || return 0

    # Git ignores the expected cache link during removal without requiring --force.
    printf '/AdsJSON\n' > "$excludes_file" && chmod 0644 "$excludes_file" || return 1
    while IFS= read -r entry; do
        (( remaining > release_limit )) || break
        release=${entry#*$'\t'}
        revision=${release##*/}
        [[ $revision != "$active" && $revision != "$previous" ]] || continue
        pin=$(read_pin) && sha "$pin" && [[ $(lower_sha "$pin") == "$active" && $(read_marker) == "$active" ]] || return 1
        if remove_release "$release" "$excludes_file"; then
            log "Pruned cached release $revision."
            remaining=$((remaining - 1))
        else
            log "Skipping cached release $revision because its worktree could not be safely removed."
        fi
    done <<< "$ordered"
    (( remaining <= release_limit ))
}

finish_deployment() {
    log "$1"
    prune_releases "$target" "$expected" || log "Warning: could not finish pruning cached releases to $release_limit."
    exit 0
}

[[ $EUID == 0 ]] || fail 'VPS promotion requires sudo.'
[[ -f $config && ! -L $config && $(stat -c '%u' "$config") == 0 ]] || fail 'Expected a root-owned production configuration file.'
exec 9>/run/supplierdb-deploy.lock
flock -n 9 || fail 'Another deployment is in progress.'
if [[ $# == 1 && $1 == inspect ]]; then
    inspect
    exit 0
fi
[[ $# == 3 && $1 == deploy ]] || fail 'Expected inspect or deploy EXPECTED_SHA TARGET_SHA.'
sha "$2" && sha "$3" || fail 'Deployment revisions must be full hexadecimal commit IDs.'
expected=$(lower_sha "$2")
target=$(lower_sha "$3")
current=$(inspect) || exit 1
[[ $current == "$expected" || $current == "$target" ]] || fail "Production advanced to $current. Replan from that release."

scratch=$(mktemp -d /tmp/supplierdb-deploy.XXXXXXXX)
replacement=
cleanup() {
    if [[ -n $replacement ]]; then rm -f -- "$replacement"; fi
    rm -rf -- "$scratch"
}
trap cleanup EXIT
bundle=$scratch/release.bundle
cat > "$bundle"
chgrp supplierdb "$scratch" "$bundle"
chmod 0710 "$scratch"
chmod 0640 "$bundle"
advertised=$(repo_git bundle list-heads "$bundle") || fail 'Cannot read the release bundle.'
[[ $advertised == "$target $source_ref" ]] || fail 'The bundle must advertise only the requested deployment ref and target.'
repo_git bundle verify "$bundle" >/dev/null 2>&1 || fail 'The release bundle failed verification against the server checkout.'
repo_git bundle unbundle "$bundle" >/dev/null || fail 'Cannot import Git objects from the release bundle.'
[[ $(repo_git cat-file -t "$target") == commit ]] || fail 'The target is not a commit.'
repo_git merge-base --is-ancestor "$expected" "$target" || fail 'The target does not descend from the expected live release.'
durable_ref=refs/supplierdb/releases/$target
if existing=$(repo_git rev-parse --verify --quiet "$durable_ref"); then
    [[ $existing == "$target" ]] || fail 'An existing release ref points to a different commit.'
else
    repo_git update-ref --no-deref "$durable_ref" "$target" 0000000000000000000000000000000000000000
fi
if [[ $current == "$target" ]]; then
    finish_deployment "Release $target is already running and healthy."
fi

wait_for_idle() {
    local count previous= next_report=0
    while :; do
        count=$(timeout 10s runuser -u postgres -- psql -X -w -At --host /var/run/postgresql --port 5432 \
            -v ON_ERROR_STOP=1 -d emag -c 'SELECT count(*) FROM task_runs WHERE finished_at IS NULL') || fail 'Cannot check for active SupplierDB tasks.'
        [[ $count =~ ^[0-9]+$ ]] || fail 'Unexpected response checking active tasks.'
        [[ $count != 0 ]] || return 0
        if [[ $count != "$previous" || $SECONDS -ge $next_report ]]; then
            log "Waiting for $count active task(s) to finish."
            previous=$count
            next_report=$((SECONDS + 60))
        fi
        sleep 3
    done
}

replace_pin() {
    local before=$1 after=$2 pin
    cp -- "$config" "$scratch/config.before" || return 1
    # Compare against the actual spelling of the existing pin (hex may be uppercase).
    pin=$(read_pin) && sha "$pin" && [[ $(lower_sha "$pin") == "$before" ]] || return 1
    replacement=$(mktemp "${config}.XXXXXXXX") || return 1
    sed "s/^APP_REF=$pin\$/APP_REF=$after/" "$scratch/config.before" > "$replacement" || return 1
    grep -qx "APP_REF=$after" "$replacement" || return 1
    chown --reference="$config" "$replacement" && chmod --reference="$config" "$replacement" || return 1
    cmp -s -- "$scratch/config.before" "$config" || return 1
    mv -T -- "$replacement" "$config" || return 1
    replacement=
}

ready() {
    local revision=$1 deadline=$((SECONDS + $2))
    while (( SECONDS < deadline )); do
        if [[ $(read_marker) == "$revision" ]] && healthy; then return 0; fi
        # A failed build never reaches the launcher marker.
        if [[ $(systemctl show -p SubState --value "$unit") == auto-restart ]] ||
                systemctl is-failed --quiet "$unit"; then return 1; fi
        sleep 2
    done
    return 1
}

wait_for_idle
current=$(inspect) || exit 1
[[ $current == "$expected" ]] || fail "Production advanced to $current while waiting. The pin was not changed."
replace_pin "$expected" "$target" || fail 'Configuration changed or the pin could not be replaced. Inspect production.'
log "Restarting SupplierDB at $target."
if timeout 120s systemctl restart "$unit" && ready "$target" 600; then
    finish_deployment "Verified production release $target and HTTPS health."
fi

# The launcher marks a revision just before Java starts; migrations may already have run.
# Stop its restart loop before rechecking this boundary and making a pre-launch recovery.
[[ $(read_marker) == "$expected" && $(read_pin) == "$target" ]] ||
    fail "Could not verify $target. Production may already have started the target; inspect the service and marker. No rollback attempted."
log 'Target has not started. Stopping the launcher to verify whether the previous pin can be restored.'
timeout 120s systemctl stop "$unit" || fail 'Could not stop the launcher safely. Inspect production before retrying.'
if [[ $(read_marker) == "$target" && $(read_pin) == "$target" ]]; then
    timeout 120s systemctl start "$unit" || fail 'Target was marked during recovery. Its pin is retained. Inspect production.'
    if ready "$target" 120; then finish_deployment "Verified production release $target after restart."; fi
    fail 'Target was marked during recovery. Its pin is retained. Inspect production.'
fi
[[ $(read_marker) == "$expected" ]] && replace_pin "$target" "$expected" ||
    fail 'Release or configuration changed during recovery. Inspect the stopped service.'
timeout 120s systemctl start "$unit" && ready "$expected" 120 ||
    fail "Restored pin $expected but could not verify the previous service. Inspect production."
fail "Target $target did not start. Restored and verified previous release $expected."
