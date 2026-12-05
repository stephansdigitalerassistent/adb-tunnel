#!/bin/bash
# Finds phones on dynamic ports (remotePort=0) by name, from the registry adbtunnel-session.sh keeps.
#
#   adb-device.sh list                          the phones connected now
#   adb-device.sh resolve <deviceId>            127.0.0.1:<port>, or exit 1 when not connected
#   adb-device.sh exec <deviceId> <adb args…>   adb -s 127.0.0.1:<port> <adb args…>
#
# An entry whose session process is gone (killed without its cleanup running) is skipped, and
# removed when this user may.
set -u

state_dir=${ADBTUNNEL_STATE_DIR:-/run/adbtunnel}
reg_dir=$state_dir/devices
adb_bin=${ADBTUNNEL_ADB_BIN:-adb}

usage() {
    echo "usage: ${0##*/} list | resolve <deviceId> | exec <deviceId> <adb args...>" >&2
    exit 2
}

valid_id() {
    [[ $1 =~ ^[A-Za-z0-9._-]{1,64}$ ]]
}

# The value of a string or number field in one of the registry's one-line JSON files.
field() {
    sed -n 's/.*"'"$2"'":"\{0,1\}\([^",}]*\).*/\1/p' "$1" | head -n 1
}

# Prints the entry's port when it is well-formed and its session is still alive. Removes a dead one.
live_port() {
    local file=$1 pid port
    pid=$(field "$file" pid)
    port=$(field "$file" port)
    [[ $pid =~ ^[0-9]+$ && $port =~ ^[0-9]+$ ]] || return 1
    (( port >= 1 && port <= 65535 )) || return 1
    if ! [ -d "/proc/$pid" ]; then
        # Only if no new session has replaced the entry since it was read.
        if grep -q "\"pid\":${pid}[,}]" "$file" 2>/dev/null; then rm -f "$file" 2>/dev/null; fi
        return 1
    fi
    echo "$port"
}

resolve() {
    local id=$1 file port
    valid_id "$id" || { echo "invalid device id: $id" >&2; return 2; }
    file=$reg_dir/$id.json
    [ -f "$file" ] || { echo "$id: not connected" >&2; return 1; }
    port=$(live_port "$file") || { echo "$id: not connected (stale entry)" >&2; return 1; }
    echo "127.0.0.1:$port"
}

cmd=${1:-}
[ $# -gt 0 ] && shift
case $cmd in
    list)
        printf '%-24s %-17s %-22s %s\n' DEVICE ENDPOINT CONNECTED "REMOTE IP"
        for file in "$reg_dir"/*.json; do
            [ -f "$file" ] || continue
            port=$(live_port "$file") || continue
            printf '%-24s %-17s %-22s %s\n' "$(field "$file" deviceId)" "127.0.0.1:$port" \
                "$(field "$file" connectedAt)" "$(field "$file" remoteIp)"
        done
        ;;
    resolve)
        [ $# -eq 1 ] || usage
        resolve "$1"
        ;;
    exec)
        [ $# -ge 2 ] || usage
        endpoint=$(resolve "$1") || exit
        shift
        exec "$adb_bin" -s "$endpoint" "$@"
        ;;
    *)
        usage
        ;;
esac
