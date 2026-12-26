#!/bin/sh
# Puts adbd back into TCP mode on phones that reach this server through the adb tunnel.
#
# Wireless debugging only runs while a phone is on Wi-Fi. adbd's TCP mode (`adb tcpip 5555`) runs
# on any network, mobile data included, but a reboot switches it off. So whenever a tunnel is up
# and the phone behind it is not in TCP mode, switch it on: from then until the next reboot the
# phone needs no Wi-Fi. The app sees adbd move to 5555 and re-points its forward by itself.
#
# While it is there it also tells the app which access points Android allows Wireless debugging on.
# After a reboot the app switches Wireless debugging on only where it knows Android will not ask
# "Debugging über WLAN in diesem Netzwerk zulassen?", and it cannot read Android's list itself; it
# can only learn an access point by seeing Wireless debugging on there, which in TCP mode it never
# is. So the list is read here (`dumpsys adb`) and handed over, see TrustSyncReceiver in the app.
#
# And it frees ports held by sessions the phone has already left, see reap_stale_session.
set -u

cache_dir=${XDG_CACHE_HOME:-$HOME/.cache}/adb-tcpip-rearm
mkdir -p "$cache_dir"

sync_allowed_wifi() {
    serial=$1
    cache=$cache_dir/${serial##*:}
    dump=$(mktemp) || return
    timeout 15 adb -s "$serial" shell dumpsys adb >"$dump" 2>/dev/null
    # Only a whole dump with the key store in it counts: the list replaces the app's own, and a
    # cut-off dump would read as "Android allows nowhere".
    if grep -aq 'keystore=' "$dump" && [ "$(tail -c 2 "$dump" | tr -d '\n')" = "}" ]; then
        # Longer colon runs go first: an adb key's fingerprint (last_key_received) is 16 pairs, and
        # any 6 of them read as an access point (Boox, 2026-12-05).
        list=$(LC_ALL=C sed -E 's/([0-9A-Fa-f]{2}:){6,}[0-9A-Fa-f]{2}//g' "$dump" |
            grep -aoiE '([0-9a-f]{2}:){5}[0-9a-f]{2}' | tr 'A-F' 'a-f' | sort -u | paste -sd, -)
        # Sent again when the list changes, and hourly in case the app lost its data or was too old
        # to take it the last time.
        if [ ! -f "$cache" ] || [ "$(cat "$cache")" != "$list" ] || [ -n "$(find "$cache" -mmin +60)" ]; then
            if timeout 15 adb -s "$serial" shell "am broadcast -n ch.heuscher.adbtunnel/.TrustSyncReceiver \
                    -a ch.heuscher.adbtunnel.SYNC_ALLOWED_WIFI --es bssids '$list'" 2>/dev/null | grep -q 'result=1'; then
                echo "$serial: told the app Android's allowed access points: ${list:-none}"
            fi
            printf '%s\n' "$list" >"$cache"
        fi
    fi
    rm -f "$dump"
}

# A phone that changes networks without saying goodbye leaves its old session holding the port, and
# ClientAliveInterval does not always end it: with adb on this side still knocking on the port,
# sshd never sends its probe, and the session lived until TCP gave up, 16 min later (S23 and Fold,
# 2026-10-18). Each key may listen on its own port only, so a login of that key refused the port
# means the phone has started over and the holder is its own leftover. Only a holder older than the
# refusal goes: one that came up since is the phone's new session.
adbtunnel_uid=$(id -u adbtunnel)
refusals=$(journalctl --since -3min -o short-unix _COMM=sshd-session _UID="$adbtunnel_uid" 2>/dev/null |
    sed -n 's/^\([0-9]*\)\..*bind \[127\.0\.0\.1\]:\([0-9]*\): Address already in use$/\1 \2/p')

reap_stale_session() {
    port=$1 pid=$2
    refused=$(printf '%s\n' "$refusals" | awk -v port="$port" '$2 == port { t = $1 } END { print t }')
    [ -n "$refused" ] || return 1
    age=$(ps -o etimes= -p "$pid" | tr -d ' ')
    [ -n "$age" ] && [ $(($(date +%s) - age)) -lt "$refused" ] || return 1
    sudo -n kill "$pid" || return 1
    echo "127.0.0.1:$port: ended the stale tunnel session $pid (up ${age} s), the phone was refused the port"
}

for port in 5555 5556 5557 5558 5559 5560 5561 5562 5563 5564 5565; do
    serial=127.0.0.1:$port
    # Only tunnels the app holds: it follows adbd to its new port, while a hand-made tunnel to a
    # Wireless debugging port (Termux, pairing) would be cut off by the restart.
    pid=$(sudo -n ss -Hltnp "sport = :$port" | grep '127\.0\.0\.1:' | grep -o 'pid=[0-9]*' | head -1 | cut -d= -f2)
    [ -n "$pid" ] && [ "$(ps -o user= -p "$pid")" = adbtunnel ] || continue
    # The phone's new session takes the port on its next try, within 10 s; this run leaves it be.
    reap_stale_session "$port" "$pid" && continue
    # Disconnect first: after adbd restarts behind the tunnel (the switch to TCP mode below does
    # that) adb can keep the old connection as "offline", and `adb connect` alone then answers
    # "already connected" and leaves it so.
    if [ "$(adb -s "$serial" get-state 2>/dev/null)" != device ]; then
        adb disconnect "$serial" >/dev/null 2>&1
        timeout 15 adb connect "$serial" >/dev/null 2>&1
    fi
    [ "$(adb -s "$serial" get-state 2>/dev/null)" = device ] || continue
    sync_allowed_wifi "$serial"
    # Ask the port, not service.adb.tcp.port: that property stays 5555 after adbd has been stopped
    # and started again without its TCP listener. Only a clean answer counts: a failed query must
    # not restart adbd under someone's test run.
    # The kernel's socket tables, not nc: Android 12's toybox has no `nc -z` and the Huawei's
    # Android 10 none at all, and either failure read as closed and restarted adbd every minute.
    # 15B3 is 5555, 0A is LISTEN; a table without its header line was not read and proves nothing.
    tables=$(timeout 15 adb -s "$serial" shell cat /proc/net/tcp /proc/net/tcp6 2>/dev/null)
    printf '%s\n' "$tables" | grep -q local_address || continue
    printf '%s\n' "$tables" | awk '$2 ~ /:15B3$/ && $4 == "0A" { found = 1 } END { exit !found }' && continue
    echo "$serial: adbd not listening on 5555, switching to TCP mode"
    timeout 15 adb -s "$serial" tcpip 5555
done
