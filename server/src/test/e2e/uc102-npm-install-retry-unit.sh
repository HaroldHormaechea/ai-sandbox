#!/usr/bin/env bash
# uc102-npm-install-retry-unit.sh — UC-102 (verification addendum) plain-bash unit
# harness for the SandboxDockerfile npm-install retry loop.
#
# THE BUG ("December hang", measured live): on a Wi-Fi host a brief network drop
# froze the download inside `npm install -g @anthropic-ai/claude-code` and npm then
# sat on the dead socket for minutes (~600 B/s) while a fresh pull of the same
# ~200 MB took ~3 s — hanging the whole image build against the server's 1800 s cap.
#
# THE FIX (SandboxDockerfile): wrap the install in `timeout -k <kill> <timeout>` +
# a bounded retry loop that cleans the npm cache between attempts and fails hard
# (`exit 1`, honoured by the layer's `set -eu`) when every attempt fails. Count /
# timeout / kill / pause are overridable via NPM_INSTALL_* (defaults = prod 4×240 s).
#
# THIS TEST writes a byte-faithful copy of that loop body to a standalone POSIX
# script and runs it under `sh` (= the Dockerfile RUN shell, dash on Debian), with
# tiny NPM_INSTALL_* timings, against PATH-shadowing fake `npm` binaries. The Java
# SandboxDockerfileContractTest is the drift guard that the Dockerfile still contains
# the real constructs (timeout -k, cache clean, exit-on-exhaustion, curl stall limits).
#
# Coverage:
#   parse  — the loop body is `dash -n`-clean (RUN shell is /bin/sh)
#   C1 success-first-try     — npm exits 0 → rc 0 after exactly 1 attempt
#   C2 fail-twice-succeed    — npm fails fast twice then succeeds → rc 0, 3 attempts, 2 cache-cleans
#   C3 hang-twice-succeed    — npm hangs (> timeout) twice then succeeds → timeout -k kills the
#                              hangs, loop advances, rc 0, no sentinel `sleep` survives
#   C4 always-fail           — npm always fails fast → rc 1 after exactly N attempts
#   C5 always-hang           — npm always hangs → rc 1 bounded by N×timeout (NOT forever), no survivor
#
# Plain bash; PASS/FAIL/SKIP per check + a summary; exits non-zero if any check
# fails (SKIPs never fail). Operator/QA-gated; NOT wired into server-ci.yml.
#
# UC-102. Linux-only.
set -uo pipefail

PASS=0
FAIL=0
SKIP=0
pass() { PASS=$((PASS + 1)); printf 'PASS  %s\n' "$1"; }
fail() { FAIL=$((FAIL + 1)); printf 'FAIL  %s\n' "$1"; }
skip() { SKIP=$((SKIP + 1)); printf 'SKIP  %s\n' "$1"; }

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
BIN="$WORK/bin"
mkdir -p "$BIN"

# A distinctive sleep duration so a leaked (un-killed) hang is findable in /proc.
SENTINEL_SECS=5117
LOOP="$WORK/loop.sh"

# ── The loop under test — a faithful copy of the SandboxDockerfile RUN body (the
#    Dockerfile honours the SAME NPM_INSTALL_* knobs, so this copy differs only by
#    the env values the test sets). Keep in lock-step with SandboxDockerfile; the
#    Java contract test guards the Dockerfile side. Pure POSIX → runnable by `sh`.
cat >"$LOOP" <<'LOOPEOF'
#!/bin/sh
npm_attempts="${NPM_INSTALL_ATTEMPTS:-4}"
npm_timeout="${NPM_INSTALL_TIMEOUT:-240s}"
npm_kill="${NPM_INSTALL_KILL:-10s}"
npm_i=1
while :; do
    if timeout -k "$npm_kill" "$npm_timeout" \
        npm install -g "@anthropic-ai/claude-code@${CLAUDE_CODE_VERSION}"; then break; fi
    if [ "$npm_i" -ge "$npm_attempts" ]; then
        echo "npm install: all $npm_attempts attempt(s) failed/timed out" >&2
        exit 1
    fi
    echo "npm install attempt $npm_i failed/timed out; cleaning cache and retrying" >&2
    npm cache clean --force >/dev/null 2>&1 || true
    npm_i=$((npm_i + 1))
    sleep "${NPM_INSTALL_PAUSE:-5}"
done
LOOPEOF

# ── Fake `npm`: install-counter + cache-clean-counter, behaviour by FAKE_NPM_MODE.
cat >"$BIN/npm" <<FAKE
#!/usr/bin/env bash
sub="\${1:-}"
if [ "\$sub" = "cache" ]; then
    printf 'x' >>"$WORK/cacheclean.count"
    exit 0
fi
if [ "\$sub" = "install" ]; then
    printf 'x' >>"$WORK/install.count"
    n=\$(wc -c <"$WORK/install.count" | tr -d ' ')
    case "\$FAKE_NPM_MODE" in
        succeed_first) exit 0 ;;
        fail_until:*)
            k="\${FAKE_NPM_MODE#fail_until:}"
            if [ "\$n" -le "\$k" ]; then exit 1; else exit 0; fi ;;
        hang_until:*)
            k="\${FAKE_NPM_MODE#hang_until:}"
            if [ "\$n" -le "\$k" ]; then exec sleep $SENTINEL_SECS; else exit 0; fi ;;
        fail_always) exit 1 ;;
        hang_always) exec sleep $SENTINEL_SECS ;;
        *) echo "bad FAKE_NPM_MODE=\$FAKE_NPM_MODE" >&2; exit 2 ;;
    esac
fi
exit 0
FAKE
chmod +x "$BIN/npm"

# Tiny, deterministic timings.
ATTEMPTS=3
TMO=2s
KILLG=1s
PAUSE=0

run_case() {
    # run_case <mode> → echoes "<rc> <attempts> <cleans>"
    : >"$WORK/install.count"
    : >"$WORK/cacheclean.count"
    FAKE_NPM_MODE="$1" CLAUDE_CODE_VERSION="0.0.0-test" \
        PATH="$BIN:$PATH" \
        NPM_INSTALL_ATTEMPTS="$ATTEMPTS" NPM_INSTALL_TIMEOUT="$TMO" \
        NPM_INSTALL_KILL="$KILLG" NPM_INSTALL_PAUSE="$PAUSE" \
        sh "$LOOP" >/dev/null 2>&1
    local rc=$?
    local attempts cleans
    attempts=$(wc -c <"$WORK/install.count" | tr -d ' ')
    cleans=$(wc -c <"$WORK/cacheclean.count" | tr -d ' ')
    echo "$rc $attempts $cleans"
}

sentinel_alive() {
    local f
    for f in /proc/[0-9]*/cmdline; do
        tr '\0' ' ' <"$f" 2>/dev/null | grep -q "sleep $SENTINEL_SECS" && return 0
    done
    return 1
}

# Guard: `timeout` must exist (coreutils) or the whole harness is meaningless.
if ! command -v timeout >/dev/null 2>&1; then
    skip "parse/C1-C5 — coreutils \`timeout\` not on PATH; cannot exercise the loop"
    printf '\n== SUMMARY == PASS=%d FAIL=%d SKIP=%d\n' "$PASS" "$FAIL" "$SKIP"
    exit 0
fi

# parse — the loop body must be dash-parseable (dash = the Dockerfile RUN shell).
if command -v dash >/dev/null 2>&1; then
    if dash -n "$LOOP" 2>/dev/null; then pass "loop body is dash-parseable (RUN shell is /bin/sh)"
    else fail "loop body failed \`dash -n\` — the Dockerfile RUN shell could reject it"; fi
else
    if sh -n "$LOOP" 2>/dev/null; then pass "loop body is sh -n parseable (dash unavailable)"
    else fail "loop body failed \`sh -n\`"; fi
fi

read -r rc att cl < <(run_case "succeed_first")
if [ "$rc" -eq 0 ] && [ "$att" -eq 1 ] && [ "$cl" -eq 0 ]; then
    pass "C1 success-first-try → rc=0, 1 attempt, 0 cache-cleans"
else fail "C1 expected rc=0/att=1/clean=0, got rc=$rc/att=$att/clean=$cl"; fi

read -r rc att cl < <(run_case "fail_until:2")
if [ "$rc" -eq 0 ] && [ "$att" -eq 3 ] && [ "$cl" -eq 2 ]; then
    pass "C2 fail-twice-then-succeed → rc=0, 3 attempts, 2 cache-cleans"
else fail "C2 expected rc=0/att=3/clean=2, got rc=$rc/att=$att/clean=$cl"; fi

read -r rc att cl < <(run_case "hang_until:2")
if [ "$rc" -eq 0 ] && [ "$att" -eq 3 ]; then
    pass "C3 hang-twice-then-succeed → rc=0, 3 attempts (timeout -k killed the hangs)"
else fail "C3 expected rc=0/att=3, got rc=$rc/att=$att/clean=$cl"; fi
sleep 1
if sentinel_alive; then fail "C3 a killed-attempt \`sleep\` survived (timeout -k did not reap it)"
else pass "C3 no sentinel \`sleep\` survived — frozen attempt really killed"; fi

read -r rc att cl < <(run_case "fail_always")
if [ "$rc" -eq 1 ] && [ "$att" -eq "$ATTEMPTS" ]; then
    pass "C4 always-fail → rc=1 after exactly $ATTEMPTS attempts (build fails under set -eu)"
else fail "C4 expected rc=1/att=$ATTEMPTS, got rc=$rc/att=$att/clean=$cl"; fi

start=$SECONDS
read -r rc att cl < <(run_case "hang_always")
elapsed=$((SECONDS - start))
if [ "$rc" -eq 1 ] && [ "$att" -eq "$ATTEMPTS" ]; then
    pass "C5 always-hang → rc=1 after $ATTEMPTS bounded attempts (~${elapsed}s, not infinite)"
else fail "C5 expected rc=1/att=$ATTEMPTS, got rc=$rc/att=$att/clean=$cl (~${elapsed}s)"; fi
sleep 1
if sentinel_alive; then fail "C5 a hung \`sleep\` survived the loop"
else pass "C5 no sentinel \`sleep\` survived"; fi

printf '\n== SUMMARY == PASS=%d FAIL=%d SKIP=%d\n' "$PASS" "$FAIL" "$SKIP"
[ "$FAIL" -eq 0 ] || exit 1
exit 0
