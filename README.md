# theanineAndroid

Xposed module that keeps scoped Android apps alive in the background with a pausable media notification.

[![License: MPL 2.0](https://img.shields.io/badge/License-MPL_2.0-0060DF?style=flat&logo=mozilla&logoColor=white&labelColor=202124)](https://opensource.org/licenses/MPL-2.0)

## Requirements

- Android 8.0+ (API 26+)
- LSPosed or compatible Xposed framework

## Setup

1. Install and enable the module in LSPosed.
2. Add target apps to the module scope.
3. Force-stop or relaunch each target app.

No config file is needed. Only the main process of each scoped app is hooked (`packageName == processName`).

## Mechanisms

Each layer degrades cleanly when its permission is absent:

- **FGS pinning**: scans main-process manifest services (enabled, no permission, non-isolated, non-external), ranks by type (`mediaPlayback`, `specialUse`, `remoteMessaging`, `systemExempted`, `dataSync`, untyped on pre-API 34 or targetSdk < 34), checks API 28/34 permissions, falls back after failure or 5s timeout, rewrites `START_NOT_STICKY` to `START_STICKY`, and blocks self-stop/demotion while active.
- **Audio loop**: static looping 48 kHz stereo 16-bit PCM `AudioTrack` (`USAGE_MEDIA`, volume `1.0`) alternating `+2`/`-2` LSB per frame (~-84 dBFS at 24 kHz) to avoid silence suppression.
- **MediaSession**: active `theanine` session with ongoing low-importance `MediaStyle` notification (`theanine_media`, id `0x74686561`).
- **WakeLock** (optional): non-reference-counted `PARTIAL_WAKE_LOCK` if `WAKE_LOCK` is held.
- **Overlay** (optional): 1x1 transparent, non-touchable `TYPE_APPLICATION_OVERLAY` view if overlay permission is granted.
- **Trim suppression**: drops `Application.onTrimMemory` calls at or above `TRIM_MEMORY_UI_HIDDEN`.
- **Watchdog**: checks every 45s while active and restores stopped layers (and FGS when an activity is resumed).

## Controls

Toggle pause/resume from the notification `Pause`/`Play` button (`<package>.theanine.TOGGLE`) or system media controls. Pausing stops the audio loop, wake lock, overlay, and promoted FGS.

## Notes

- Target apps must already hold optional permissions; the module does not grant them.
- `USAGE_MEDIA` and `MediaSession` appear in system media controls and can affect audio focus.
- On API 33+, missing `POST_NOTIFICATIONS` may hide the standalone toggle notification when no FGS is active.
- `START_STICKY` rewriting applies to all services in the scoped app's main process.