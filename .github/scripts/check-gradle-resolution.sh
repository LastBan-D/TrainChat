#!/usr/bin/env bash
set -euo pipefail

log="$(mktemp)"
trap 'rm -f -- "$log"' EXIT

for attempt in 1 2 3; do
    args=(help --no-daemon --no-configuration-cache --console=plain)
    if (( attempt > 1 )); then
        args+=(--refresh-dependencies --info)
    fi
    if bash ./gradlew "${args[@]}" 2>&1 | tee "$log"; then
        exit 0
    fi

    if (( attempt == 3 )) || ! grep -Eq 'Plugin .* was not found|Could not (resolve|download|get resource)|Read timed out' "$log"; then
        exit 1
    fi
    sleep "$((attempt * 5))"
done
