#!/usr/bin/env bash
# Checks that two clean release builds of the root bridge are byte-identical.
#
# Usage: ci/repro-check.sh [<target>...]
#   <target>  a Rust Android target. Default: aarch64-linux-android x86_64-linux-android.
#
# Build A uses this checkout. Build B uses a fresh clone of the same commit in another
# folder. Each build has its own empty target folder. Both builds get:
#   * --remap-path-prefix for the source folder, the target folder and CARGO_HOME, so no
#     absolute build path stays in the binary;
#   * SOURCE_DATE_EPOCH set to the commit time;
#   * NJ_GIT_HASH set to the commit hash, so the version text is the same.
# Then the script compares nightjar-mast-bridge and nightjar-mast-probe byte for byte, and runs
# ci/elf-check.sh on build A.
#
# The script needs the Android NDK linkers that .cargo/config.toml names (on PATH, or in
# the CARGO_TARGET_<TRIPLE>_LINKER variables). It checks only committed files: a change
# that is not committed is not in build B. It removes only the temporary folder it made.
set -euo pipefail

cd "$(dirname "$0")/.."
bridge_dir="$(pwd -P)"
repo_root="$(git rev-parse --show-toplevel)"
bridge_rel="${bridge_dir#"$repo_root"/}"

binaries=(nightjar-mast-bridge nightjar-mast-probe)
if [[ "$#" -gt 0 ]]; then
    targets=("$@")
else
    targets=(aarch64-linux-android x86_64-linux-android)
fi

for target in "${targets[@]}"; do
    case "$target" in
        aarch64-linux-android | x86_64-linux-android) ;;
        *)
            echo "repro-check: unknown target ${target}" >&2
            exit 2
            ;;
    esac
done

if [[ -n "$(git status --porcelain --untracked-files=no -- .)" ]]; then
    echo "repro-check: warning: the bridge has changes that are not committed;" \
        "build B does not hold them" >&2
fi

commit="$(git rev-parse HEAD)"
SOURCE_DATE_EPOCH="$(git log -1 --format=%ct "$commit")"
export SOURCE_DATE_EPOCH
export NJ_GIT_HASH="$commit"
cargo_home="${CARGO_HOME:-$HOME/.cargo}"

work="$(mktemp -d "${TMPDIR:-/tmp}/nj-repro.XXXXXXXX")"
cleanup() {
    # Remove only the folder that mktemp made for this run.
    if [[ -n "${work:-}" && -d "$work" && "$work" == *"/nj-repro."* ]]; then
        rm -rf -- "$work"
    fi
}
trap cleanup EXIT

echo "repro-check: commit ${commit}, SOURCE_DATE_EPOCH ${SOURCE_DATE_EPOCH}"
git clone --quiet --no-hardlinks "$repo_root" "$work/src-b"
git -C "$work/src-b" checkout --quiet --detach "$commit"

# build <name> <bridge folder> <target folder>
build() {
    local name="$1" src="$2" target_dir="$3"
    local flags=(
        "--remap-path-prefix=${src}=/nightjar/bridge"
        "--remap-path-prefix=${target_dir}=/nightjar/target"
        "--remap-path-prefix=${cargo_home}=/nightjar/cargo"
    )
    echo "repro-check: build ${name} in ${src}"
    for target in "${targets[@]}"; do
        (
            cd "$src"
            RUSTFLAGS="${flags[*]}" CARGO_TARGET_DIR="$target_dir" \
                cargo build --locked --release --target "$target" \
                -p nj-bridge -p nj-probe
        )
    done
}

build A "$bridge_dir" "$work/target-a"
build B "$work/src-b/$bridge_rel" "$work/target-b"

failed=0
for target in "${targets[@]}"; do
    for bin in "${binaries[@]}"; do
        a="$work/target-a/$target/release/$bin"
        b="$work/target-b/$target/release/$bin"
        if [[ ! -f "$a" || ! -f "$b" ]]; then
            echo "repro-check: FAIL ${target}/${bin}: a build has no binary" >&2
            failed=1
        elif cmp -s "$a" "$b"; then
            sum="$(sha256sum "$a" | cut -d' ' -f1)"
            echo "repro-check: ok ${target}/${bin} ${sum}"
        else
            echo "repro-check: FAIL ${target}/${bin}: the two builds differ" >&2
            cmp "$a" "$b" | head -n 1 >&2 || true
            failed=1
        fi
    done
done

if ! CARGO_TARGET_DIR="$work/target-a" "$bridge_dir/ci/elf-check.sh" "${targets[@]}"; then
    failed=1
fi

if [[ "$failed" -ne 0 ]]; then
    echo "repro-check: the release build is not reproducible or fails the ELF checks" >&2
    exit 1
fi
echo "repro-check: ok"
