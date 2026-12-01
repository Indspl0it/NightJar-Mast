#!/usr/bin/env bash
# Runs the bridge pipeline bench on a lab phone and checks the performance budget.
#
# The script builds the pipeline bench (crates/nj-bridge/benches/pipeline.rs) for the phone,
# copies it to /data/local/tmp/nj-perf, runs the paced run and the soak at the reference live
# rate (530 frames per second, 1 hour by default), and copies the results back.
#
# - With --baseline FILE, a metric that is more than 20% worse than FILE fails the run.
# - With --record FILE, the results are kept in FILE as the next baseline.
# - With --daemon, the script also samples the running bridge daemon through su during the
#   soak: private dirty memory without the ring buffer mapping, and the average CPU.
#
# Use a lab phone. The script only reads: it changes no setting, no network type and no modem
# state. It writes only its own files in /data/local/tmp/nj-perf and removes them at the end.
#
# The exit code is 0 when every budget holds, 1 when a budget or the baseline check fails, and
# 2 for a usage or setup error.

set -euo pipefail

usage() {
    cat <<'EOF'
Usage: bridge/ci/perf-device.sh [options]

Options:
  --serial SERIAL        adb serial of the phone (default: the only phone)
  --soak-seconds N       length of the soak in seconds (default: 3600)
  --paced-seconds N      length of the paced run at 1000 frames/s (default: 5)
  --baseline FILE        fail when a metric is more than 20% worse than FILE
  --record FILE          keep the results in FILE as the next baseline
  --out FILE             results file (default: target/perf/device-results.txt)
  --daemon               also sample the running bridge daemon through su
  --target TRIPLE        Rust target (default: aarch64-linux-android)
  -h, --help             show this help
EOF
}

die() {
    echo "perf-device: $*" >&2
    exit 2
}

bridge_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
target="aarch64-linux-android"
serial=""
soak_seconds=3600
paced_seconds=5
baseline=""
record=""
out="$bridge_dir/target/perf/device-results.txt"
daemon=0
device_dir="/data/local/tmp/nj-perf"
# The budget of the soak, as in the bench.
max_dirty_kib=$((48 * 1024))
max_cpu_percent=3
# The kernel clock tick of /proc/<pid>/stat (USER_HZ), 100 on Android.
user_hz=100
daemon_interval=60

while [ "$#" -gt 0 ]; do
    case "$1" in
        --serial) serial="${2:?--serial needs a value}"; shift 2 ;;
        --soak-seconds) soak_seconds="${2:?--soak-seconds needs a value}"; shift 2 ;;
        --paced-seconds) paced_seconds="${2:?--paced-seconds needs a value}"; shift 2 ;;
        --baseline) baseline="${2:?--baseline needs a value}"; shift 2 ;;
        --record) record="${2:?--record needs a value}"; shift 2 ;;
        --out) out="${2:?--out needs a value}"; shift 2 ;;
        --daemon) daemon=1; shift ;;
        --target) target="${2:?--target needs a value}"; shift 2 ;;
        -h | --help) usage; exit 0 ;;
        *) usage >&2; die "unknown option: $1" ;;
    esac
done

whole_number() {
    case "$2" in
        '' | *[!0-9]* | 0) die "$1 must be a whole number above 0, not '$2'" ;;
    esac
}
whole_number --soak-seconds "$soak_seconds"
whole_number --paced-seconds "$paced_seconds"
if [ -n "$baseline" ] && [ ! -f "$baseline" ]; then
    die "the baseline file $baseline does not exist"
fi

command -v adb >/dev/null 2>&1 || die "adb is not on PATH"
command -v cargo >/dev/null 2>&1 || die "cargo is not on PATH"

adb_cmd=(adb)
if [ -n "$serial" ]; then
    adb_cmd+=(-s "$serial")
fi
state="$("${adb_cmd[@]}" get-state 2>/dev/null || true)"
[ "$state" = "device" ] || die "no phone is ready (adb state: '${state:-none}')"

# Runs a command on the phone and removes the carriage returns that some adb versions add.
on_phone() {
    "${adb_cmd[@]}" shell "$@" | tr -d '\r'
}

# ---------------------------------------------------------------------------------------------
# Build
# ---------------------------------------------------------------------------------------------

echo "perf-device: building the pipeline bench for $target"
build_log="$(mktemp)"
trap 'rm -f "$build_log"' EXIT
(
    cd "$bridge_dir"
    cargo test --release --locked -p nj-bridge --bench pipeline --target "$target" \
        --no-run --message-format=json
) >"$build_log" || die "the build failed"
exe="$(grep -o '"executable":"[^"]*"' "$build_log" \
    | sed -e 's/^"executable":"//' -e 's/"$//' \
    | grep '/pipeline-' \
    | tail -n 1 || true)"
[ -n "$exe" ] && [ -f "$exe" ] || die "the build gave no bench binary"

# ---------------------------------------------------------------------------------------------
# Copy to the phone
# ---------------------------------------------------------------------------------------------

cleanup_phone() {
    "${adb_cmd[@]}" shell "rm -f $device_dir/pipeline $device_dir/results.txt \
        $device_dir/baseline.txt && rmdir $device_dir" >/dev/null 2>&1 || true
}
trap 'rm -f "$build_log"; cleanup_phone' EXIT

on_phone "mkdir -p $device_dir" >/dev/null
"${adb_cmd[@]}" push "$exe" "$device_dir/pipeline" >/dev/null
on_phone "chmod 0755 $device_dir/pipeline" >/dev/null
baseline_env=""
if [ -n "$baseline" ]; then
    "${adb_cmd[@]}" push "$baseline" "$device_dir/baseline.txt" >/dev/null
    baseline_env="NJ_PERF_BASELINE=$device_dir/baseline.txt"
fi

# ---------------------------------------------------------------------------------------------
# Daemon sampling (optional, read-only through su)
# ---------------------------------------------------------------------------------------------

daemon_file="$(mktemp)"
trap 'rm -f "$build_log" "$daemon_file"; cleanup_phone' EXIT

# Private dirty memory of a process in KiB, without the ring buffer mapping.
daemon_dirty_kib() {
    on_phone "su -c 'cat /proc/$1/smaps'" | awk '
        /^[0-9a-f]+-[0-9a-f]+ / { ring = ($NF ~ /ring\/ring\.bin$/) }
        /^Private_Dirty:/ { if (!ring) sum += $2 }
        END { print sum + 0 }'
}

# User plus system CPU ticks of a process.
daemon_ticks() {
    on_phone "su -c 'cat /proc/$1/stat'" | awk '{
        # The command name can hold spaces, so count the fields from the last ")".
        rest = substr($0, match($0, /\)[^)]*$/) + 1)
        n = split(rest, f, " ")
        print f[12] + f[13]
    }'
}

sample_daemon() {
    local pid start_ticks end_ticks max_dirty dirty started elapsed
    # The exact installed path at the start of the command line. A bare name could match
    # another program or another NightJar app.
    pid="$(on_phone "su -c \"pgrep -f '^/data/adb/nightjar-mast/bin/nightjar-mast-bridge( |\$)'\"" | awk '{ print $1 }')"
    case "$pid" in
        *[!0-9]*) pid="" ;;
    esac
    if [ -z "$pid" ]; then
        echo "error the bridge daemon is not running" >"$daemon_file"
        return
    fi
    start_ticks="$(daemon_ticks "$pid")"
    started="$(date +%s)"
    max_dirty=0
    while :; do
        dirty="$(daemon_dirty_kib "$pid")"
        if [ -n "$dirty" ] && [ "$dirty" -gt "$max_dirty" ]; then
            max_dirty="$dirty"
        fi
        elapsed=$(($(date +%s) - started))
        [ "$elapsed" -ge "$soak_seconds" ] && break
        sleep "$daemon_interval"
    done
    end_ticks="$(daemon_ticks "$pid")"
    if [ -z "$start_ticks" ] || [ -z "$end_ticks" ]; then
        echo "error the daemon CPU time could not be read" >"$daemon_file"
        return
    fi
    awk -v d="$max_dirty" -v s="$start_ticks" -v e="$end_ticks" -v hz="$user_hz" \
        -v t="$elapsed" 'BEGIN {
            if (t < 1) t = 1
            printf "daemon_private_dirty_kib %d\n", d
            printf "daemon_cpu_percent %.3f\n", 100 * (e - s) / hz / t
        }' >"$daemon_file"
}

sampler=""
if [ "$daemon" -eq 1 ]; then
    on_phone "su -c 'id -u'" | grep -qx 0 || die "--daemon needs root on the phone (su)"
    sample_daemon &
    sampler=$!
fi

# ---------------------------------------------------------------------------------------------
# Run
# ---------------------------------------------------------------------------------------------

echo "perf-device: running the bench (paced ${paced_seconds} s, soak ${soak_seconds} s)"
run_log="$(on_phone "cd $device_dir && NJ_PERF_MODE=soak NJ_PERF_SOAK_SECONDS=$soak_seconds \
    NJ_PERF_SECONDS=$paced_seconds NJ_PERF_OUT=$device_dir/results.txt $baseline_env \
    ./pipeline --nocapture --test-threads=1 pipeline_meets_the_performance_budget; \
    echo nj-exit=\$?")"
echo "$run_log"
bench_exit="$(echo "$run_log" | sed -n 's/^nj-exit=\([0-9]*\)$/\1/p' | tail -n 1)"

if [ -n "$sampler" ]; then
    wait "$sampler" || true
fi

mkdir -p "$(dirname "$out")"
"${adb_cmd[@]}" pull "$device_dir/results.txt" "$out" >/dev/null 2>&1 \
    || echo "# the bench wrote no results" >"$out"

status=0
[ "$bench_exit" = "0" ] || status=1

if [ "$daemon" -eq 1 ]; then
    if [ ! -s "$daemon_file" ]; then
        echo "perf-device: the daemon sampling gave no result" >&2
        status=1
    elif grep -q '^error ' "$daemon_file"; then
        sed 's/^error /perf-device: /' "$daemon_file" >&2
        status=1
    else
        cat "$daemon_file" >>"$out"
        dirty="$(awk '$1 == "daemon_private_dirty_kib" { print $2 }' "$daemon_file")"
        cpu="$(awk '$1 == "daemon_cpu_percent" { print $2 }' "$daemon_file")"
        if [ "${dirty:-0}" -gt "$max_dirty_kib" ]; then
            echo "perf-device: daemon private dirty $dirty KiB, limit $max_dirty_kib KiB" >&2
            status=1
        fi
        if awk -v c="${cpu:-0}" -v m="$max_cpu_percent" 'BEGIN { exit !(c > m) }'; then
            echo "perf-device: daemon average CPU $cpu%, limit $max_cpu_percent%" >&2
            status=1
        fi
        if [ -n "$baseline" ]; then
            # Lower is better for both daemon metrics. Small values are noise: floors of
            # 4096 KiB and 0.5%.
            if ! awk '
                NR == FNR { if ($1 !~ /^#/ && NF >= 2) base[$1] = $2; next }
                $1 in base {
                    floor = ($1 == "daemon_cpu_percent") ? 0.5 : 4096
                    limit = (base[$1] > floor ? base[$1] : floor) * 1.2
                    if ($2 > limit) {
                        printf "perf-device: %s is %s, more than 20%% worse than %s\n",
                            $1, $2, base[$1] > "/dev/stderr"
                        bad = 1
                    }
                }
                END { exit bad }' "$baseline" "$daemon_file"; then
                status=1
            fi
        fi
    fi
fi

echo "perf-device: results in $out"
cat "$out"
if [ -n "$record" ]; then
    if [ "$status" -eq 0 ]; then
        mkdir -p "$(dirname "$record")"
        cp "$out" "$record"
        echo "perf-device: recorded the baseline in $record"
    else
        echo "perf-device: the run failed, so no baseline was recorded" >&2
    fi
fi
exit "$status"
