#!/usr/bin/env bash
# Server acceptance check for World Reset (modid: reset).
# Round 1 starts a fresh dedicated server with default config, verifies
# manual hot reset (/reset now) and periodic auto-reset, and configures
# persisted settings (resetting interval to 3600s before stop).
# Round 2 restarts the same world and config and checks that generation,
# seed, and all configured options survive restart cleanly.
# Guarantees the Gradle client and server JVM have exited before returning.
set -u

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR" || exit 1

java_major_version() {
    local java_bin="$1"
    local version_line major
    [ -x "$java_bin" ] || return 1
    version_line="$("$java_bin" -version 2>&1 | head -n 1)" || return 1
    major="$(printf '%s\n' "$version_line" | sed -nE 's/.*version "([0-9]+).*/\1/p')"
    if [ "$major" = "1" ]; then
        major="$(printf '%s\n' "$version_line" | sed -nE 's/.*version "1\.([0-9]+).*/\1/p')"
    fi
    [ -n "$major" ] || return 1
    printf '%s\n' "$major"
}

resolve_java_home() {
    local candidate major java_bin resolved_bin
    if [ -n "${RESET_JAVA_HOME:-}" ]; then
        java_bin="$RESET_JAVA_HOME/bin/java"
        major="$(java_major_version "$java_bin" || true)"
        if [ -n "$major" ] && [ "$major" -ge 25 ]; then
            printf '%s\n' "$RESET_JAVA_HOME"
            return 0
        fi
        echo "verify-server: RESET_JAVA_HOME does not point to a Java 25+ installation: $RESET_JAVA_HOME" >&2
        return 1
    fi

    if [ -n "${JAVA_HOME:-}" ]; then
        java_bin="$JAVA_HOME/bin/java"
        major="$(java_major_version "$java_bin" || true)"
        if [ -n "$major" ] && [ "$major" -ge 25 ]; then
            printf '%s\n' "$JAVA_HOME"
            return 0
        fi
    fi

    if command -v java >/dev/null 2>&1; then
        java_bin="$(command -v java)"
        major="$(java_major_version "$java_bin" || true)"
        if [ -n "$major" ] && [ "$major" -ge 25 ]; then
            resolved_bin="$(readlink -f "$java_bin" 2>/dev/null || printf '%s\n' "$java_bin")"
            candidate="$(cd "$(dirname "$resolved_bin")/.." && pwd)"
            printf '%s\n' "$candidate"
            return 0
        fi
    fi

    echo "verify-server: Java 25+ not found; set JAVA_HOME or RESET_JAVA_HOME to a JDK 25+ installation" >&2
    return 1
}

JAVA_HOME_RESOLVED="$(resolve_java_home)" || exit 1
export JAVA_HOME="$JAVA_HOME_RESOLVED"
LOG="build/verify-server.log"
FIFO="${TMPDIR:-/tmp}/reset-verify-$$.fifo"
GRADLE_PID=""
FD_OPEN=0
LOG_OFFSET=0
CMD_OFFSET=0
SECOND_ROUND_OFFSET=0
PROCESS_MATCH_MODE="project"

leftover_server_pids() {
    local pid cmd
    for pid in $(pgrep -f 'KnotServer' 2>/dev/null || true); do
        [ -r "/proc/$pid/cmdline" ] || continue
        cmd="$(tr '\0' ' ' < "/proc/$pid/cmdline" 2>/dev/null || true)"
        printf '%s' "$cmd" | grep -Fq 'KnotServer' || continue
        if [ "$PROCESS_MATCH_MODE" = "wide" ] \
                || printf '%s' "$cmd" | grep -Fq "$ROOT_DIR"; then
            printf '%s\n' "$pid"
        fi
    done
}

verify_process_filter() {
    local pids
    pids="$(leftover_server_pids)"
    if [ -n "$pids" ]; then
        echo "verify-server: process filter self-check: project filter effective"
    else
        PROCESS_MATCH_MODE="wide"
        echo "verify-server: note: project filter self-check found no running server; falling back to wide match (any KnotServer process)"
        echo "verify-server: process filter self-check: fallback to wide match"
    fi
}

kill_leftover_servers() {
    local pid
    for pid in $(leftover_server_pids); do
        kill -TERM "$pid" 2>/dev/null || true
    done
    sleep 0.5
    for pid in $(leftover_server_pids); do
        kill -KILL "$pid" 2>/dev/null || true
    done
}

cleanup() {
    if [ "$FD_OPEN" -eq 1 ]; then
        exec 3>&- 2>/dev/null || true
        FD_OPEN=0
    fi
    rm -f "$FIFO"
    if [ -n "$GRADLE_PID" ] && kill -0 "$GRADLE_PID" 2>/dev/null; then
        kill -TERM -- "-$GRADLE_PID" 2>/dev/null || kill -TERM "$GRADLE_PID" 2>/dev/null || true
        for _ in $(seq 1 40); do
            kill -0 "$GRADLE_PID" 2>/dev/null || break
            sleep 0.25
        done
        if kill -0 "$GRADLE_PID" 2>/dev/null; then
            kill -KILL -- "-$GRADLE_PID" 2>/dev/null || kill -KILL "$GRADLE_PID" 2>/dev/null || true
        fi
        wait "$GRADLE_PID" 2>/dev/null || true
    fi
    kill_leftover_servers
}
trap cleanup EXIT

mkdir -p build run
printf 'eula=true\n' > run/eula.txt

# Round 1: fresh world and default config.
rm -rf run/world run/config/reset.json run/config/reset.json.broken
: > "$LOG"

if ! command -v setsid >/dev/null 2>&1; then
    echo "verify-server: setsid is required" >&2
    exit 1
fi

wait_for_log_from() {
    local offset="$1"
    local pattern="$2"
    local timeout_seconds="$3"
    local deadline=$((SECONDS + timeout_seconds))
    while [ "$SECONDS" -lt "$deadline" ]; do
        if tail -c +$((offset + 1)) "$LOG" 2>/dev/null | grep -Eq "$pattern"; then
            return 0
        fi
        if ! kill -0 "$GRADLE_PID" 2>/dev/null; then
            return 1
        fi
        sleep 0.5
    done
    return 1
}

wait_for_log() {
    local pattern="$1"
    local timeout_seconds="$2"
    wait_for_log_from "$LOG_OFFSET" "$pattern" "$timeout_seconds"
}

extract_last_line_from() {
    local offset="$1"
    local pattern="$2"
    tail -c +$((offset + 1)) "$LOG" 2>/dev/null | grep -E "$pattern" | tail -n 1 || true
}

extract_seed() {
    local line="$1"
    printf '%s\n' "$line" | sed -nE 's/.*seed=(-?[0-9]+).*/\1/p'
}

send_command() {
    local command="$1"
    printf '%s\n' "$command" >&3
}

fail() {
    echo "verify-server: FAIL: $1" >&2
    echo "---- $LOG (tail) ----" >&2
    tail -n 60 "$LOG" >&2 || true
    exit 1
}

start_server() {
    LOG_OFFSET=$(wc -c < "$LOG")
    rm -f "$FIFO"
    mkfifo "$FIFO"
    setsid ./gradlew runServer --console=plain < "$FIFO" >> "$LOG" 2>&1 &
    GRADLE_PID=$!
    exec 3>"$FIFO"
    FD_OPEN=1
    rm -f "$FIFO"
}

stop_server() {
    send_command "stop"
    exec 3>&-
    FD_OPEN=0

    for _ in $(seq 1 240); do
        kill -0 "$GRADLE_PID" 2>/dev/null || break
        sleep 0.5
    done
    if kill -0 "$GRADLE_PID" 2>/dev/null; then
        fail "server did not stop after /stop"
    fi
    wait "$GRADLE_PID" 2>/dev/null || true
    GRADLE_PID=""
    kill_leftover_servers
    sleep 0.5
}

send_and_expect() {
    local command="$1"
    local pattern="$2"
    local timeout_seconds="${3:-60}"
    CMD_OFFSET=$(wc -c < "$LOG")
    echo "verify-server: /$command"
    send_command "$command"
    wait_for_log_from "$CMD_OFFSET" "$pattern" "$timeout_seconds" \
        || fail "expected log matching /$pattern/ after '/$command'"
}

echo "verify-server: starting server (fresh world)..."
start_server
if ! wait_for_log 'Done \([0-9.]+s\)! For help, type "help"' 240; then
    fail "server did not become ready"
fi
verify_process_filter

# Check initial status (generation=0, record S0).
send_and_expect "reset status" 'reset 状态: generation=0 \| seed=-?[0-9]+' 60
STATUS_LINE_0="$(extract_last_line_from "$CMD_OFFSET" 'reset 状态: generation=0 \| seed=-?[0-9]+')"
S0="$(extract_seed "$STATUS_LINE_0")"
[ -n "$S0" ] || fail "could not parse initial seed S0 from: $STATUS_LINE_0"
echo "verify-server: initial state: generation=0, seed=$S0"

# Manual hot reset (/reset now -> generation=1).
send_and_expect "reset now" 'World reset complete: generation=1,' 120

# Check status after manual reset (generation=1, S1 != S0).
send_and_expect "reset status" 'reset 状态: generation=1 \| seed=-?[0-9]+' 60
STATUS_LINE_1="$(extract_last_line_from "$CMD_OFFSET" 'reset 状态: generation=1 \| seed=-?[0-9]+')"
S1="$(extract_seed "$STATUS_LINE_1")"
[ -n "$S1" ] || fail "could not parse seed S1 from: $STATUS_LINE_1"
if [ "$S1" = "$S0" ]; then
    fail "expected new seed after manual reset, but S1 == S0 ($S1)"
fi
echo "verify-server: after manual reset: generation=1, seed=$S1 (distinct from $S0)"

# Configure options for periodic auto-reset test.
send_and_expect "reset keepInventory true" 'reset\.keepInventory 已设置为 true' 60
send_and_expect "reset pauseWhenEmpty false" 'reset\.pauseWhenEmpty 已设置为 false' 60
send_and_expect "reset countdown true" 'reset\.countdownEnabled 已设置为 true' 60
send_and_expect "reset countdownThreshold 10" 'reset\.countdownDisplayThresholdSeconds 已设置为 10s' 60
send_and_expect "reset interval 10" 'reset\.resetIntervalSeconds 已设置为 10s' 60

PERIODIC_OFFSET=$(wc -c < "$LOG")
send_and_expect "reset periodic true" 'reset\.periodicResetEnabled 已设置为 true' 60

echo "verify-server: waiting for periodic auto-reset (generation=2, keepInventory=true)..."
wait_for_log_from "$PERIODIC_OFFSET" 'World reset complete: generation=2,.*keepInventory=true' 45 \
    || fail "periodic auto-reset did not complete within 45s"

# Check status after periodic auto-reset (generation=2, S2 != S1).
send_and_expect "reset status" 'reset 状态: generation=2 \| seed=-?[0-9]+' 60
STATUS_LINE_2="$(extract_last_line_from "$CMD_OFFSET" 'reset 状态: generation=2 \| seed=-?[0-9]+')"
S2="$(extract_seed "$STATUS_LINE_2")"
[ -n "$S2" ] || fail "could not parse seed S2 from: $STATUS_LINE_2"
if [ "$S2" = "$S1" ]; then
    fail "expected new seed after periodic reset, but S2 == S1 ($S2)"
fi
echo "verify-server: after periodic reset: generation=2, seed=$S2 (distinct from $S1)"

# Raise interval to 3600s before restart so periodic=true persists without firing during boot.
send_and_expect "reset interval 3600" 'reset\.resetIntervalSeconds 已设置为 3600s' 60

echo "verify-server: stopping server (round 1)"
stop_server

STATUS=0
check_log() {
    local description="$1"
    local pattern="$2"
    if ! grep -Eq "$pattern" "$LOG"; then
        echo "verify-server: CHECK FAILED: $description" >&2
        STATUS=1
    else
        echo "verify-server: ok: $description"
    fi
}

check_log "mod initialized" 'World Reset initialized'
if grep -Eq 'Mixin apply.*fail|InjectionError|Encountered an unexpected exception' "$LOG"; then
    echo "verify-server: CHECK FAILED: mixin/exception error in log" >&2
    STATUS=1
else
    echo "verify-server: ok: no mixin apply failure / InjectionError / unexpected exception"
fi
check_log "manual hot reset completed" 'World reset complete: generation=1,'
check_log "periodic auto-reset completed" 'World reset complete: generation=2,.*keepInventory=true'

if [ "$STATUS" -ne 0 ]; then
    echo "verify-server: FAILED (see $LOG)" >&2
    exit 1
fi

# Round 2: restart existing world and config (kept intact).
echo "verify-server: starting server again (existing world)..."
start_server
SECOND_ROUND_OFFSET="$LOG_OFFSET"
if ! wait_for_log 'Done \([0-9.]+s\)! For help, type "help"' 240; then
    fail "second server start did not become ready"
fi

send_and_expect "reset status" 'reset 状态: generation=2 \| seed=-?[0-9]+' 60
STATUS_LINE_R2="$(extract_last_line_from "$CMD_OFFSET" 'reset 状态: generation=2 \| seed=-?[0-9]+')"
S2_RESTART="$(extract_seed "$STATUS_LINE_R2")"
[ -n "$S2_RESTART" ] || fail "could not parse seed from round 2 status: $STATUS_LINE_R2"
if [ "$S2_RESTART" != "$S2" ]; then
    fail "world seed changed across restart: expected $S2, got $S2_RESTART"
fi

echo "verify-server: stopping server (round 2)"
stop_server

check_log_second() {
    local description="$1"
    local pattern="$2"
    if ! tail -c +$((SECOND_ROUND_OFFSET + 1)) "$LOG" | grep -Eq "$pattern"; then
        echo "verify-server: CHECK FAILED: $description (second start)" >&2
        STATUS=1
    else
        echo "verify-server: ok: $description (second start)"
    fi
}

STATUS=0
check_log_second "mod initialized" 'World Reset initialized'
if tail -c +$((SECOND_ROUND_OFFSET + 1)) "$LOG" | grep -Eq 'Mixin apply.*fail|InjectionError|Encountered an unexpected exception'; then
    echo "verify-server: CHECK FAILED: mixin/exception error in log (second start)" >&2
    STATUS=1
else
    echo "verify-server: ok: no mixin apply failure / InjectionError / unexpected exception (second start)"
fi
check_log_second "persisted generation=2 and seed=$S2" "reset 状态: generation=2 \\| seed=${S2} "
check_log_second "persisted keepInventory=true" 'reset 状态:.*keepInventory=true'
check_log_second "persisted periodic=true" 'reset 状态:.*periodic=true'
check_log_second "persisted interval=3600s" 'reset 状态:.*interval=3600s'
check_log_second "persisted pauseWhenEmpty=false" 'reset 状态:.*pauseWhenEmpty=false'
check_log_second "persisted countdown=true" 'reset 状态:.*countdown=true'
check_log_second "persisted countdownThreshold=10s" 'reset 状态:.*countdownThreshold=10s'

LEFTOVER_PIDS="$(leftover_server_pids)"
if [ -n "$LEFTOVER_PIDS" ]; then
    echo "verify-server: CHECK FAILED: leftover reset KnotServer process ($LEFTOVER_PIDS; filter=$PROCESS_MATCH_MODE)" >&2
    STATUS=1
else
    echo "verify-server: ok: no leftover server process (filter=$PROCESS_MATCH_MODE)"
fi

if [ "$STATUS" -ne 0 ]; then
    echo "verify-server: FAILED (see $LOG)" >&2
    exit 1
fi
echo "verify-server: PASS"
exit 0
