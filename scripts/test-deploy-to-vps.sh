#!/usr/bin/env bash
# Offline deployment scenarios. All application and production refs live under a temporary directory.
set -euo pipefail

driver="$(cd "$(dirname "$0")" && pwd)/deploy-to-vps.sh"
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
export GIT_CONFIG_GLOBAL=/dev/null GIT_CONFIG_NOSYSTEM=1
export GIT_AUTHOR_NAME="Deploy test" GIT_AUTHOR_EMAIL="deploy@example.invalid"
export GIT_COMMITTER_NAME="$GIT_AUTHOR_NAME" GIT_COMMITTER_EMAIL="$GIT_AUTHOR_EMAIL"
export MOCK_PRODUCTION="$work/production.git" MOCK_DEPLOYS="$work/deploys"
src="$work/source"
operator="$work/operator"
mkdir "$work/bin"
touch "$MOCK_DEPLOYS"
cat > "$work/bin/ssh" <<'STUB'
#!/usr/bin/env bash
set -euo pipefail
[[ " $* " == *" supplierdb-deploy "* ]] || exit 81
command=${!#}
if [[ "$command" == *" inspect" ]]; then
    git --git-dir="$MOCK_PRODUCTION" rev-parse refs/heads/live
elif [[ "$command" =~ [[:space:]]deploy[[:space:]]([a-f0-9]{40})[[:space:]]([a-f0-9]{40})$ ]]; then
    prior=${BASH_REMATCH[1]} target=${BASH_REMATCH[2]}
    bundle="$MOCK_PRODUCTION/incoming.bundle"
    cat > "$bundle"
    [[ "$(git bundle list-heads "$bundle" refs/heads/supplierdb-deploy)" == "$target refs/heads/supplierdb-deploy" ]]
    git --git-dir="$MOCK_PRODUCTION" fetch -q "$bundle" refs/heads/supplierdb-deploy
    git --git-dir="$MOCK_PRODUCTION" merge-base --is-ancestor "$prior" "$target"
    git --git-dir="$MOCK_PRODUCTION" update-ref refs/heads/live "$target" "$prior"
    echo "$target" >> "$MOCK_DEPLOYS"
else
    echo "Unexpected deploy command: $command" >&2
    exit 82
fi
STUB
cat > "$work/bin/curl" <<'STUB'
#!/usr/bin/env bash
printf 'ok'
STUB
chmod +x "$work/bin/ssh" "$work/bin/curl"
export PATH="$work/bin:$PATH"

fail() { echo "$*" >&2; exit 1; }
live() { git --git-dir="$MOCK_PRODUCTION" rev-parse refs/heads/live; }
deploy() { (cd "$src" && bash "$driver" "$@") > "$work/last-run.log" 2>&1; }
expect_success() { deploy "$@" || { cat "$work/last-run.log" >&2; fail "Expected deployment command to succeed"; }; }
deployed() { [[ "$(wc -l < "$MOCK_DEPLOYS" | tr -d '[:space:]')" == "$1" ]] || fail "Expected $1 deployments"; }

commit_file() {
    printf '%s\n' "$3" > "$1/$2"
    git -C "$1" add -- "$2"
    git -C "$1" commit -qm "Set $2 to $3"
}

expect_refusal() {
    local prior refs
    prior=$(live)
    refs=$(git -C "$src" show-ref)
    if deploy; then fail "Expected refusal: $1"; fi
    [[ "$(live)" == "$prior" && "$(git -C "$src" show-ref)" == "$refs" ]] || fail "Refs changed after $1"
}

git init -q --bare "$MOCK_PRODUCTION"
git init -q -b master "$src"
commit_file "$src" settings base
base=$(git -C "$src" rev-parse HEAD)
git -C "$src" push -q "$MOCK_PRODUCTION" HEAD:refs/heads/live
commit_file "$src" feature first
expect_success --check
deployed 0
expect_success
[[ "$(live)" == "$(git -C "$src" rev-parse HEAD)" ]] || fail "Expected an exact fast-forward"
expect_success
deployed 1

# Give production a private setting and only a cherry-pick of the source anchor.
git clone -q "$src" "$operator"
git -C "$operator" checkout -q --detach "$base"
commit_file "$operator" settings production-only
commit_file "$src" anchor anchored
anchor=$(git -C "$src" rev-parse HEAD)
git -C "$operator" fetch -q "$src" HEAD
git -C "$operator" cherry-pick -x "$anchor" > /dev/null
git -C "$operator" push -q --force "$MOCK_PRODUCTION" HEAD:refs/heads/live
git -C "$src" fetch -q "$MOCK_PRODUCTION" refs/heads/live:refs/heads/test-production
commit_file "$src" change later
expect_success
merged=$(live)
[[ "$(git --git-dir="$MOCK_PRODUCTION" show "$merged:settings")" == production-only ]] || fail "Lost production edit"
[[ "$(git --git-dir="$MOCK_PRODUCTION" show "$merged:change")" == later ]] || fail "Missing source change"
if git --git-dir="$MOCK_PRODUCTION" cat-file -e "$merged:feature" 2>/dev/null; then fail "Replayed pre-anchor history"; fi
expect_success
deployed 2
commit_file "$src" change next
expect_success
[[ "$(git --git-dir="$MOCK_PRODUCTION" show "$(live):change")" == next ]] || fail "Missing the next source change"
expect_success
deployed 3

commit_file "$src" change later-again
echo dirty >> "$src/change"
expect_refusal "dirty source"
git -C "$src" restore -- change
commit_file "$src" settings conflicting
expect_refusal "conflicting settings"
[[ -z "$(git -C "$src" status --porcelain)" ]] || fail "Deployment conflict touched the caller checkout"

# A divergent live tip without a recognized source marker cannot supply a merge base.
commit_file "$operator" unknown manual
git -C "$operator" push -q --force "$MOCK_PRODUCTION" HEAD:refs/heads/live
git -C "$src" fetch -q "$MOCK_PRODUCTION" +refs/heads/live:refs/heads/test-production
expect_refusal "unrecognized divergence"
tree=$(git -C "$operator" rev-parse 'HEAD^{tree}')
unrelated=$(git -C "$operator" commit-tree "$tree" -m 'Unrelated production history')
git -C "$operator" push -q --force "$MOCK_PRODUCTION" "$unrelated":refs/heads/live
git -C "$src" fetch -q "$MOCK_PRODUCTION" +refs/heads/live:refs/heads/test-production
expect_refusal "unrelated history"
deployed 3
echo "Offline deployment scenarios passed."
