#!/bin/bash
set -u
export LC_ALL=C

postgres_ram_bytes() {
    local pids pid pss process_stat total=0 count=0
    pids=$(/usr/bin/pgrep -u "$EUID" -x postgres) || return 1
    while IFS= read -r pid; do
        if pss=$(/usr/bin/awk '
            $1 == "Pss:" && $2 ~ /^[0-9]+$/ && $3 == "kB" { print $2; found = 1; exit }
            END { if (!found) exit 1 }
        ' "/proc/$pid/smaps_rollup" 2>/dev/null); then
            total=$((total + pss * 1024))
            count=$((count + 1))
        # Short-lived backends can exit between pgrep and the read.
        elif { IFS= read -r process_stat < "/proc/$pid/stat"; } 2>/dev/null &&
                [[ $process_stat == "$pid (postgres) "* && $process_stat != "$pid (postgres) "[ZXx]" "* ]]; then
            printf 'Could not read proportional RAM for PostgreSQL PID %s.\n' "$pid" >&2
            return 1
        fi
    done <<< "$pids"
    (( count > 0 )) || return 1
    printf '%s\n' "$total"
}

if [[ ${1:-} == --memory ]]; then
    postgres_ram_bytes
    exit $?
fi

# The socket client supplies no input. Each probe has its own deadline and result.
if ! ram=$(/usr/bin/timeout -k 1s 8s "$0" --memory); then
    printf 'PostgreSQL proportional RAM is unavailable.\n' >&2
    ram=-
fi
directory=-
if usage=$(/usr/bin/timeout -k 1s 40s /usr/bin/du -s -B1 -- /var/lib/postgresql); then
    IFS=$'\t' read -r bytes path <<< "$usage"
    if [[ $bytes =~ ^[0-9]+$ && $path == /var/lib/postgresql ]]; then
        directory=$bytes
    fi
fi
if [[ $directory == - ]]; then
    printf 'Allocated size for /var/lib/postgresql is unavailable.\n' >&2
fi
printf '%s %s\n' "$ram" "$directory"
