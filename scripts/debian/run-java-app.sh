#!/bin/bash
set -euo pipefail
umask 027

prepare_only=false
offline=${SUPPLIERDB_OFFLINE:-false}
for argument in "$@"; do
    case "$argument" in
        --prepare) prepare_only=true ;;
        --offline) offline=true ;;
        --help)
            printf 'Usage: %s [--prepare] [--offline]\n' "${0##*/}"
            exit 0
            ;;
        *) printf 'Unknown argument: %s\n' "$argument" >&2; exit 2 ;;
    esac
done

log() {
    local timestamp
    timestamp=$(date '+%Y-%m-%dT%H:%M:%S%z')
    if [[ -n "${supervisor_log:-}" ]]; then
        printf '[%s] %s\n' "$timestamp" "$*" >> "$supervisor_log"
    fi
    printf '[%s] %s\n' "$timestamp" "$*"
}

fail() {
    log "$*" >&2
    exit 1
}

[[ "$offline" == true || "$offline" == false ]] || fail 'SUPPLIERDB_OFFLINE must be true or false.'

app_home=${SUPPLIERDB_HOME:-/var/lib/supplierdb}
app_dir="$app_home/app"
releases_dir="$app_home/releases"
last_started_file="$releases_dir/.last-started"
ads_cache="$app_home/AdsJSON"
repository_url=${APP_REPOSITORY_URL:-https://github.com/ionOprita/supplierDB.git}
pin=${APP_REF:-}
export HOME="$app_home"
export LOG_DIRECTORY=${LOG_DIRECTORY:-/var/log/supplierdb}
export PLAYWRIGHT_BROWSERS_PATH=${PLAYWRIGHT_BROWSERS_PATH:-/var/cache/supplierdb/browsers}
export TMPDIR="$app_home/tmp"
export GIT_TERMINAL_PROMPT=0

mkdir -p "$releases_dir" "$ads_cache" "$app_home/.m2" "$TMPDIR" \
    "$LOG_DIRECTORY" "$PLAYWRIGHT_BROWSERS_PATH"

# Keep the lock while the service runs, including a manually started instance.
exec 9>"$releases_dir/.launch.lock"
flock --nonblock 9 || fail 'Another supplierDB instance is running or preparing a release.'
supervisor_log="$LOG_DIRECTORY/supervisor.log"

if [[ -z "${JAVA_HOME:-}" ]]; then
    architecture=$(dpkg --print-architecture)
    JAVA_HOME="/usr/lib/jvm/java-25-openjdk-$architecture"
    if [[ ! -x "$JAVA_HOME/bin/java" ]]; then
        JAVA_HOME="/usr/lib/jvm/temurin-25-jdk-$architecture"
    fi
fi
jvm_properties=$("$JAVA_HOME/bin/java" -XshowSettings:properties -version 2>&1) || fail "Cannot run Java from $JAVA_HOME."
if ! grep -Eq '^[[:space:]]*java\.specification\.version = 25$' <<< "$jvm_properties"; then
    fail "Java 25 is required. Check JAVA_HOME ($JAVA_HOME)."
fi
export JAVA_HOME
export JAVA_TOOL_OPTIONS="${JAVA_TOOL_OPTIONS:+$JAVA_TOOL_OPTIONS }-Duser.home=\"$app_home\" -Djava.io.tmpdir=\"$TMPDIR\" -Duser.timezone=Europe/Bucharest"
maven=(mvn --batch-mode --no-transfer-progress "-Dmaven.repo.local=$app_home/.m2/repository")
playwright=(-Dexec.mainClass=com.microsoft.playwright.CLI)

is_commit_id() {
    [[ "$1" =~ ^[[:xdigit:]]{40}$ ]]
}

if [[ -n "$pin" ]]; then
    is_commit_id "$pin" || fail 'APP_REF must be a full 40-character Git commit SHA.'
    pin=$(printf '%s' "$pin" | tr 'ABCDEF' 'abcdef')
fi

if [[ ! -e "$app_dir/.git" ]]; then
    [[ "$offline" == false ]] || fail 'An existing application checkout is required in offline mode.'
    log 'Cloning the supplierDB repository.'
    git clone --branch master --single-branch -- "$repository_url" "$app_dir"
fi
git -C "$app_dir" rev-parse --is-inside-work-tree >/dev/null

last_started=
if [[ -e "$last_started_file" ]]; then
    IFS= read -r last_started < "$last_started_file" || fail 'Cannot read the last started revision.'
    is_commit_id "$last_started" || fail 'Invalid last started revision.'
    git -C "$app_dir" cat-file -e "$last_started^{commit}" || fail 'Cannot verify the last started revision.'
fi

commit_at() {
    git -C "$app_dir" rev-parse --verify --quiet "$1^{commit}"
}

if [[ -n "$pin" ]]; then
    if ! revision=$(commit_at "$pin"); then
        [[ "$offline" == false ]] || fail "APP_REF $pin is missing from the local checkout."
        git -C "$app_dir" fetch --no-tags origin "$pin" || fail "Could not fetch APP_REF $pin."
        revision=$(commit_at "$pin") || fail "APP_REF $pin is unavailable."
    fi
    [[ "$revision" == "$pin" ]] || fail "APP_REF $pin is not a Git commit."
else
    if [[ "$offline" == false ]] && ! git -C "$app_dir" fetch --no-tags origin \
        refs/heads/master:refs/remotes/origin/master; then
        [[ "$prepare_only" == false && -n "$last_started" ]] || fail 'Could not fetch origin/master.'
        log "Git fetch failed. Using the cached build of $last_started if available."
        offline=true
        revision=$last_started
    else
        revision=$(commit_at refs/remotes/origin/master) || fail 'origin/master is unavailable.'
    fi
fi

if [[ -n "$last_started" ]] && ! git -C "$app_dir" merge-base --is-ancestor "$last_started" "$revision"; then
    fail "Revision $revision does not descend from $last_started. Refusing to start against a potentially newer database."
fi

release_ready() {
    local release="$releases_dir/$1"
    local browser_executable

    [[ -f "$release/target/classes/ro/sellfluence/app/Server.class" ]] || return 1
    [[ -f "$release/target/.supplierdb-browser" ]] || return 1
    IFS= read -r browser_executable < "$release/target/.supplierdb-browser" || return 1
    [[ "$browser_executable" == "$PLAYWRIGHT_BROWSERS_PATH"/chromium-* && -x "$browser_executable" ]]
}

checkout_ready() {
    local revision=$1
    local release="$releases_dir/$revision"
    local untracked

    [[ -d "$release" && ! -L "$release" && -f "$release/.git" ]] || return 1
    [[ "$(git -C "$release" rev-parse HEAD)" == "$revision" ]] || return 1
    git -C "$release" diff --quiet HEAD -- || return 1
    untracked=$(git -C "$release" ls-files --others --exclude-standard -- . ':(exclude)AdsJSON') || return 1
    [[ -z "$untracked" && -L "$release/AdsJSON" && "$(readlink "$release/AdsJSON")" == "$ads_cache" ]]
}

prepare_release() (
    local revision=$1
    local release="$releases_dir/$revision"
    local browser_plan browser_dir chrome tracked_ads

    if [[ ! -e "$release" ]]; then
        git -C "$app_dir" worktree add --detach "$release" "$revision" || return 1
    fi
    cd "$release" || return 1

    tracked_ads=$(git ls-files -- AdsJSON) || return 1
    if [[ -n "$tracked_ads" ]]; then
        log "Git revision $revision tracks AdsJSON, which is reserved for the live cache."
        return 1
    fi
    if [[ ! -e AdsJSON && ! -L AdsJSON ]]; then
        ln -s "$ads_cache" AdsJSON || return 1
    fi
    checkout_ready "$revision" || return 1

    log "Building revision $revision."
    "${maven[@]}" clean process-classes 2>&1 | tee -a "$supervisor_log" || return 1

    # Record the exact browser for this Playwright version so offline restarts can verify it.
    browser_plan=$("${maven[@]}" "${playwright[@]}" '-Dexec.args=install --dry-run chromium' exec:java) || return 1
    browser_dir=$(sed -n 's/^[[:space:]]*Install location:[[:space:]]*//p' <<< "$browser_plan" \
        | awk -v prefix="$PLAYWRIGHT_BROWSERS_PATH/chromium-" 'index($0, prefix) == 1 {print; exit}') || return 1
    [[ -n "$browser_dir" ]] || return 1

    log "Installing the matching Playwright Chromium for $revision."
    PLAYWRIGHT_SKIP_BROWSER_GC=1 "${maven[@]}" --offline "${playwright[@]}" '-Dexec.args=install chromium' exec:java \
        2>&1 | tee -a "$supervisor_log" || return 1
    for chrome in "$browser_dir"/chrome-linux*/chrome; do
        if [[ -x "$chrome" ]]; then
            printf '%s\n' "$chrome" > target/.supplierdb-browser || return 1
            return 0
        fi
    done
    log "Chromium executable is missing under $browser_dir."
    return 1
)

if ! checkout_ready "$revision" || ! release_ready "$revision"; then
    if [[ "$offline" == false ]] && prepare_release "$revision" && release_ready "$revision"; then
        log "Prepared release $revision."
    elif [[ "$prepare_only" == false && -z "$pin" && -n "$last_started" && "$revision" != "$last_started" ]] \
        && checkout_ready "$last_started" && release_ready "$last_started"; then
        log "Release $revision is unavailable. Falling back to the last started revision $last_started."
        revision=$last_started
    else
        fail "No prepared build is available for $revision."
    fi
fi

if [[ "$prepare_only" == true ]]; then
    log "Release $revision is ready."
    exit 0
fi

cd "$releases_dir/$revision"
command -v xvfb-run >/dev/null || fail 'xvfb-run is required to start the server.'

# Startup may migrate PostgreSQL before HTTP is available. Never fall back past this point.
printf '%s\n' "$revision" > "$last_started_file.tmp"
mv -f -- "$last_started_file.tmp" "$last_started_file"
log "Starting supplierDB revision $revision."
export PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD=1
exec xvfb-run -a "${maven[@]}" --offline exec:java
