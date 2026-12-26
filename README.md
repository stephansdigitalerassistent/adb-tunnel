# adb tunnel

One icon that exposes this phone's wireless adb to the assistant server, and nothing else.

Pressing it switches Wireless debugging on, finds adbd's current port, and holds a reverse SSH
tunnel — server `127.0.0.1:5555` → phone adbd — plus a local forward — phone `127.0.0.1:8088` →
server `127.0.0.1:8188` (the CCU3 home app relay, so `http://localhost:8088` works on the phone
over mobile data and Wi-Fi alike) — in a foreground service with a Stop button.

The launcher icon opens a small screen (*adb tunnel*): the app icon, *Tunnel starten*, which starts
the same persistent tunnel as `am start` (it stays on through restarts and updates until Stop),
*Tunnel stoppen*, and *Aktualisieren* / *Update prüfen*. The assistant status, next-steps and
profile cards (fed from `http://127.0.0.1:8790/status`, the phone boot loader; cleartext is allowed
for `127.0.0.1` and `localhost` only) are still built but hidden (`SHOW_ASSISTANT_CARDS` in
`TunnelActivity`). Its
content is capped at 560 dp and centered, so it stays readable on wide tablets such as the Boox Note
Air4 C, and it redraws only what changed, which keeps color e-ink panels from flashing. Any other start —
`adb shell am start -n ch.heuscher.adbtunnel/.TunnelActivity` with or without extras, or a USB
attach — shows no screen and starts the persistent tunnel described below; started again that way
it only reports the status.

Once started it stays on until Stop is pressed: it comes back by itself after the phone restarts
— before anyone unlocks it, so a phone that restarts for a system update at night is reachable
again without its owner — after an app update, and after Android kills it or it crashes. For that
the login key lives in device-protected storage: the phone's PIN no longer guards it, only the
phone itself. (Versions up to 1.0.35 kept it behind the PIN; it is moved the first time the new version runs
unlocked, which installing the update over adb already is.) After Stop it stays
off — through restarts too — until it is started again with `am start` or *Tunnel starten*. After a restart adbd still needs Wi-Fi
once (see below); the tunnel waits for it and says so.

Android asks "Debugging über WLAN in diesem Netzwerk zulassen?" the first time Wireless debugging
comes on at a Wi-Fi access point. The app remembers allowed access points (by BSSID) and, since
`1.0.77` (`a8c5ea8`), automatically switches Wireless debugging on for new access points as well
(`autoAllowNewWifi`, enabled by default in `tunnel` prefs, waiting until the device is unlocked and
rate-limited with a 10-minute per-BSSID cooldown). When `autoAllowNewWifi` is disabled, it only
enables Wireless debugging on remembered access points, and the notification's *Ask for this Wi-Fi*
button brings the question up on purpose (switching Wireless debugging off and on) so it can be
answered once — with *Immer in diesem Netzwerk zulassen* ticked. Android remembers the access
point, not the Wi-Fi name: with a router plus an extender, each counts separately.

Some phones also ask again although the access point was allowed: a Galaxy S10+ on Android 12 cannot
read its own list after a restart and asks every time. For both cases the app has a small
accessibility service that presses *Allow* on this question when it matches a remembered access
point — or any new access point while `autoAllowNewWifi` is on (with a 10-minute per-BSSID cooldown;
connecting still requires an authorised ADB key). When `autoAllowNewWifi` is off, a new access point
stays a person's decision. The app
switches the service on by itself (same WRITE_SECURE_SETTINGS grant), and only for the minute after
it switches Wireless debugging on; it goes off again after that, once the question is answered, and
on *Stop*. Banking apps (UBS Access) refuse to start while an unknown accessibility service is on.
While on it shows under Settings → Accessibility → Installed apps as *adb tunnel: allow known Wi-Fi*.
The question cannot be answered before the phone's first unlock after a restart, so when Android
switches Wireless debugging back off then, the access point stays allowed and the tunnel asks again
once the phone is unlocked.

## The server side

The phone logs in as `adbtunnel`, an account that can only listen on its own loopback port and open
a local forward to `127.0.0.1:8188`: `/sbin/nologin` shell, and a `Match User adbtunnel` block in
`/etc/ssh/sshd_config` with `AllowTcpForwarding yes`, `PermitOpen 127.0.0.1:8188`,
`PermitListen 127.0.0.1:5555 127.0.0.1:5556 127.0.0.1:5557 127.0.0.1:5558 127.0.0.1:5559 127.0.0.1:5560 127.0.0.1:5561 127.0.0.1:5562 127.0.0.1:5563 127.0.0.1:5564 127.0.0.1:5565`,
`PermitTTY no` and `ForceCommand /sbin/nologin`. Each phone's key is further pinned to one listen
port and the `8188` forward:

```
restrict,port-forwarding,permitopen="127.0.0.1:8188",permitlisten="127.0.0.1:5555" ecdsa-sha2-nistp256 AAAA… adbtunnel-SM-S916B
```

The listen address must be given as `127.0.0.1`; `localhost` or no address is refused. The same
block has `ClientAliveInterval 300` / `ClientAliveCountMax 3`, so a session lost with a network change
frees the port within about 15 min and the phone's new session can take it. Until then the app logs
in fine but gets "remote port forwarding failed", and retries. Pinging more often would free the
port sooner, but every ping wakes a sleeping phone: at 60 s a P20 Pro woke about once a minute, and at
10 s Huawei's PowerGenie flagged the app. A change here reaches a phone only with its next login;
running sessions keep the old value.

Retries are paced so that a tunnel that cannot come up does not drain the phone. The first 2 min of
failing stay awake with a try every 10 s, then the phone sleeps between tries: 1, 2, 4 and 8 min, then
every 10 min. A new network or the screen coming on starts over, and while the screen is on the tries
stay quick. With no network at all nothing is tried and nothing is held until one comes; with Wi-Fi
switched on, though, the phone wakes after 3, 6, 12 and 24 min, then every 30 min, for 20 s and a
Wi-Fi scan each (`OfflineWakes`), so a phone that lost its access point while asleep finds it again
(with Wi-Fi off it only checks every 30 min). Every wake
lock is timed, so no path can keep a phone awake for more than 10 min at a stretch. The cost: on an
idle phone that stays on the same network, a port held for 15 min can come back up to 10 min late.

Those 15 min are not guaranteed: while adb on the server keeps knocking on the dead port, sshd never
sends its probe, and such a session has held the port for 16 min, until TCP gave up. So the server
script below also watches for logins refused their port ("Address already in use" from an
`adbtunnel` session) and ends the older session holding it. Each key may only listen on its own
port, so that holder can only be the same phone's leftover. The phone is back within about a minute.

### Dynamic ports (`remotePort=0`)

Instead of a fixed port, a phone can let sshd pick a free one. Set `remotePort` to `0` with
`adbtunnel://pair?...&remotePort=0` (the setup screen shows "Remote-Port: dynamisch") or
`am start ... --ei remotePort 0`. The app then asks for a forward on `127.0.0.1:0` and opens an exec
channel. The key's forced command, `server/adbtunnel-session.sh` (installed as
`/usr/local/bin/adbtunnel-session`), finds the port its sshd listens on and records it in
`/run/adbtunnel/devices/<deviceId>.json`. It answers `PORT=<n>`, and the app shows that port in its
notification. The entry stays while the session lasts. When the session ends it is removed, unless a
newer session of the same phone has replaced it already. The key names the phone, so a phone cannot
register as another one:

```
restrict,port-forwarding,permitopen="127.0.0.1:8188",permitlisten="127.0.0.1:*",command="/usr/local/bin/adbtunnel-session chantal" ecdsa-sha2-nistp256 AAAA… adbtunnel-chantal
```

The `Match User adbtunnel` block then needs `PermitListen 127.0.0.1:*`, and the fixed-port keys keep
their pinned `permitlisten="127.0.0.1:5555"`. `ForceCommand` would replace each key's `command=`, so
it is removed and `adbtunnel`'s login shell is set to `server/adbtunnel-shell.sh` (installed as
`/usr/local/bin/adbtunnel-shell`) instead of `/sbin/nologin`. That gate allows **only** sshd-forced
`/usr/local/bin/adbtunnel-session <deviceId>` calls (with `SSH_ORIGINAL_COMMAND=register`) and
refuses interactive logins, arbitrary commands, and any key without `command=`. The full block,
the key lines and the install steps (including the tmpfiles.d entry for `/run/adbtunnel`) are in
`server/sshd_config.example`.

On the server, `server/adb-device.sh` (installed as `adb-device`) finds the phones by name:

```
adb-device list                     # DEVICE, ENDPOINT, CONNECTED, REMOTE IP of the phones up now
adb-device resolve chantal          # 127.0.0.1:41283, exit 1 when not connected
adb-device exec chantal shell id    # adb -s 127.0.0.1:41283 shell id
```

Entries whose session process is gone are skipped and pruned. `server/test-adbtunnel-session.sh`
tests both scripts with a stub `ss`. Phones on fixed ports work as before. The re-arm script below
still only covers the fixed ports 5555–5565.

## Without Wi-Fi

The SSH tunnel runs over any network, but Android's *Wireless debugging* only runs on Wi-Fi.
adbd's older TCP mode (`adb tcpip 5555`) does not care about the network, and the app tries port
5555 first — but a reboot switches TCP mode off, and a user build does not let it be made
permanent (`persist.adb.tcp.port` is refused). There is no way to fake Wi-Fi without root.

So `server/adb-tcpip-rearm.sh` runs every minute (a systemd timer, installed as
`/usr/local/bin/adb-tcpip-rearm`): whenever a tunnel is up on 5555 to 5565 and the phone behind it
is not in TCP mode, it runs `adb tcpip 5555`. The app sees adbd move and re-points its forward.

**USB debugging must be on as well**, cable or not. When the Wi-Fi goes, Android turns Wireless
debugging off, and if USB debugging is also off it stops adbd altogether — TCP mode included, even
though `service.adb.tcp.port` still reads 5555. The app switches USB debugging on while it runs
(`adb_enabled`, same WRITE_SECURE_SETTINGS grant) and moves its forward to 5555 as soon as TCP mode
answers; the server script checks whether 5555 answers rather than trusting that property.

In practice: after a reboot the phone has to be on a Wi-Fi once until the notification says
*Up … phone :5555*. On remembered access points it enables Wireless debugging automatically; on a
new access point it also auto-allows once the device is unlocked while `autoAllowNewWifi` is on
(default since `1.0.77`). With `autoAllowNewWifi` off, the app leaves Wireless debugging off on
unknown networks and a new access point is allowed once by hand via *Ask for this Wi-Fi* in the
notification. Android keeps its list per access point (BSSID, so a router's 2.4 GHz and 5 GHz
radios and each extender count separately) and the app cannot read it; the same server script reads
it over the tunnel (`dumpsys adb`) and sends it to the app, so the two agree.
From then until the next reboot, mobile data is enough; moving between networks reconnects within about a minute.

```
sudo install -m 755 server/adb-tcpip-rearm.sh /usr/local/bin/adb-tcpip-rearm
sudo install -m 644 server/adb-tcpip-rearm.{service,timer} /etc/systemd/system/
sudo systemctl daemon-reload && sudo systemctl enable --now adb-tcpip-rearm.timer
```

## Android 8.1 to 10

The app installs from Android 8.1 (API 27) on. Up to Android 10 (Huawei's EMUI 12, for one)
there is no Wireless debugging, so the app only looks for TCP mode on 5555 there: no Wi-Fi allowing, no *Ask for this Wi-Fi*, no accessibility service. TCP mode
runs on Wi-Fi and mobile data alike, but **every restart switches it off and only USB brings it
back**: connect a computer and run `adb tcpip 5555`. The server's re-arm cannot help, because it
needs a working adb to send that, and after a restart there is none. Until then the notification
says *adb is not on port 5555*. The tunnel itself does come back on its own and picks 5555 up
within a few seconds of `adb tcpip`.

On setup, the `POST_NOTIFICATIONS` and location grants below do not apply (these versions refuse or
ignore them); `WRITE_SECURE_SETTINGS` still keeps USB debugging on. On Huawei also set Settings →
Battery → App launch → *adb tunnel* to manual with all three switches on, or EMUI stops it.

## Pairing the app with adbd

From Android 11 on the app can be its own adb client, so a phone gets TCP mode back after a restart
without the server and without a cable: on a Wi-Fi Android already allows, Wireless debugging comes
up, and the app sends adbd `tcpip:5555` itself over TLS. That takes one pairing per phone:

1. Settings → Developer options → Wireless debugging → *Pair device with pairing code*. Leave the
   dialog open.
2. Pull down the notification, press *Pair*, type the six-digit code. A toast says how it went.

The *Pair* button only shows while adb is on a Wireless debugging port and the app is not paired, or
adbd has turned its key down: a phone in TCP mode has no use for it. By hand, with the dialog open
(`--ei pairPort` is optional):

```
adb shell am start -n ch.heuscher.adbtunnel/.TunnelActivity --es pairCode 123456 --ei pairPort 37123
```

Once paired the app also grants itself the permissions under *Setting up a phone* that are still
missing, so a phone can be set up with no computer but for the server's half: the SSH public key
and `remotePort` still need adb, or a tunnel already up. The re-arm is tried at most every 5 minutes,
as `tcpip` restarts adbd. A paired key can expire after 7 days without use like any other: set
*Disable adb authorization timeout* in the developer options.

Android 8.1 to 10 have no Wireless debugging and stay with USB. Android 12 and up go on working with the
server's re-arm as before: the app's own one comes first and leaves it nothing to do.

The protocols are in `AdbPairing.kt` (TLS exporter, SPAKE2, AES-GCM), `Spake2.kt` and `AdbTlsClient.kt`.
Conscrypt is bundled because Android's own TLS does not export keying material. Its native library
comes for `arm64-v8a` and `armeabi-v7a`, so the APK no longer installs on an x86 phone or emulator.

## Setting up a phone

```
gh release download ci-latest -R stephansdigitalerassistent/adb-tunnel -p adb-tunnel.apk
adb install -r adb-tunnel.apk
adb shell pm grant ch.heuscher.adbtunnel android.permission.WRITE_SECURE_SETTINGS
adb shell pm grant ch.heuscher.adbtunnel android.permission.POST_NOTIFICATIONS
adb shell pm grant ch.heuscher.adbtunnel android.permission.ACCESS_FINE_LOCATION
adb shell pm grant ch.heuscher.adbtunnel android.permission.ACCESS_BACKGROUND_LOCATION
adb shell am start -n ch.heuscher.adbtunnel/.TunnelActivity          # --ei remotePort 5556 on the Fold, 5557 on the Xperia Z1 Compact, 5558 on the S10+, 5559 on the Note Air4 C, 5560 on the Huawei, 5561 on the Tab S5e, 5562 on the Pixel 6a, 5563 on the Tab S6, 5564 on the Tab S2, 5565 on the tolino vision 6
adb logcat -d -s AdbTunnel | grep 'public key'                        # → the server's authorized_keys
```

Then, on the phone: Developer options → *Disable adb authorization timeout*, so the server's adb
key is not forgotten after seven idle days.

APKs are built only by GitHub Actions and signed with a fixed key from the repository secrets
(`SIGNING_*`), so each build installs over the last and keeps the phone's SSH key.

Next to the APK, CI publishes `version.json` (`versionCode`, `versionName`, `sha256`, `apkUrl`) in the
`ci-latest` release. *Nach Update suchen* in the setup screen fetches it, downloads the APK only from
this repository's releases, checks its SHA-256 and hands it to Android's PackageInstaller, which asks
for confirmation (and, the first time, to allow installs from ADB Tunnel). The hash only guards the
download; Android's check against the fixed signing key is what keeps a foreign APK out.

### Setup link

Without a computer, an onboarding portal can hand the phone a link (or a QR code of it):

```
adbtunnel://pair?host=<HOST>&port=22&user=adbtunnel&remotePort=5558&hostKey=<ecdsa-sha2-nistp256 KEY>&callback=https://<PORTAL>/...&token=<TOKEN>
```

`PairActivity` shows the server, and after a tap stores it, POSTs `{"pubkey": ...}` with
`Authorization: Bearer <TOKEN>` to the `https://` callback, and starts the tunnel. `hostKey` is
needed for any server but the built-in one and must be `ecdsa-sha2-nistp256`. `remotePort=0` lets
the server pick the port, see *Dynamic ports*.

Any web page can open such a link, and the server it names gets full control of the phone. So a link
only chooses the server of a phone that never had a login key or a started tunnel. On a phone
already set up it may name the same server (host, port, user and host key) and change `remotePort`
at most; to move it to another server, clear the app's data first.

### Automatic setup (no computer, no developer options know-how)

*Automatisch einrichten* in `PairActivity` keeps the link for 30 minutes (`PairSetup.savePending`)
and has the person switch on the accessibility service *ADB Tunnel Einrichtung* (`SetupService`).
The link screen does not ask for the notification permission (step 4 grants it); only *Mit Server verbinden*
without the setup does, when it starts the tunnel.
On Android 13+ an APK installed from a file needs App info → ⋮ → *Allow restricted settings* first;
the setup screen explains this and opens App info. A phone that already has `WRITE_SECURE_SETTINGS`
switches the service on by itself.

The service then works through Settings, with a banner at the top saying what is going on:

1. *About phone* → *Build number* seven times (Samsung: under *Software information*; Xiaomi: *MIUI*
   or *OS version*). A PIN prompt is left to the person.
2. Developer options → *Wireless debugging* → switch on → *Allow* on this Wi-Fi (the access point is
   added to `AllowedWifi`, so `AllowDialogService` answers for it later). The question's box is
   `com.android.systemui:id/alwaysUse` on some phones and the framework's `android:id/alwaysUse` on
   others (the Boox); failing both, the one checkbox and the last of two buttons, and only in a
   window that names one access point and no adb key.
3. *Pair device with pairing code*: reads the six-digit code and port from the dialog and pairs
   `SelfAdb` with them.
4. Over that adb: `WRITE_SECURE_SETTINGS`, location and notification permissions, Doze's allow
   list and unrestricted background use (`RUN_ANY_IN_BACKGROUND`, the *Unrestricted* battery
   setting) (`SelfAdb.grantPermissions`).
5. Saves the link's server, POSTs the key to the callback, starts the tunnel, goes Home and switches
   itself off (`disableSelf`).
6. When the tunnel is up the server connects with its own adb key, and Android asks *Allow USB
   debugging?* once. A link with `adbFingerprint=` (the MD5 fingerprint that question shows,
   `AA:BB:…`, 16 bytes) lets `AllowDialogService` tick *Always allow from this computer* and press
   *Allow* for that key, and for no other, within 10 minutes of the tunnel coming up (`ServerAdbKey`).
   A different key's question is left to the person. Without the parameter the person answers it.

Entries are found by their title in German, English, French and Italian (`SetupScreen`, unit tested);
a title it does not know, or a page that does not scroll to it, gets a banner telling the person what
to tap, and the service continues once the screen moves on. It needs Wi-Fi, does nothing without a
fresh request, reads only `com.android.settings` and `com.android.systemui`, and gives up after
10 minutes. Steps already done (developer options on, already paired) are skipped.

Onyx Boox e-readers freeze the whole CPU 2.5 s after the screen stops changing
(`sys.onyx.idledelay`) and refuse every wake lock then, Android's own included. If the Wi-Fi drops
during such a freeze it stayed down until someone woke the Boox (seen 2026-12-05 on the Note Air4 C:
22 minutes offline right after setup). The offline wakes above are meant for that; whether the
freeze lets their alarm and scan through is still to be seen on a Boox.

## Screen capture over the tunnel

JSch's reverse port forward runs at roughly 0.2 MB/s, so pulling a raw `screencap -p` PNG (8–10 MB on
a 1080p screen) takes 4 to 7 seconds per frame. Server tools therefore use `.gemini/skills/adb-remote-control`
(`fast_capture.get_screen_image()` / `adb_remote.py shot`), which automatically starts the on-device
`FastStream` hardware H.264 encoder on the first capture (~0.9 s cold start, <1 ms on subsequent
frames in the same process) and only falls back to `/sdcard` PNG pull if `FastStream` cannot start.
