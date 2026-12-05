#!/bin/bash
# Tests adbtunnel-session.sh and adb-device.sh against a temporary registry and a stub ss.
# Run: server/test-adbtunnel-session.sh
# The checks are eval'd strings, which shellcheck cannot see into.
# shellcheck disable=SC2034
set -u

here=$(cd "$(dirname "$0")" && pwd)
session=$here/adbtunnel-session.sh
device=$here/adb-device.sh

tmp=$(mktemp -d)
pids=()
cleanup() {
    for p in "${pids[@]}"; do kill "$p" 2>/dev/null; done
    rm -rf "$tmp"
}
trap cleanup EXIT

export ADBTUNNEL_STATE_DIR=$tmp/state
export ADBTUNNEL_SS_BIN=$tmp/bin/ss
export ADBTUNNEL_ADB_BIN=$tmp/bin/adb
reg=$ADBTUNNEL_STATE_DIR/devices
mkdir -p "$tmp/bin"

# ss prints the table named by $SS_TABLE, like `ss -ltnp` would.
cat >"$tmp/bin/ss" <<'EOF'
#!/bin/sh
[ "$1" = "-ltnp" ] || exit 1
cat "$SS_TABLE"
EOF
cat >"$tmp/bin/adb" <<'EOF'
#!/bin/sh
echo "adb $*"
EOF
chmod +x "$tmp/bin/ss" "$tmp/bin/adb"

# A listener table for an sshd with the given pid listening on the given loopback port. Around it:
# the main sshd on :22, the session's own :22 (ignored), another session's port and a pid that only
# starts with the same digits.
ss_table() {
    local file=$tmp/ss.$1.$2
    cat >"$file" <<EOF
State  Recv-Q Send-Q Local Address:Port  Peer Address:Port Process
LISTEN 0      128          0.0.0.0:22         0.0.0.0:*     users:(("sshd",pid=1,fd=3))
LISTEN 0      128        127.0.0.1:22         0.0.0.0:*     users:(("sshd",pid=$1,fd=4))
LISTEN 0      128        127.0.0.1:5555       0.0.0.0:*     users:(("sshd",pid=999,fd=9))
LISTEN 0      128        127.0.0.1:1234       0.0.0.0:*     users:(("sshd",pid=${1}0,fd=9))
LISTEN 0      128            [::1]:$2         [::]:*        users:(("sshd",pid=$1,fd=10))
LISTEN 0      128        127.0.0.1:$2         0.0.0.0:*     users:(("sshd",pid=$1,fd=11))
EOF
    echo "$file"
}

failures=0
pass() { echo "ok   - $1"; }
fail() { echo "FAIL - $1"; failures=$((failures + 1)); }
check() { if eval "$2"; then pass "$1"; else fail "$1"; fi; }

# Waits up to 5 s for a file to hold a line matching a pattern, or (with !) for a file to be gone.
wait_for() {
    for _ in $(seq 1 50); do
        if [ "$1" = "!" ]; then [ -e "$2" ] || return 0; else grep -q "$2" "$1" 2>/dev/null && return 0; fi
        sleep 0.1
    done
    return 1
}

# Starts a session for device $1 behind sshd pid $2 on port $3, with stdin held open on fd $4.
# Sets $started to its pid.
start_session() {
    local name=$1 sshd=$2 port=$3 fd=$4
    mkfifo "$tmp/in.$sshd"
    SS_TABLE=$(ss_table "$sshd" "$port") ADBTUNNEL_SSHD_PID=$sshd \
        SSH_CONNECTION="203.0.113.7 50000 10.0.0.1 22" \
        "$session" "$name" <"$tmp/in.$sshd" >"$tmp/out.$sshd" 2>"$tmp/err.$sshd" 7>&- 8>&- &
    started=$!
    pids+=("$started")
    eval "exec $fd>\"$tmp/in.$sshd\""
}

json_ok() {
    python3 -I - "$@" <<'EOF'
import json, sys
path, device, port, pid, sshd = sys.argv[1:]
d = json.load(open(path))
assert d["deviceId"] == device, d
assert d["host"] == "127.0.0.1", d
assert d["port"] == int(port), d
assert d["pid"] == int(pid), d
assert d["sshdPid"] == int(sshd), d
assert d["remoteIp"] == "203.0.113.7", d
assert d["connectedAt"].endswith("Z"), d
EOF
}

echo "# 1. a session registers and answers PORT=<n>"
start_session chantal 4242 41283 7
first=$started
check "prints PORT=41283" 'wait_for "$tmp/out.4242" "^PORT=41283$"'
check "prints nothing else" '[ "$(cat "$tmp/out.4242")" = "PORT=41283" ]'
check "writes devices/chantal.json" '[ -f "$reg/chantal.json" ]'
check "the entry is valid JSON with the session's details" 'json_ok "$reg/chantal.json" chantal 41283 "$first" 4242'
check "leaves no temporary files" '[ -z "$(find "$reg" -name ".*" -type f)" ]'

echo "# 2. adb-device.sh finds it"
check "resolve prints 127.0.0.1:41283" '[ "$("$device" resolve chantal)" = "127.0.0.1:41283" ]'
check "list shows chantal" '"$device" list | grep -q "^chantal  *127\.0\.0\.1:41283 .*203\.0\.113\.7$"'
check "exec runs adb -s on its port" '[ "$("$device" exec chantal shell id)" = "adb -s 127.0.0.1:41283 shell id" ]'
check "resolve of an unknown device fails" '! "$device" resolve nobody 2>/dev/null'

echo "# 3. disconnecting removes the entry"
exec 7>&-
wait "$first"
check "the session ends on EOF" '! kill -0 "$first" 2>/dev/null'
check "chantal.json is gone" 'wait_for ! "$reg/chantal.json"'
check "resolve fails afterwards" '! "$device" resolve chantal 2>/dev/null'

echo "# 4. an old session ending leaves a newer session's entry alone"
start_session chantal 5001 41283 7
old=$started
wait_for "$tmp/out.5001" "^PORT=41283$"
start_session chantal 5002 41999 8
new=$started
check "the reconnect answers PORT=41999" 'wait_for "$tmp/out.5002" "^PORT=41999$"'
check "the entry is the new session's" 'json_ok "$reg/chantal.json" chantal 41999 "$new" 5002'
exec 7>&-
wait "$old"
check "the old session's exit keeps the new entry" 'json_ok "$reg/chantal.json" chantal 41999 "$new" 5002'
check "resolve gives the new port" '[ "$("$device" resolve chantal)" = "127.0.0.1:41999" ]'
kill -HUP "$new"
wait "$new" 2>/dev/null
check "a hung-up session removes its own entry" 'wait_for ! "$reg/chantal.json"'
exec 8>&-

echo "# 5. bad device ids are refused"
for bad in "../evil" "" "a/b" "evil name" "$(printf 'x%.0s' $(seq 1 65))" "$(printf 'a\nb')"; do
    out=$(SS_TABLE=$(ss_table 6000 41500) ADBTUNNEL_SSHD_PID=6000 "$session" "$bad" </dev/null 2>/dev/null)
    status=$?
    check "session refuses '${bad:0:20}'" '[ "$status" -ne 0 ] && [ -z "$out" ]'
    check "resolve refuses '${bad:0:20}'" '! "$device" resolve "$bad" 2>/dev/null'
done
check "nothing was written outside the registry" '[ ! -e "$ADBTUNNEL_STATE_DIR/evil.json" ] && [ ! -e "$tmp/evil.json" ]'
check "nothing was registered" '[ -z "$(ls -A "$reg")" ]'

echo "# 6. no listener, stale entries"
start=$SECONDS
out=$(SS_TABLE=$(ss_table 7000 41600) ADBTUNNEL_SSHD_PID=7001 "$session" lonely </dev/null 2>/dev/null)
status=$?
check "a session without a forward fails after about 5 s" '[ "$status" -ne 0 ] && [ -z "$out" ] && [ $((SECONDS - start)) -ge 4 ]'
check "and registers nothing" '[ ! -e "$reg/lonely.json" ]'
sh -c 'exit 0' &
dead=$!
wait "$dead"
printf '{"deviceId":"ghost","host":"127.0.0.1","port":42000,"pid":%d,"sshdPid":1,"remoteIp":"","connectedAt":"2026-01-01T00:00:00Z"}\n' \
    "$dead" >"$reg/ghost.json"
check "list skips an entry whose session is gone" '! "$device" list | grep -q ghost'
check "and removes it" '[ ! -e "$reg/ghost.json" ]'

echo "# 7. restricted login shell (adbtunnel-shell.sh)"
shell_gate=$here/adbtunnel-shell.sh
check "shell refuses interactive login (no args)" '! "$shell_gate" </dev/null 2>/dev/null'
check "shell refuses arbitrary command without SSH_ORIGINAL_COMMAND" '! "$shell_gate" -c "id" </dev/null 2>/dev/null'
check "shell refuses adbtunnel-session when SSH_ORIGINAL_COMMAND is unset (unforced key)" \
    '! ADBTUNNEL_SESSION_BIN="$session" "$shell_gate" -c "/usr/local/bin/adbtunnel-session chantal" </dev/null 2>/dev/null'
check "shell refuses wrong SSH_ORIGINAL_COMMAND" \
    '! SSH_ORIGINAL_COMMAND=id ADBTUNNEL_SESSION_BIN="$session" "$shell_gate" -c "/usr/local/bin/adbtunnel-session chantal" </dev/null 2>/dev/null'
check "shell refuses command injection in deviceId" \
    '! SSH_ORIGINAL_COMMAND=register ADBTUNNEL_SESSION_BIN="$session" "$shell_gate" -c "/usr/local/bin/adbtunnel-session chantal;id" </dev/null 2>/dev/null'
check "shell refuses path traversal in deviceId" \
    '! SSH_ORIGINAL_COMMAND=register ADBTUNNEL_SESSION_BIN="$session" "$shell_gate" -c "/usr/local/bin/adbtunnel-session ../evil" </dev/null 2>/dev/null'
out=$(SSH_ORIGINAL_COMMAND=register ADBTUNNEL_SESSION_BIN="$session" SS_TABLE=$(ss_table 8000 42123) ADBTUNNEL_SSHD_PID=8000 \
    "$shell_gate" -c "/usr/local/bin/adbtunnel-session chantal" </dev/null 2>/dev/null)
check "shell allows forced adbtunnel-session with SSH_ORIGINAL_COMMAND=register" '[ "$out" = "PORT=42123" ]'
check "and cleans up after EOF" '[ ! -e "$reg/chantal.json" ]'

echo
if [ "$failures" -eq 0 ]; then
    echo "all tests passed"
else
    echo "$failures test(s) failed"
    exit 1
fi
