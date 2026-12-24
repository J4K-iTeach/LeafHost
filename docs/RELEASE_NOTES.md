<p align="center">
  <img src="https://raw.githubusercontent.com/J4K-iTeach/LeafHost/main/docs/assets/banner.png" alt="LeafHost — run your bots locally on your phone" width="100%">
</p>

# LeafHost V0.6.5

**Local bot hosting for Android.** Run Telegram and Discord bots directly
on your phone — no cloud server, no login, and no monthly fee.

## What's new in V0.6.5

- **Simpler LeafHost** — website/domain hosting and Alerts have been
  removed completely, from the app, Settings, and the relay.
- **pip installs reflect immediately** — packages installed from the
  textbox, Quick Install, or requirements.txt now appear in
  **INSTALLED FOR THIS BOT** right away, without leaving the screen.
- **Stronger pip textbox** — install several packages at once
  (`pyrogram telethon`), paste a full `pip install ...` line, use
  version specs such as `name >= 1.0`, or install from a direct
  `.whl` link.
- **Database reorganized** — Tables, Query Console (query, Run, and
  result together), Manage Database, project files, and backups.
- **Settings reorganized** — grouped cards: General, Performance,
  24/7 Running, App, About, LeafHost ID, Backup, Report a Bug, and
  Privacy & Legal.

## Highlights

- **Multi-language runtimes** — Python with pip, Node.js 18 and
  TypeScript with npm, Java with Maven, PHP with Composer, and prebuilt
  Go Android binaries
- **24/7 local hosting** — foreground service, crash auto-restart,
  instant Stop/Restart, and single-instance protection; closing or
  swiping the app away does not stop running bots
- **Package installers** — pip, npm, Maven, and Composer with download
  verification, installed lists, and uninstall
- **Advanced code editor** — syntax highlighting, find and replace,
  go-to-line, and a Python syntax check
- **SQLite database tools** — table browser, read-only query console,
  row editor, import/export, backup, and restore
- **Formal live logs** — level filters, search, pause, and Copy error
- **Backup and restore** — export or share a complete bot backup, with
  secrets excluded by default
- **No login** — a local LeafHost ID is your identity; bot tokens and
  secrets stay on your phone

## Download

| APK | Device |
|---|---|
| `LeafHost-arm64-v8a.apk` | **Recommended** — modern phones (Python 3.13) |
| `LeafHost-armeabi-v7a.apk` | Older 32-bit ARM phones (Python 3.11) |
| `LeafHost-x86.apk` | 32-bit x86 emulators (Python 3.11; JavaScript/TypeScript unavailable) |
| `LeafHost-x86_64.apk` | 64-bit emulators and Chromebooks (Python 3.13) |
| `LeafHost-universal.apk` | All architectures in one APK (Python 3.11) |

Not sure which file to choose? Download **`LeafHost-arm64-v8a.apk`** and
install it over your current LeafHost — no uninstall needed, and your
bots and databases are kept.

Android 8.0 and above ·
[Changelog](https://github.com/J4K-iTeach/LeafHost/blob/main/CHANGELOG.md) ·
[Source code](https://github.com/J4K-iTeach/LeafHost)
