#!/usr/bin/env bash
set -euo pipefail

cd -- "$(dirname -- "${BASH_SOURCE[0]}")"
run_dir="${TLC_WORK_DIR:-$PWD/.tlc}"
mkdir -p -- "$run_dir"
run_dir="$(cd -- "$run_dir" && pwd)"

jar="$run_dir/tla2tools-v1.8.0.jar"
if [[ ! -f "$jar" ]]; then
    curl -fLsS --retry 2 --max-time 60 \
        https://github.com/tlaplus/tlaplus/releases/download/v1.8.0/tla2tools.jar \
        -o "$jar.download"
    mv -- "$jar.download" "$jar"
fi

if ! printf '%s  %s\n' \
    146093074e502bcb04763af8c32bb70d29f7ce7bc1a0f1107b139725385dcf89 "$jar" \
    | shasum -a 256 -c - >/dev/null; then
    printf 'TLC download failed the checksum check. Remove %s and retry.\n' "$jar" >&2
    exit 1
fi

cd model
tlc=(java -XX:+UseParallelGC -jar "$jar" -workers 1 -noGenerateSpecTE)
safe_log="$run_dir/safe.log"
broken_log="$run_dir/refund-on-not-found.log"

if ! "${tlc[@]}" -metadir "$run_dir/safe-states" -config Safe.cfg PaymentLedger.tla >"$safe_log" 2>&1; then
    cat "$safe_log" >&2
    exit 1
fi
printf 'Safe model\n'
grep -E '^TLC2 Version|^Model checking completed|^[0-9]+ states generated|^Finished in' "$safe_log"

broken_exit=0
"${tlc[@]}" -metadir "$run_dir/broken-states" -config Broken.cfg PaymentLedger.tla >"$broken_log" 2>&1 \
    || broken_exit=$?
if [[ "$broken_exit" -ne 12 ]] || ! grep -Fq 'Invariant NeverPaidAndRefunded is violated.' "$broken_log"; then
    cat "$broken_log" >&2
    printf 'The broken model did not produce the expected violation.\n' >&2
    exit 1
fi

printf '\nDeliberately broken model\n'
grep -F 'Invariant NeverPaidAndRefunded is violated.' "$broken_log"
grep -E '^State [0-9]+:' "$broken_log"
printf '\nStep 1 checks passed. Full logs are in %s\n' "$run_dir"
