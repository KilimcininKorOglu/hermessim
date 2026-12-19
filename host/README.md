# HermesSIM Host — developer notes (GPL-3.0-or-later)

Runs on the rooted spare phone that holds the SIM (package `com.keremgok.hermessim.host`).
Users install one APK (`host/release.sh` builds it): before root it is a compatibility check, after root it installs
its own Magisk module. The steps below are the developer loop over adb.

| Part                                                         | What it does                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                              |
|--------------------------------------------------------------|---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `daemon/` — `hermessimd` (Rust, NDK; see `daemon/README.md`) | Only root process. Owns in-call mixer state: `CALL_START <session>` applies the profile's capture route, the session's in-call music mixer and both device mutes; `CALL_END` restores. Re-applies a control when the vendor HAL rewrites it (ALSA control events). Clears device mutes at start, exit and on client loss. Socket `@hermessimd` (root + app uid only).                                                                                                                                                                                                                                                                                                                                                     |
| `android/` — host app (Kotlin, priv-app)                     | Non-UI `InCallService` (CONTROL_INCALL_EXPERIENCE) maps the active call's SIM slot to the voice session and drives the daemon; `HostService` keeps the daemon connection and sends the device profile (`profiles/`); BLE GATT + L2CAP link to the phone (`BleLink`, `AudioBridge`, `Relay`); call audio paths: `AudioRouter` holds the daemon's audio socket and sends on the path the phone's latest packet came on, `InternetPath` (STUN, `Turn`, probes, sealed datagrams) is the internet path, with `PathStandby` (its standby on mobile data, rules in `StandbyCore` and `FailOver`), `wire/AudioPacket.kt` and `wire/Stun.kt` are their pure codecs; box mode, battery care, SIMs, guided call test (`VoiceGate`). |
| `magisk/` — module                                           | Installs the app as a privileged system app + privapp whitelist, sepolicy rule, starts the daemon with the app's uid, silence policy at boot (DND total silence, no haptics/system sounds, Samsung call end/connect/waiting tones off, zero ring/notification/system volume), runtime permissions, Doze exemption.                                                                                                                                                                                                                                                                                                                                                                                                        |
| `zygisk/` — call-end wake guard                              | Zygisk library (`jni/guard.cpp`, one per ABI under the module's `zygisk/`) that loads `hermessim-guard.dex` (Java, `android/guard`) into system_server. While box mode is on, it drops the wake call Telecom makes at the end of a call. See "Call-end wake guard" below.                                                                                                                                                                                                                                                                                                                                                                                                                                                 |

Build and install (phone on USB, rooted with Magisk):
```
host/daemon/build.sh
host/zygisk/build.sh
(cd host/android && ./gradlew assembleDebug)
host/magisk/build.sh            # refuses if the APK asks for a non-whitelisted privileged permission
adb push host/magisk/out/hermessim-host-<ver>.zip /data/local/tmp/
adb shell su -c 'magisk --install-module /data/local/tmp/hermessim-host-<ver>.zip' && adb reboot
```
Logs: `adb logcat -s hermessimd HermesSimHost`, boot script log `/data/local/tmp/hermessim-service.log`.

Daemon commands (debug client `--client "A|SLEEP n|B"`): `HELLO`, `STATUS`, `SET <key> <value>`,
`CALL_START <session>`, `CALL_END`, `IFSTATS <iface>` (hotspot data counter), `NEIGH <iface>` (hotspot devices),
`CHARGE <target>` / `CHARGE?` (battery care; 100 = off), `NETCYCLE <seconds>` (airplane mode on for 3-30 s, then
off, from a detached script: a client's "Reconnect the network").
Host service debug actions (root only, the service is not exported): `PAIR`, `STATUS`, `INJECT_SMS --es from --es body`.

## Call-end wake guard

At the end of every call, Telecom turns the screen on, even in box mode (MediaTek Telecom: `TelecomWakeLock.wakeUpScreen`, which calls `PowerManager.wakeUp` inside system_server). Root alone cannot stop this: the daemon can only turn the screen off again after it is on. The module's Zygisk library stops the wake call before it happens:

1. Zygisk loads `zygisk/<abi>.so` into zygote. In every app process, the library unloads itself at once.
2. In system_server, the library loads `hermessim-guard.dex` and starts `WakeGuard` (`android/guard`).
3. `WakeGuard` finds Telecom's application. Then it puts `WakeFilter` between that application's `PowerManager` and the power service.
4. `WakeFilter` drops `wakeUp` while `sys.hermessim.box` is `1`. Every other call goes through unchanged. A wake call also goes through when box mode is off or the property cannot be read.
5. The daemon sets `sys.hermessim.box` when the app applies or restores box mode (`POWERKEY`). The guard sets `sys.hermessim.guard=1` once the change is in place.

The host log shows each step: `box mode: call-end wake guard loaded|on|off`, `box mode: Telecom wakeUp dropped|passed`, and the daemon's `box mode: call-end wake guard on|off` when box mode is applied.

Each time the display turns on in box mode, the host log names what turned it on: `box mode: what turned the display on: guard on|off; wake …; apps …; screen locks …`. The three sources cover the 3 s before the display turned on: the power manager's `Waking up from` lines (`logcat -b system`), the apps that turned the screen on (`dumpsys appops --op TURN_ON_SCREEN`) and the screen wake locks (`dumpsys power`). A source that could not be read shows `unreadable`. A source whose lines this code does not know shows them raw after `unparsed:`. When diagnostics are on, a display-on within 10 s of a call's end also goes to the server as the `call_end_wake` report, once per cause on each firmware.

Zygisk must be on:
- **Magisk:** Settings → Zygisk on, then restart the phone.
- **KernelSU or APatch:** install a Zygisk implementation (for example Zygisk Next), then restart the phone.

Without Zygisk the host works as before, and the screen still turns on briefly at the end of a call (box mode turns it off again).

If the phone stops at the boot logo after this change, hold Volume Down while it boots. Magisk then starts in safe mode with all modules off. Remove the module there, or turn Zygisk off.

## Battery care

The target is one percentage, in the host setup screen and in the client's Host tab. The daemon derives the band:
**60% means charge below 57%, hold at 60%, drain above 62%**; 100% turns it off. It probes the standard
`power_supply` class, not a charger chip:

1. `charge_behaviour` with `inhibit-charge` (Linux 5.16 ABI): USB input stays on and the battery stops charging —
   the closest the kernel offers to true bypass.
2. A cap node (`charge_control_end_threshold`, Samsung `batt_full_capacity`, `charge_stop_level`, ...) plus a cut
   node (`charging_enabled`, `input_suspend`, `batt_slate_mode`, ...): stop at the target, cut above the drain
   threshold and release at the target. Without a cap the cut cycles between resume and target.
3. Cap or cut alone when that is all the phone exposes.

No per-device kernel or I2C profile is required. On phones without `charge_behaviour` this protects the battery by
cycling the charger; it cannot guarantee 0 mA. Every control is released at daemon start, exit, below 15% and when
the limit is off; `service.sh` and `Retire.kt` also reset the known nodes after a crash or when the phone is given
back.

## Hard-won lessons (S20 FE SM-G780G, Android 13, Oct 2026)
- **Privileged permissions must be whitelisted before the APK asks for them** (`ro.control_privapp_permissions
  =enforce`): ship new privileged permissions only through the module (XML + APK together). `build.sh` checks.
- **Android caches the parse of system apps** in `/data/system/package_cache` and ignores mtime for the system
  partition: `customize.sh` deletes our entry, otherwise an updated APK keeps its old permissions.
- Quick iterations: `adb install -r` installs an update over the system app (keeps privileged status) — only when
  no new privileged permission is requested.
- A running daemon binary can't be overwritten ("Text file busy"): copy beside it, `mv -f` over it, `pkill -x
  hermessimd` (service.sh restarts it in 2 s).
- Android 13: `onTetheredInterfacesChanged` gets `Set<TetheringInterface>` (name via `getInterface()`), and
  `onClientsChanged` is empty without NETWORK_SETTINGS — devices come from the kernel ARP table (`NEIGH`).
  `hostapd_cli` from root times out; `dumpsys wifi` works but costs ~360 ms / 200 KB.
- Reflection proxies for framework callbacks must answer `hashCode`/`equals`/`toString`.
- Samsung call tones (`call_end_tone`, `call_conn_tone`, `volume_waiting_tone`) play outside the muted voice path.
Debug client (root): `adb shell su -c '/data/adb/modules/hermessim-host/hermessimd --client "STATUS"'`.
If a module change ever stops the phone booting: adb comes up before the framework —
`adb shell su -c 'magisk --remove-modules'` removes modules and reboots.
