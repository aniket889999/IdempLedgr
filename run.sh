#!/usr/bin/env bash
# The interbank module. Needs Java 25, no Docker.
# Usage: ./run.sh demo [port] | test | chaos [runs] [payments] [unsafe] | model | bench | drunix
set -euo pipefail
cd -- "$(dirname -- "${BASH_SOURCE[0]}")"

run_class() {
    ./mvnw -q -B -ntp compile
    exec java -cp target/classes "dev.idempledgr.interbank.$1" "${@:2}"
}

# Uses the same checked TLC download as check-model.sh.
model() {
    local dir="$PWD/.tlc" jar="$PWD/.tlc/tla2tools-v1.7.4.jar"
    mkdir -p "$dir"
    if [[ ! -f "$jar" ]]; then
        curl -fLsS --retry 2 --max-time 60 -o "$jar.download" \
            https://github.com/tlaplus/tlaplus/releases/download/v1.7.4/tla2tools.jar
        mv -- "$jar.download" "$jar"
    fi
    if ! printf '%s  %s\n' 936a262061c914694dfd669a543be24573c45d5aa0ff20a8b96b23d01e050e88 "$jar" \
            | shasum -a 256 -c - >/dev/null; then
        printf 'TLC download failed the checksum check. Remove %s and retry.\n' "$jar" >&2
        exit 1
    fi
    tlc() {
        (cd spec && java -XX:+UseParallelGC -cp "$jar" tlc2.TLC -workers auto \
            -metadir "$dir/interbank-$1" -config "$1.cfg" InterbankPayment.tla)
    }
    tlc Safety
    tlc Liveness
    printf '\nNext: refund on timeout. TLC must find a violation.\n'
    local log="$dir/interbank-unsafe.log" result=0
    tlc UnsafeRefund >"$log" 2>&1 || result=$?
    if [[ "$result" -ne 12 ]] || ! grep -Fq 'Invariant NeverPaidAndRefunded is violated.' "$log"; then
        cat "$log" >&2
        printf 'The unsafe model did not produce the expected violation.\n' >&2
        exit 1
    fi
    printf 'Found as expected. The steps are in %s\n' "$log"
}

command="${1:-demo}"
shift || true
case "$command" in
    demo) run_class DemoServer "$@" ;;
    test) ./mvnw -B -ntp '-Dtest=dev.idempledgr.interbank.*Test' test ;;
    chaos) run_class Chaos "$@" ;;
    model) model ;;
    bench) run_class Benchmark "$@" ;;
    drunix) run_class Drunix "$@" ;;
    *)
        printf 'Usage: ./run.sh demo [port] | test | chaos [runs] [payments] [unsafe] | model | bench | drunix queue|publish <run-directory>\n' >&2
        exit 2
        ;;
esac
