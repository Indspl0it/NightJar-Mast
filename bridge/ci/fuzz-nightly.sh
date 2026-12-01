#!/usr/bin/env bash
# Runs the nightly fuzz pass for the bridge decoders.
#
# Usage: ci/fuzz-nightly.sh [--seconds N] [<crate>/<target> ...]
#   --seconds N        run time of each target. Default: 1800 (30 min).
#   <crate>/<target>   one target, for example nj-qmi/qmi_tlv. Default: every target under
#                      crates/*/fuzz/fuzz_targets/.
#
# Each target runs with the same limits as the CI smoke run: no input may take more than
# 1 s and the process may not use more than 2 GiB. When a target finds a crash, an OOM or a
# timeout, the script copies each new input that libFuzzer wrote under
# crates/<crate>/fuzz/artifacts/<target>/ to crates/<crate>/tests/regress/<target>/, so the
# input becomes a regression input for the decoder tests. A file that is already there is
# not copied again (the name holds the input hash). The script then goes on to the next
# target and exits 1 at the end if any target failed.
#
# The script needs nightly Rust and cargo-fuzz on PATH. It does not download anything
# itself and it does not delete any file.
set -euo pipefail

cd "$(dirname "$0")/.."

seconds=1800
selected=()
while [[ "$#" -gt 0 ]]; do
    case "$1" in
        --seconds)
            if [[ "$#" -lt 2 || ! "$2" =~ ^[1-9][0-9]*$ ]]; then
                echo "fuzz-nightly: --seconds needs a positive whole number" >&2
                exit 2
            fi
            seconds="$2"
            shift 2
            ;;
        -h | --help)
            sed -n '2,18p' "$0"
            exit 0
            ;;
        */*)
            selected+=("$1")
            shift
            ;;
        *)
            echo "fuzz-nightly: unknown argument $1" >&2
            exit 2
            ;;
    esac
done

if [[ "${#selected[@]}" -eq 0 ]]; then
    for file in crates/*/fuzz/fuzz_targets/*.rs; do
        [[ -e "$file" ]] || continue
        crate="${file#crates/}"
        crate="${crate%%/*}"
        target="$(basename "$file" .rs)"
        selected+=("${crate}/${target}")
    done
fi

if [[ "${#selected[@]}" -eq 0 ]]; then
    echo "fuzz-nightly: no fuzz target found" >&2
    exit 1
fi

failed=()
for item in "${selected[@]}"; do
    crate="${item%%/*}"
    target="${item#*/}"
    fuzz_dir="crates/${crate}/fuzz"
    if [[ ! -f "${fuzz_dir}/fuzz_targets/${target}.rs" ]]; then
        echo "fuzz-nightly: ${item}: no such target" >&2
        failed+=("$item")
        continue
    fi

    echo "fuzz-nightly: ${item}: ${seconds} s"
    status=0
    (
        cd "crates/${crate}"
        # A target may ship a libFuzzer dictionary next to its corpus: fuzz/<target>.dict.
        dict_args=()
        if [[ -f "fuzz/${target}.dict" ]]; then
            dict_args=("-dict=fuzz/${target}.dict")
        fi
        cargo +nightly fuzz run "$target" -- \
            -max_total_time="$seconds" -timeout=1 -rss_limit_mb=2048 ${dict_args[@]+"${dict_args[@]}"}
    ) || status=$?

    artifacts="${fuzz_dir}/artifacts/${target}"
    regress="crates/${crate}/tests/regress/${target}"
    copied=0
    if [[ -d "$artifacts" ]]; then
        for input in "$artifacts"/*; do
            [[ -f "$input" ]] || continue
            mkdir -p "$regress"
            dest="${regress}/$(basename "$input")"
            if [[ ! -e "$dest" ]]; then
                cp "$input" "$dest"
                copied=$((copied + 1))
            fi
        done
    fi

    if [[ "$status" -ne 0 || "$copied" -gt 0 ]]; then
        echo "fuzz-nightly: ${item}: FAILED (exit ${status}, ${copied} new regression inputs in ${regress})" >&2
        failed+=("$item")
    else
        echo "fuzz-nightly: ${item}: ok"
    fi
done

if [[ "${#failed[@]}" -gt 0 ]]; then
    echo "fuzz-nightly: failed targets: ${failed[*]}" >&2
    exit 1
fi
echo "fuzz-nightly: all ${#selected[@]} targets ok"
