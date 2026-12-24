<p align="center">
  <img src="https://raw.githubusercontent.com/J4K-iTeach/LeafHost/main/docs/assets/banner.svg" alt="LeafHost — run your bots locally on your phone" width="100%">
</p>

# LeafHost V0.6.7

**Local bot hosting for Android.** LeafHost runs Telegram and Discord
bots directly on your phone — no cloud server, no account, and no
monthly fee. Your code, databases, and tokens stay on your device.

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
| Smart + Hypersonic | Performance is part of the LeafHost system and runs on your own device: a Smart governor scales concurrency, pools and log rate to battery, charging and phone temperature (Boost / Normal / Eco), screen-off running is protected by wake/Wi-Fi locks and a 60-second watchdog, and anti-spam (cooldown + log coalescing) is now an enable toggle in Settings. |
| Faster response | Shorter connect/pool timeouts with fast retry, 64 concurrent Telegram updates, a faster outgoing rate gate, 0.25-second per-user cooldown, snappier Python thread switching, and faster live-log refresh. |
| Clean first startup | The Telegram template no longer prints the PTBUserWarning on start. Library warnings are filtered in templates and shown as WARN, never ERROR, in Live Logs. |
| Stability | Connection pools and concurrency are tuned for stable response on mid-range phones instead of maximum numbers that cause thrashing. |

## Key Features

- **Multi-language runtimes** — Python with pip, Node.js 18 and
  TypeScript with npm, Java with Maven, PHP with Composer, and prebuilt
  Go Android binaries.
- **24/7 local hosting** — foreground service, crash auto-restart,
  instant Stop/Restart, and single-instance protection. Closing or
  swiping the app away does not stop running bots.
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
