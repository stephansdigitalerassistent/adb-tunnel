#!/bin/bash
# Restricted login shell for the `adbtunnel` user (install as /usr/local/bin/adbtunnel-shell).
#
# Replaces /sbin/nologin so sshd can execute per-key `command="/usr/local/bin/adbtunnel-session <id>"`
# entries without giving `adbtunnel` a real shell. Any interactive login, arbitrary command, or key
# missing `command=` (where SSH_ORIGINAL_COMMAND is unset) is refused immediately.
set -u

if [ "$#" -ne 2 ] || [ "$1" != "-c" ]; then
    echo "adbtunnel-shell: refused" >&2
    exit 1
fi

# sshd sets SSH_ORIGINAL_COMMAND only when authorized_keys forced the command via command=.
# TunnelService.kt always opens the exec channel with "register".
if [ "${SSH_ORIGINAL_COMMAND:-}" != "register" ]; then
    echo "adbtunnel-shell: refused" >&2
    exit 1
fi

cmd=$2
if [[ $cmd =~ ^/usr/local/bin/adbtunnel-session[[:space:]]+([A-Za-z0-9._-]{1,64})$ ]]; then
    device=${BASH_REMATCH[1]}
    session_bin=${ADBTUNNEL_SESSION_BIN:-/usr/local/bin/adbtunnel-session}
    exec "$session_bin" "$device"
fi

echo "adbtunnel-shell: refused" >&2
exit 1
