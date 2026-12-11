#!/usr/bin/env bash
# Checks the release binaries of the root bridge.
#
# Usage: ci/elf-check.sh [--run-version] [<target>...]
#   <target>  a Rust Android target. Default: aarch64-linux-android x86_64-linux-android.
#
# For each target it reads <target dir>/<target>/release/{nightjar-mast-bridge,nightjar-mast-probe}.
# The target dir is CARGO_TARGET_DIR, or target/ in the bridge workspace. It checks:
#   1. The file is an ELF for the machine of the target.
#   2. readelf -d: every NEEDED entry is libc.so, libm.so, libdl.so or liblog.so, or there is no
#      NEEDED entry (a static binary). libc++_shared.so and every other library fail.
#   3. nightjar-mast-bridge for aarch64-linux-android is at most 6 MiB.
#   4. readelf -S: no .symtab and no .debug_* section other than .debug_gdb_scripts (the release
#      profile has strip = true).
#
# With --run-version it also runs `nightjar-mast-bridge version` on the connected Android
# emulator (one device, or the one ANDROID_SERIAL names), with the binary of the emulator
# ABI. It refuses a device that is not an emulator, so it never runs on a phone. CI runs it
# once on each of the API 34, 35 and 36 images. It copies the binary to /data/local/tmp and
# removes only that copy.
#
# readelf comes from READELF, or llvm-readelf (in the NDK), or readelf.
set -euo pipefail

cd "$(dirname "$0")/.."

# The largest nightjar-mast-bridge for arm64-v8a, in bytes (6 MiB).
readonly MAX_BRIDGE_BYTES=$((6 * 1024 * 1024))
# The only shared libraries the binaries may need.
readonly ALLOWED_NEEDED=" libc.so libm.so libdl.so liblog.so "
readonly BINARIES=(nightjar-mast-bridge nightjar-mast-probe)

run_version=0
targets=()
for arg in "$@"; do
    case "$arg" in
        --run-version) run_version=1 ;;
        aarch64-linux-android | x86_64-linux-android) targets+=("$arg") ;;
        *)
            echo "elf-check: unknown argument ${arg}" >&2
            exit 2
            ;;
    esac
done
if [[ "${#targets[@]}" -eq 0 ]]; then
    targets=(aarch64-linux-android x86_64-linux-android)
fi

target_dir="${CARGO_TARGET_DIR:-target}"

readelf_bin="${READELF:-}"
if [[ -z "$readelf_bin" ]]; then
    if command -v llvm-readelf >/dev/null 2>&1; then
        readelf_bin=llvm-readelf
    elif command -v readelf >/dev/null 2>&1; then
        readelf_bin=readelf
    else
        echo "elf-check: no readelf found; set READELF or put the NDK bin folder on PATH" >&2
        exit 2
    fi
fi

# machine_name <target>: the text that readelf -h shows for the target machine.
machine_name() {
    case "$1" in
        aarch64-linux-android) echo "AArch64" ;;
        x86_64-linux-android) echo "X86-64" ;;
    esac
}

failed=0
fail() {
    echo "elf-check: FAIL $*" >&2
    failed=1
}

# check_binary <target> <file>
check_binary() {
    local target="$1" file="$2" name
    name="$(basename "$file")"
    if [[ ! -f "$file" ]]; then
        fail "${target}/${name}: ${file} is missing (build it with --release first)"
        return
    fi

    local header
    if ! header="$("$readelf_bin" -h "$file" 2>/dev/null)"; then
        fail "${target}/${name}: not an ELF file"
        return
    fi
    local machine
    machine="$(machine_name "$target")"
    if ! grep -Eq "Machine:.*${machine}" <<<"$header"; then
        fail "${target}/${name}: not an ${machine} binary"
    fi

    # The release profile strips the binaries: no symbol table and no debug sections.
    local sections unstripped
    sections="$("$readelf_bin" -S -W "$file" 2>/dev/null || true)"
    # .debug_gdb_scripts is allowed: the compiler puts the name of a debugger script in it, the
    # loader maps it, and strip cannot remove it. It holds no symbol and no line data.
    unstripped="$(grep -oE '\.(symtab|debug_[a-z_]+)' <<<"$sections" | grep -vx '\.debug_gdb_scripts' |
        sort -u | tr '\n' ' ' || true)"
    if [[ -n "$unstripped" ]]; then
        fail "${target}/${name}: not stripped, has ${unstripped}"
    else
        echo "elf-check: ok ${target}/${name}: stripped"
    fi

    local dynamic needed lib bad=0
    dynamic="$("$readelf_bin" -d "$file" 2>/dev/null || true)"
    needed="$(sed -n 's/.*(NEEDED).*\[\(.*\)\].*/\1/p' <<<"$dynamic")"
    if [[ -z "$needed" ]]; then
        echo "elf-check: ok ${target}/${name}: no NEEDED entry (static)"
    else
        while IFS= read -r lib; do
            if [[ "$ALLOWED_NEEDED" != *" ${lib} "* ]]; then
                fail "${target}/${name}: needs ${lib}"
                bad=1
            fi
        done <<<"$needed"
        if [[ "$bad" -eq 0 ]]; then
            echo "elf-check: ok ${target}/${name}: needs only $(tr '\n' ' ' <<<"$needed")"
        fi
    fi

    local size
    size="$(wc -c <"$file" | tr -d ' ')"
    if [[ "$name" == "nightjar-mast-bridge" && "$target" == "aarch64-linux-android" ]]; then
        if [[ "$size" -gt "$MAX_BRIDGE_BYTES" ]]; then
            fail "${target}/${name}: ${size} bytes, the limit is ${MAX_BRIDGE_BYTES}"
        else
            echo "elf-check: ok ${target}/${name}: ${size} bytes (limit ${MAX_BRIDGE_BYTES})"
        fi
    else
        echo "elf-check: ${target}/${name}: ${size} bytes"
    fi
}

for target in "${targets[@]}"; do
    for bin in "${BINARIES[@]}"; do
        check_binary "$target" "$target_dir/$target/release/$bin"
    done
done

# run_version_on_emulator: runs `nightjar-mast-bridge version` on the connected emulator.
run_version_on_emulator() {
    if ! command -v adb >/dev/null 2>&1; then
        fail "run-version: adb is not on PATH"
        return
    fi
    local devices
    devices="$(adb devices | awk 'NR > 1 && $2 == "device" { print $1 }')"
    if [[ -z "${ANDROID_SERIAL:-}" && "$(grep -c . <<<"$devices")" -ne 1 ]]; then
        fail "run-version: connect exactly one emulator, or set ANDROID_SERIAL"
        return
    fi

    local qemu boot_qemu
    qemu="$(adb shell getprop ro.kernel.qemu | tr -d '\r')"
    boot_qemu="$(adb shell getprop ro.boot.qemu | tr -d '\r')"
    if [[ "$qemu" != "1" && "$boot_qemu" != "1" ]]; then
        fail "run-version: the device is not an emulator; the check never runs on a phone"
        return
    fi

    local abi sdk target
    abi="$(adb shell getprop ro.product.cpu.abi | tr -d '\r')"
    sdk="$(adb shell getprop ro.build.version.sdk | tr -d '\r')"
    case "$abi" in
        arm64-v8a) target=aarch64-linux-android ;;
        x86_64) target=x86_64-linux-android ;;
        *)
            fail "run-version: no bridge build for ABI ${abi}"
            return
            ;;
    esac

    local local_bin="$target_dir/$target/release/nightjar-mast-bridge"
    local remote=/data/local/tmp/nightjar-mast-bridge-elf-check
    if [[ ! -f "$local_bin" ]]; then
        fail "run-version: ${local_bin} is missing"
        return
    fi
    adb push "$local_bin" "$remote" >/dev/null
    local output status=0
    output="$(adb shell "chmod 755 ${remote} && ${remote} version; echo \"exit=\$?\"" | tr -d '\r')" || status=$?
    adb shell rm -f "$remote" >/dev/null || true
    if [[ "$status" -ne 0 ]]; then
        fail "run-version: adb shell failed on API ${sdk}"
    elif grep -q '^exit=0$' <<<"$output" && grep -q '^nightjar-mast-bridge ' <<<"$output"; then
        echo "elf-check: ok version runs on API ${sdk} (${abi}): $(head -n 1 <<<"$output")"
    else
        fail "run-version: version failed on API ${sdk} (${abi}): ${output}"
    fi
}

if [[ "$run_version" -eq 1 ]]; then
    run_version_on_emulator
fi

if [[ "$failed" -ne 0 ]]; then
    exit 1
fi
echo "elf-check: ok"
