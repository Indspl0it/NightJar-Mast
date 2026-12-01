#!/usr/bin/env bash
# Fails when the probe crate can reach a crate that writes to the modem or runs commands.
#
# The probe must stay read-only. Its dependency graph (normal and build edges, all
# features, every target) must not hold the guarded writer or the netfilter chain builder.
# The one exception is the OTA sample: it runs the fixed diag_mdlog command through nj-mdlog,
# so nj-mdlog and nj-exec are allowed. To keep that to the logger only, the probe sources may
# name nothing of nj-exec except the runner and the system backend, which nj-mdlog takes.
# Run from the bridge workspace root, or from anywhere: the script changes to its own
# workspace first.
set -euo pipefail

cd "$(dirname "$0")/.."

banned=(nj-writer nj-netfilter nj-restore)

tree="$(cargo tree --locked -p nj-probe --all-features --target all \
    -e normal,build --prefix none --format '{p}')"

found=0
for crate in "${banned[@]}"; do
    if grep -Eq "^${crate} v" <<<"$tree"; then
        echo "probe-deps-check: nj-probe depends on ${crate}" >&2
        found=1
    fi
done

# Any use of nj-exec other than the runner and the system backend is a generic command path.
if grep -rEn "nj_exec::" crates/nj-probe/src crates/nj-probe/tests \
    | grep -Ev "nj_exec::(\{[^}]*\}|Runner|SystemBackend|MdlogFileSizeMb)" \
    | grep -q .; then
    echo "probe-deps-check: nj-probe names nj-exec items other than the logger runner" >&2
    found=1
fi
if grep -rEn "nj_exec::\{" crates/nj-probe/src crates/nj-probe/tests \
    | grep -Ev "nj_exec::\{(MdlogFileSizeMb|Runner|SystemBackend)(, (MdlogFileSizeMb|Runner|SystemBackend))*\}" \
    | grep -q .; then
    echo "probe-deps-check: nj-probe names nj-exec items other than the logger runner" >&2
    found=1
fi

if [[ "$found" -ne 0 ]]; then
    echo "probe-deps-check: the probe must not reach a writing crate or a generic command path" >&2
    exit 1
fi
echo "probe-deps-check: ok"
