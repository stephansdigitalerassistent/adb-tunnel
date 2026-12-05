#!/bin/bash
# Registers a phone that asked the server for a dynamic port (remotePort=0 in the app).
#
# The phone's key runs this as its forced command, installed as /usr/local/bin/adbtunnel-session:
#
#   restrict,port-forwarding,permitopen="127.0.0.1:8188",permitlisten="127.0.0.1:*",command="/usr/local/bin/adbtunnel-session <deviceId>" ecdsa-sha2-nistp256 AAAA…
#
# The app first asks sshd for a reverse forward on 127.0.0.1:0, so sshd picks a free port, and then
# opens an exec channel, which starts this script. It finds the port its own sshd listens on, writes
# it to the registry ($ADBTUNNEL_STATE_DIR/devices/<deviceId>.json) for server/adb-device.sh, and
# answers `PORT=<n>`, which the app shows in its notification. It then stays until the session ends,
# and takes the phone's entry out of the registry again, unless a newer session of the same phone
# has already replaced it.
#
# For tests: ADBTUNNEL_SSHD_PID stands in for the parent sshd, ADBTUNNEL_SS_BIN for ss.
set -u

device=${1:-}
if ! [[ $device =~ ^[A-Za-z0-9._-]{1,64}$ ]]; then
    echo "adbtunnel-session: invalid device id" >&2
    exit 2
fi

state_dir=${ADBTUNNEL_STATE_DIR:-/run/adbtunnel}
reg_dir=$state_dir/devices
reg_file=$reg_dir/$device.json
ss_bin=${ADBTUNNEL_SS_BIN:-ss}

umask 022
mkdir -p "$reg_dir" 2>/dev/null
if ! [ -d "$reg_dir" ] || ! [ -w "$reg_dir" ]; then
    echo "adbtunnel-session: registry $reg_dir is not writable" >&2
    exit 1
fi

ppid_of() {
    local stat
    stat=$(cat "/proc/$1/stat" 2>/dev/null) || return 1
    # The process name may hold spaces and parentheses; the fields after the last ")" do not.
    set -- ${stat##*) }
    echo "$2"
}

# The processes whose listeners count: the given sshd, or this script's parent and, in case the
# login shell did not exec the command, its parent too. Only this session's own sshd process holds
# the forward, and ss shows the owner of no other user's sockets.
if [ -n "${ADBTUNNEL_SSHD_PID:-}" ]; then
    owners=$ADBTUNNEL_SSHD_PID
else
    owners=$PPID
    grandparent=$(ppid_of "$PPID") || grandparent=
    if [ -n "$grandparent" ] && [ "$grandparent" -gt 1 ]; then owners="$owners $grandparent"; fi
fi

# Prints "<port> <pid>" for the first loopback listener of one of $owners, other than port 22.
find_listener() {
    "$ss_bin" -ltnp 2>/dev/null | awk -v owners="$owners" '
        BEGIN { n = split(owners, list, " "); for (i = 1; i <= n; i++) want[list[i]] = 1 }
        $1 == "LISTEN" && index($4, "127.0.0.1:") == 1 {
            port = substr($4, 11)
            if (port !~ /^[0-9]+$/ || port == 22 || port < 1 || port > 65535) next
            rest = $0
            while (match(rest, /pid=[0-9]+/)) {
                pid = substr(rest, RSTART + 4, RLENGTH - 4)
                if (pid in want) { print port, pid; exit }
                rest = substr(rest, RSTART + RLENGTH)
            }
        }'
}

port=
owner=
for _ in $(seq 1 50); do
    read -r port owner < <(find_listener)
    [ -n "${port:-}" ] && break
    sleep 0.1
done
if [ -z "${port:-}" ]; then
    echo "adbtunnel-session: no loopback listener of sshd $owners found; request the forward first" >&2
    exit 1
fi

remote_ip=${SSH_CONNECTION%% *}
[ -n "$remote_ip" ] || remote_ip=${SSH_CLIENT%% *}
[[ $remote_ip =~ ^[0-9A-Fa-f:.]{1,45}$ ]] || remote_ip=
connected_at=$(date -u +%Y-%m-%dT%H:%M:%SZ)

# Takes the entry out only while it is still this session's. The file is first moved aside, so a
# newer session writing between the check and the removal is never what gets removed.
cleanup() {
    trap - EXIT INT TERM HUP
    [ -n "${cat_pid:-}" ] && kill "$cat_pid" 2>/dev/null
    local aside=$reg_dir/.$device.$$.gone
    if mv -f "$reg_file" "$aside" 2>/dev/null; then
        if ! grep -q "\"pid\":${$}[,}]" "$aside"; then
            # Not ours: put it back, unless an even newer one has arrived meanwhile.
            mv -n "$aside" "$reg_file" 2>/dev/null
        fi
        rm -f "$aside"
    fi
}
trap cleanup EXIT
trap 'exit 129' HUP
trap 'exit 130' INT
trap 'exit 143' TERM

tmp=$(mktemp "$reg_dir/.$device.XXXXXX") || exit 1
printf '{"deviceId":"%s","host":"127.0.0.1","port":%d,"pid":%d,"sshdPid":%d,"remoteIp":"%s","connectedAt":"%s"}\n' \
    "$device" "$port" "$$" "$owner" "$remote_ip" "$connected_at" >"$tmp"
chmod 644 "$tmp"
if ! mv -f "$tmp" "$reg_file"; then
    rm -f "$tmp"
    exit 1
fi

echo "PORT=$port"

# The phone never closes its side; this ends with the session. cat runs in the background because
# bash holds a trapped signal until a foreground command ends, and `wait` is cut short by one.
cat <&0 >/dev/null &
cat_pid=$!
wait "$cat_pid" || true
