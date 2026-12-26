<p align="center">
  <img src="https://raw.githubusercontent.com/J4K-iTeach/LeafHost/main/docs/assets/banner.svg" alt="LeafHost — run your bots locally on your phone" width="100%">
</p>

# LeafHost V0.6.7

**Professional local bot hosting for Android.** LeafHost runs Telegram
and Discord bots directly on your own device — no cloud server to rent,
no account to register, and no monthly fee. Your source code,
databases, and bot tokens remain in app-private storage on your phone,
while the built-in Smart + Hypersonic performance system keeps replies
fast and stable, including with the screen off.

<table>
  <tr>
    <td width="20%" align="center" valign="top"><img src="https://raw.githubusercontent.com/J4K-iTeach/LeafHost/main/docs/assets/screenshots/1-home.png" width="100%" alt="LeafHost Home"><br><strong>Home</strong></td>
    <td width="20%" align="center" valign="top"><img src="https://raw.githubusercontent.com/J4K-iTeach/LeafHost/main/docs/assets/screenshots/2-bots.png" width="100%" alt="LeafHost My Bots"><br><strong>Bots</strong></td>
    <td width="20%" align="center" valign="top"><img src="https://raw.githubusercontent.com/J4K-iTeach/LeafHost/main/docs/assets/screenshots/3-logs.png" width="100%" alt="LeafHost Live Logs"><br><strong>Live Logs</strong></td>
    <td width="20%" align="center" valign="top"><img src="https://raw.githubusercontent.com/J4K-iTeach/LeafHost/main/docs/assets/screenshots/4-database.png" width="100%" alt="LeafHost Database"><br><strong>Database</strong></td>
    <td width="20%" align="center" valign="top"><img src="https://raw.githubusercontent.com/J4K-iTeach/LeafHost/main/docs/assets/screenshots/5-settings.png" width="100%" alt="LeafHost Settings"><br><strong>Settings</strong></td>
  </tr>
</table>

## What's New

| Area | Change |
|---|---|
| Smart + Hypersonic performance | Performance is now part of the LeafHost system itself and runs on your own device. A Smart governor scales concurrency, connection pools, and log rate to battery level, charging state, and phone temperature across three states — Boost, Normal, and Eco — so the phone delivers maximum sustainable power without thermal throttling. |
| Screen-off stability | Bots keep running with the screen off or after LeafHost is swiped from Recents, protected by a foreground service, CPU wake and Wi-Fi locks, and a 60-second watchdog that revives a killed process in about a minute. |
| Anti-spam control | Per-user cooldown and log coalescing are now an enable toggle in Settings > Performance, on by default. Turning it off answers every message and shows every log line separately. |
| Faster, cleaner response | Shorter connect and pool timeouts with fast retry, up to 64 concurrent Telegram updates, and a clean first startup: templates no longer print library warnings, and warnings are shown as WARN, never ERROR, in Live Logs. |

## Key Features

- **Multi-language runtimes** — Python with pip, Node.js 18 and
  TypeScript with npm, Java with Maven, PHP with Composer, and prebuilt
  Go Android binaries, each with ready Telegram and Discord templates.
- **24/7 local hosting** — foreground service, desired-state resume,
  crash auto-restart, instant Stop/Restart, and single-instance
  protection. Closing the app, swiping it from Recents, or turning the
  screen off does not stop running bots.
- **Smart + Hypersonic performance** — a built-in governor that adjusts
  concurrency, connection pools, and log rate to your device, with no
  mode switching required.
- **Structured projects** — import a complete bot as a `.zip` with
  folders preserved, or build one in the file manager.
- **Package installers** — pip, npm, Maven, and Composer with download
  verification, installed lists, and uninstall.
- **Advanced code editor** — syntax highlighting, find and replace,
  go-to-line, and a Python syntax check.
- **SQLite database tools** — table browser, read-only query console,
  row editor, import/export, backup, and restore.
- **Formal live logs** — level filters, search, pause, and Copy error.
- **Backup and restore** — export or share a complete bot backup, with
  secrets excluded by default.
- **No login** — a local LeafHost ID is your identity. Bot tokens and
  secrets stay on your phone.

## Download

| APK | Recommended for |
|---|---|
| `LeafHost-arm64-v8a.apk` | **Most phones** — modern 64-bit ARM devices (Python 3.13) |
| `LeafHost-armeabi-v7a.apk` | Older 32-bit ARM phones (Python 3.11) |
| `LeafHost-x86.apk` | 32-bit x86 emulators (Python 3.11; JavaScript/TypeScript unavailable) |
| `LeafHost-x86_64.apk` | 64-bit emulators and Chromebooks (Python 3.13) |
| `LeafHost-universal.apk` | All architectures in one APK (Python 3.11) |

Not sure which file to choose? Download **`LeafHost-arm64-v8a.apk`**.

## Installation

1. Download the APK for your device from the assets below.
2. Install it over your current LeafHost. No uninstall is required;
   your bots, databases, and settings are kept.
3. Open LeafHost, create or import a bot, install its packages from
   the **Pkgs** tab, and press **Start**.

**Requirements:** Android 8.0 or above. For uninterrupted 24/7
running, allow unrestricted battery for LeafHost when prompted.

---

[Changelog](https://github.com/J4K-iTeach/LeafHost/blob/main/CHANGELOG.md) ·
[README](https://github.com/J4K-iTeach/LeafHost#readme) ·
[Source code](https://github.com/J4K-iTeach/LeafHost)
