#!/usr/bin/env bash
# Local operator entry point, also used by the DeployToVps IntelliJ configuration.
set -euo pipefail
umask 077

fail() { printf '%s\n' "$*" >&2; exit 1; }
case "$#:$*" in
    0:) preview=false ;;
    1:--check) preview=true ;;
    1:--help) echo 'Deploy committed HEAD to SiteBunker. Use --check to preview without deploying.'; exit 0 ;;
    *) fail 'Usage: deploy-to-vps.sh [--check | --help]' ;;
esac

script_dir=$(cd "$(dirname "$0")" && pwd)
repo=$(git rev-parse --show-toplevel) || fail 'Run DeployToVps from the supplierDB checkout.'
cd "$repo"
source_sha=$(git rev-parse --verify HEAD^{commit})
if [[ -n $(git status --porcelain --untracked-files=normal) ]]; then
    if [[ $preview == false ]]; then
        fail 'You have uncommitted changes. Commit the changes you want to send, then run DeployToVps again.'
    fi
    echo 'Preview uses committed HEAD. The working tree has uncommitted changes.'
fi

ssh_options=(-T -o BatchMode=yes -o StrictHostKeyChecking=yes -o UpdateHostKeys=no
    -o ClearAllForwardings=yes -o ConnectTimeout=10 -o ServerAliveInterval=20 -o ServerAliveCountMax=3)
# ssh passes one command to the login shell. Quote the fixed helper as one POSIX shell argument.
# Operation names below are constants; revision arguments are validated Git object IDs.
quoted_helper=$(sed "s/'/'\\\\''/g" "$script_dir/debian/promote-vps-release.sh")
remote() {
    ssh "${ssh_options[@]}" supplierdb-deploy "sudo -n /bin/bash -c '$quoted_helper' -- $*"
}
echo 'Checking the current SiteBunker release...'
live=$(remote inspect </dev/null) || fail 'Could not inspect the VPS. Check the supplierdb-deploy SSH alias and service status.'
[[ $live =~ ^[0-9a-f]{40}$ && $source_sha =~ ^[0-9a-f]{40}$ ]] || fail 'Expected full Git commit IDs.'
printf 'Running on VPS: %s\nLocal commit:   %s\n' "$live" "$source_sha"

tmp=$(mktemp -d)
trap 'rm -rf -- "$tmp"' EXIT
scratch="$tmp/repo.git"
git clone --quiet --shared --bare -- "$repo" "$scratch"
release_git() { git -C "$scratch" "$@"; }
if ! release_git cat-file -e "$live^{commit}" 2>/dev/null; then
    echo 'Fetching the running commit from the service checkout.'
    release_git -c "core.sshCommand=ssh ${ssh_options[*]}" fetch --quiet --no-tags \
        --upload-pack='sudo -n -u supplierdb git-upload-pack' \
        supplierdb-deploy:/var/lib/supplierdb/app "$live"
fi

check_public_health() {
    local response
    response=$(curl -q --silent --show-error --fail --max-time 10 --retry 2 \
        --proto '=https' https://server.sellfusion.ro/health)
    [[ $response == ok ]] || fail 'Unexpected public HTTPS health response. Check the running service.'
}
already_deployed() {
    check_public_health
    echo 'This source revision is already deployed. Production is healthy.'
    exit 0
}
if release_git merge-base --is-ancestor "$source_sha" "$live"; then
    already_deployed
fi
if release_git merge-base --is-ancestor "$live" "$source_sha"; then
    target=$source_sha
else
    # A previous release records exactly which source revision was last promoted. Applying its
    # net changes onto live preserves production-only files and skips pre-existing source history.
    provenance=$(release_git show -s --format=%B "$live" | sed '/^[[:space:]]*$/d' | tail -n 1)
    base=$(printf '%s\n' "$provenance" | sed -nE \
        -e 's/^SupplierDB-Source: ([0-9a-f]{40})$/\1/p' \
        -e 's/^\(cherry picked from commit ([0-9a-f]{40})\)$/\1/p')
    if [[ -z $base ]] || ! release_git merge-base --is-ancestor "$base" "$source_sha"; then
        fail "Cannot identify a shared deployment baseline. Integrate your changes on a branch based on the running commit $live, then run DeployToVps from that branch."
    fi
    if [[ $base == "$source_sha" ]]; then already_deployed; fi
    if ! release_git merge-tree --write-tree --name-only --merge-base="$base" "$live" "$source_sha" > "$tmp/merge"; then
        tail -n +2 "$tmp/merge" >&2
        fail "Cannot merge these changes into the running release. Resolve them on a local branch based on $live and retry."
    fi
    tree=$(head -n 1 "$tmp/merge")
    target=$(release_git commit-tree "$tree" -p "$live" -m "Deploy $(git log -1 --format=%s "$source_sha")" \
        -m "SupplierDB-Source: $source_sha")
fi
release_git diff --stat "$live" "$target"
if [[ $preview == true ]]; then
    echo 'Preview complete. Run DeployToVps without --check to promote these changes.'
    exit 0
fi

# Preserve the exact build in the local repository, even if the SSH response is lost.
release_git update-ref refs/heads/supplierdb-deploy "$target"
git fetch --quiet --no-tags --no-write-fetch-head "$scratch" \
    "refs/heads/supplierdb-deploy:refs/supplierdb/releases/$target"
release_git bundle create "$tmp/release.bundle" "$live..refs/heads/supplierdb-deploy"
printf 'Sending release %s and waiting for the VPS to restart and pass its health checks.\n' "$target"
remote deploy "$live" "$target" < "$tmp/release.bundle"
check_public_health
echo "Deployed $target. Public HTTPS health check passed."
