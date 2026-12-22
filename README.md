<p align="center"><img src="docs/assets/banner.svg" alt="LeafHost banner" width="100%">
</p>

<h1 align="center">LeafHost</h1>

<p align="center">
  <a href="https://github.com/J4K-iTeach/LeafHost/releases/tag/leafhost-latest"><img src="https://img.shields.io/badge/release-leafhost--latest-brightgreen" alt="GitHub release: leafhost-latest"></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-MIT-blue" alt="License: MIT"></a><img src="https://img.shields.io/badge/Android-8%2B%20(API%2026)-green" alt="Android 8+ (API 26)"><img src="https://img.shields.io/badge/ABI-all%20architectures-lightgrey" alt="all architectures: arm64-v8a, armeabi-v7a, x86, x86_64, universal"><img src="https://img.shields.io/badge/version-0.6.0%20BETA-orange" alt="Version 0.6.0 BETA">
</p>

<p align="center"><strong>Run Telegram and Discord bots on your own phone — no cloud hosting bill, no login.</strong></p>

LeafHost is a local bot-hosting app for Android. Your bots run on your
device, using its CPU, RAM, storage, battery and internet connection, instead
of a rented server. Create a bot from a template or import your own code,
install packages in-app, press **Start**, and watch formal live logs with Copy error — all on the
phone in your hand. Bots can also receive **webhooks** and serve a small
**website** through a public address, with health monitoring, crash
auto-fix and optional alerts (off by default).

**[Changelog](CHANGELOG.md)** · **[Project structure](docs/STRUCTURE.md)** ·
**[Release notes](docs/RELEASE_NOTES.md)**

> [!WARNING]
> **BETA — V0.6.0**
>
> - LeafHost is in beta. Expect rough edges and please report bugs with your
>   device model, Android version and the bot's log output.
> - **Phone test pending:** the current build still needs confirmation on the
>   maintainer's Samsung A05. Do not treat a successful CI build as proof it
>   runs correctly on a real device yet.
> - **Relay connected (V0.4.7):** the app registers its LeafHost ID on
>   launch, syncs disclosed activity metadata and queued bug reports,
>   and sends a silent 60-second heartbeat (running-bot count, app
>   version, platform) while the app/foreground service is alive, so
>   the Owner/Moderators see users online. The Owner/Moderators may
>   also queue moderation commands (file list/view, logs, remote
>   start/stop/restart; file edit is Owner-only with an on-device
>   backup) and follow masked live-log tails of running bots, as
>   disclosed in the Privacy Policy. Bot tokens and env secrets are
>   never uploaded. See [Privacy and moderation](#privacy-and-moderation).

## Screenshots

<table>
  <tr>
    <td width="20%" align="center"><img src="docs/assets/screenshots/1-home.png" width="100%" alt="LeafHost Home"><br><strong>Home</strong></td>
    <td width="20%" align="center"><img src="docs/assets/screenshots/2-bots.png" width="100%" alt="LeafHost My Bots"><br><strong>Bots</strong></td>
    <td width="20%" align="center"><img src="docs/assets/screenshots/3-logs.png" width="100%" alt="LeafHost Live Logs"><br><strong>Logs</strong></td>
    <td width="20%" align="center"><img src="docs/assets/screenshots/4-database.png" width="100%" alt="LeafHost Database"><br><strong>Database</strong></td>
    <td width="20%" align="center"><img src="docs/assets/screenshots/5-settings.png" width="100%" alt="LeafHost Settings"><br><strong>Settings</strong></td>
  </tr>
</table>

## Why LeafHost?

| | Cloud hosting | LeafHost (on your phone) |
|---|---|---|
| Cost | Monthly server / hosting bill | Free — uses the phone you already own |
| Account | Sign-up, login, billing details | No login; a local LeafHost ID only |
| Setup | SSH, panels, deploy pipelines | Install the APK, pick a template, press Start |
| Your tokens | Stored on someone else's server | Stay in app-private storage on your phone |
| Uptime | 24/7, independent of your phone | Only while your phone is on and online |
| Resources | Fixed plan limits | Your phone's CPU, RAM and storage |
| Best for | Production bots that must never sleep | Personal, learning and small community bots |

### 24/7 on your phone — honest limits

Started bots are designed to run 24/7 while your phone is on: closing or
swiping LeafHost away from Recents does **not** stop them. A foreground
service with a persistent notification, desired-state resume after process
kill, app update and reboot, a watchdog health check, wake/Wi-Fi locks and
crash auto-restart keep them alive. For best results allow **unrestricted
battery** when LeafHost asks; on Samsung phones also add LeafHost under
Settings > Battery > Background usage limits > Never sleeping apps.

LeafHost does **not** make your phone a data centre. Bots stop if you stop
them, use Force Stop, the phone is switched off or out of battery, or there
is no internet. If your bot must answer while your phone is off, use cloud
hosting.

### Hypersonic performance — spam-proof local hosting

Bots run on your own device, so LeafHost uses its CPU/RAM directly and is
built to keep working when users spam commands:

- **Concurrent handling:** the Telegram Python template processes up to
  128 updates in parallel (`concurrent_updates`) with a 32-connection
  keep-alive pool; Telegraf templates use a keep-alive agent with the same
  pool size; Discord templates use minimal gateway intents.
- **Per-user anti-spam cooldown** (one answer per user per 0.5s) plus an
  outgoing rate gate in the Telegram template, so a spam burst cannot
  hammer the Telegram/Discord APIs into a flood-wait ban.
- **Spam-proof logs:** identical lines coalesce into a repeat count
  (`message (x1000)`), unique-line floods are sampled per bot with a
  summary line, ERROR lines are never sampled away, file writes are
  buffered and asynchronous, and the Live Logs UI re-renders at most
  about 4 times per second. A bot printing in a tight loop no longer
  freezes the app, fills storage, or gets stopped by a flood guard.
- **Tuned runtimes:** Python thread-switch/GC tuning and batched log
  bridging, Node heap sized to your phone's RAM with a larger libuv
  thread pool, SQLite WAL + cache tuning in templates.
- **Settings > Performance:** Hypersonic (default) or Balanced
  (less battery/heat). Home shows CPU cores, LeafHost RAM use and
  thermal state, with a warning when the phone is hot or nearly flat.

Honest limits still apply: your phone's CPU, RAM, battery, heat and
internet connection are the ceiling, and Telegram (about 30
messages/second per bot) and Discord enforce their own API rate limits
no matter where the bot runs. LeafHost queues and cools down under those
limits instead of crashing or getting banned.

## Features

| Area | What you get |
|---|---|
| Dashboard | Real RAM / storage / battery readings, running-bot count, live-log preview |
| My Bots | Real bot avatars, RUNNING/STOPPED status with uptime, start / stop / restart, search and sort, per-bot storage usage |
| Templates | Telegram, Discord, Echo and Blank templates in Python and Node.js, plus a Telegram TypeScript template — stdlib/`fetch` only, no packages needed to start |
| Import / export | Import `.py`, `.js`, `.ts`, `.php`, `.go`, `.jar` or a structured `.zip` project (full folder tree preserved, entry detected from `main.py`/`bot.py`/`src/index.js`/`package.json`/`Procfile`); file-manager tree with create/rename/delete/edit/upload; export `.zip` preserving structure (env + database optional) |
| Code editor | Advanced in-app editor: syntax highlighting, line numbers, find and replace, undo/redo, go-to-line; Python files get a real compile check before saving, JavaScript a basic check (labelled as such). Save or Save + Restart |
| Health monitor | Per-bot health card (status, uptime, restarts, crashes, last error, log rate, network, battery) with a Home summary; counters stored on-device, memory figures labelled as estimates |
| Crash auto-fix | A crash offers a specific fix on Overview and Logs: install the missing pip/npm package, open the env editor, open the code editor at the faulty line, or restart cleanly — only with your confirmation |
| Webhooks | Optional public webhook address per bot (`/hook/<leafHostId>/<botId>/<secret>`); only a hash of the secret is stored on the relay, payloads (max 256 KB) are held at most 10 minutes and delivered to the bot on your phone (127.0.0.1). See [Privacy](PRIVACY.md) |
| Website hosting | Optional public website per bot (`/site/<leafHostId>/<botId>/<secret>/...`): static `public/`/`www/` folder or the bot process via injected `PORT` (Python/PHP/Go), 1 MiB/2 MiB caps, formal offline page when the phone cannot answer. Anyone with the address can view the site |
| Alerts | Optional crash / unexpected-stop / critical-health / low-battery / update notifications, **off by default**, enabled in Settings > Alerts with per-type switches, quiet hours and duplicate suppression |
| Env editor | `KEY=VALUE` secrets editor in app-private storage; values are masked in logs |
| Live logs | Formal single format `HH:mm:ss LEVEL message` (bot-printed timestamps/levels are normalised, never duplicated), per-bot and All views with bot names, coloured INFO/OK/MSG/DB/WARN/ERROR levels, All/Errors/Warnings filters, auto-scroll, pause, search, **Copy error** (latest error block with bot, version and recent context, secrets masked), copy all, share, clear, capped buffer with file rotation |
| Local database | Per-bot SQLite database (`data.db`), table list with row counts, **row editor** (insert/edit/delete individual rows with type-aware fields and automatic backup), read-only SELECT console, **import** `.db` / `.sqlite` / `.sqlite3` (header + integrity validated, preview, auto-backup of previous, last 3 kept, restore) or `.sql` dump (one transaction), keep extra databases under their own name or in `data/`, export `<bot>-data.db` (WAL checkpointed); **delete database**, delete/clear table, integrity check and vacuum/optimize, each with automatic backup and stop-first confirmation |
| Performance | Hypersonic/Balanced mode, concurrent update handling, per-user anti-spam cooldowns, rate gate under Telegram/Discord API limits, spam-proof coalescing logs, RAM-sized Node heap, thermal/battery governor on Home |
| Runtime stability | Foreground service, **enforced stop** (Python loops/long sleeps that ignore stop are interrupted within seconds; Node timers cleared and stop hooks awaited), **instant smart restart** (V0.5.1: event-driven restart as soon as the old instance confirms it has stopped, adaptive forced stop for code that ignores the stop flag, and a cached token scan so restart does not rescan unchanged source; phone confirmation still pending), single-instance restart, crash capture with copyable error, auto-restart with backoff, scheduled restart, rate-limited log pipeline, 24/7 desired-state resume (swipe-close, update, reboot), watchdog, keep-awake and auto-start on by default |
| Backup | Auto/manual backup of bot code and manifests to a folder you choose (Storage Access Framework, persisted permission) that **survives uninstall**, with restore offered on reinstall; plus per-bot **export/share** to `Downloads/LeafHost` with a manifest and restore from import. Env secrets are excluded unless you explicitly enable including them (off by default); a factory reset wipes the backup folder too |
| Permissions onboarding | Guided setup for notifications, battery **unrestricted**, foreground service, backup folder and boot auto-start, each with live status and an Allow action |
| No login | No account, no password. A copyable LeafHost ID (device identity) lives in Settings |
| Settings | Dark/light theme with the same layout, update checker, About, Privacy / Terms / Acceptable Use, first-run consent |

### Structured .zip projects

A bot does not have to be a single file. Import a `.zip` and LeafHost
preserves the whole folder structure, for example:

```text
my-bot.zip
  main.py            (or src/index.js)
  handlers/
    __init__.py
    start.py
  utils/
    text.py
  data/
  requirements.txt   (or package.json)
  .env
```

- A single top-level wrapper folder (GitHub-style zips) is removed.
- Entry detection: `Procfile`, `package.json` `main`/`scripts.start`,
  `main.py` / `bot.py` / `app.py` / `run.py`, `index.js` / `bot.js`,
  `src/index.*` and similar. The entry file can be changed any time in
  bot **Overview > Entry file**.
- The bot runs with the project root as its working directory, so
  `from handlers.start import ...`, `require('./src/commands/hello')`
  and relative `data/` paths work as they do on a computer.
- Before creating, an import summary shows file/folder counts, detected
  platform, language and entry, and whether `requirements.txt`,
  `package.json` and `.env` were found. A `.env` is imported into the
  Env tab (values masked in logs, never uploaded).
- Generated folders (`node_modules`, `.git`, `__pycache__`, virtualenvs)
  are skipped on import; reinstall packages from the **Pkgs** tab.
  Zip-slip paths are rejected; limits are 5,000 files / 100 MB.
- A database inside the zip (`data.db`, `data/data.db`, or another
  `.db` / `.sqlite` / `.sqlite3` at the root or in `data/`) is detected
  in the import summary and can become the bot's main database.
- **Export .zip** preserves the structure. Env secrets and `data.db`
  are excluded unless you explicitly include them.
- Wizard-created Telegram/Discord Python and Node/TypeScript bots start
  with `handlers/` or `src/commands/`, `utils/` and `data/` folders.

## Languages

| Language | Status | How it runs |
|---|---|---|
| Python 3.13 (`.py`) | ✅ Runs | Embedded CPython via Chaquopy; bots run in threads inside one interpreter |
| JavaScript — Node.js 18 (`.js`) | ✅ Runs | `libnode` (nodejs-mobile) in a separate `:node` foreground-service process, supervised with file-based IPC for logs/state |
| TypeScript (`.ts`) | ✅ Runs | Transpiled on-device with bundled Sucrase, then run by Node.js as above |
| Java dex jar (`.jar`) | ✅ Runs | Dex jars (`classes.dex`, entry class `Main`) join the app classpath. Plain JVM jars cannot run on Android and are reported as needing `d8` conversion |
| PHP (`.php`) | ✅ Runs when bundled | PHP CLI (`libphp.so` + dependency closure) fetched in CI from the official Termux repository for all four ABIs, verified against the package index. The wizard shows **Ready** only when PHP is actually in the installed APK, otherwise **Not in this APK** — never faked. Composer installs in-app (verified) |
| Go (`.go`) | ✅ Prebuilt binary | A prebuilt Android PIE binary named `bot` runs directly. Go source must be cross-compiled on a computer (exact guidance shown in-app); source is not compiled on the phone |

## Package installers

Each bot has a **Pkgs** tab with an in-app installer for its language:

| Ecosystem | Source | Verification | Notes |
|---|---|---|---|
| Python — pip | PyPI | SHA-256 checked against PyPI metadata | Quick-install chips, any pure-Python package (`name`, `name==1.2.3`, `name>=1.0`, extras, pure-Python source packages when no wheel exists), `requirements.txt` install, installed list and uninstall; packages land in the bot's `.leafhost-packages/` on `sys.path` |
| Node / TypeScript — npm | npm registry | Registry integrity hash verified | Quick chips (telegraf, discord.js, axios, ws, dotenv, node-telegram-bot-api), `name@range` semver, **recursive dependencies**, one-tap `package.json` install, uninstall |
| Java — Maven | Maven Central | SHA-1 verified | `group:artifact:version` jars into `libs/`; dex jars join the classpath, plain JVM jars are flagged as needing `d8` |
| PHP — Composer | getcomposer.org | Verified download | Composer phar installed in-app for PHP bots when the PHP runtime is bundled (see Languages) |
| Go modules | — | — | Not installed on the phone; build the Android binary on a computer with its dependencies included |

### Bundled Python packages

These ship inside the APK (installed at build time), so common bots work
with no download at all:

`requests` · `httpx` · `aiohttp` · `python-telegram-bot` · `beautifulsoup4` ·
`python-dotenv` · `schedule`

### Package limits (stated plainly)

- **aiogram cannot run** — it needs the native `pydantic-core` module and
  there is no Chaquopy Android wheel for it yet.
- **discord.py is text-only** — it installs without its native voice helper
  (`audioop-lts`), so text bots work and voice does not.
- **Native npm addons cannot build on the phone** — packages with `.node`
  binaries fail clearly instead of pretending to install. Pure-JS packages
  such as `discord.js` and `ws` work.
- Runtime pip installs **pure-Python wheels only**; native-only Python
  packages must be bundled at build time. Pyrogram/Telethon install
  pure-Python without crypto speedups, so they run slower.

## Install

1. Open the latest release:
   **https://github.com/J4K-iTeach/LeafHost/releases/tag/leafhost-latest**
2. Download the APK for your device architecture (table below) and install
   it (allow "install unknown apps" for your browser/file manager when
   Android asks). **Not sure? Download `LeafHost.apk`.**

   | File | Device | Python | Node.js |
   |---|---|---|---|
   | `LeafHost.apk` | **Recommended** — modern phones (arm64-v8a) | 3.13 | Yes |
   | `LeafHost-arm64-v8a.apk` | Same recommended build | 3.13 | Yes |
   | `LeafHost-armeabi-v7a.apk` | Older 32-bit ARM phones (armv7) | 3.11 | Yes |
   | `LeafHost-x86.apk` | 32-bit x86 emulators | 3.11 | No — no x86 `libnode` upstream; Python/Java only |
   | `LeafHost-x86_64.apk` | 64-bit emulators / Chromebooks | 3.13 | Yes |
   | `LeafHost-universal.apk` | **All architectures** in one APK (biggest file) | 3.11 | Yes, except the x86 slice |

   Why two Python versions? Chaquopy's Python 3.12+ is 64-bit only, so the
   32-bit (`armeabi-v7a`/`x86`) builds use Python 3.11. The universal APK
   carries one Python version for every slice, so it uses 3.11 for widest
   device support; the arm64 build uses 3.13 and is recommended for modern
   phones. Your device ABI and Python version are shown in Settings >
   About.
3. **Upgrading from an old debug-signed build?** Uninstall the old LeafHost
   once first — Android refuses to install over an app signed with a
   different key. Your SAF backup folder survives uninstall, and LeafHost
   offers to restore from it on first launch.
4. From V0.3.2 onward, builds use a **permanent signing key**, so future
   updates install over the previous version with no uninstall needed.

Requirements: Android 8.0+ (API 26). All architectures are built:
`arm64-v8a`, `armeabi-v7a` (armv7), `x86`, `x86_64`, plus a universal APK
with all four (see the download table above).

## Quick start: your first bot

1. **Create** — tap **+ New Bot** and pick a template (for example
   *Telegram — Python*), or import your own `.py` / `.js` / `.ts` file or zip.
2. **Get a token** — message [@BotFather](https://t.me/BotFather) on
   Telegram, send `/newbot`, and copy the bot token it gives you. (For
   Discord, create an application in the Discord Developer Portal and copy
   its bot token.)
3. **Set the token** — open your bot's **Env** tab and add
   `BOT_TOKEN=<your token>`. Never hardcode tokens in code; env values stay
   in app-private storage and are masked in logs.
4. **Install packages (optional)** — open the **Pkgs** tab to add pip/npm
   packages, or install everything from `requirements.txt` / `package.json`
   in one tap. The bundled packages and templates need no install.
5. **Start** — press **Start** on the bot. The foreground-service
   notification confirms it is running.
6. **Watch logs** — open **Logs** to see live output, errors and messages.
   Send your bot a message in Telegram/Discord and watch it arrive.
7. **Keep it alive** — finish the permissions onboarding: allow
   notifications and set battery usage to **unrestricted** so Android does
   not kill LeafHost in the background. Then pick a **backup folder** so
   your bots survive an uninstall/reinstall.

### Bot code contract

Python templates receive `LEAFHOST_STOP`, `LEAFHOST_BOT_DIR` and `BOT_ENV`.
Node/TypeScript templates receive `leafhost.env(key)`,
`leafhost.shouldStop()` and `leafhost.botDir`. Stop is enforced: checking
the stop flag gives the cleanest exit, but Python code that ignores it
(loops, long sleeps) is interrupted by the engine within seconds, and
Node timers are cleared on stop. A bot token pasted directly into code
is accepted and moved to the bot environment (`.env`) automatically on
save, import and start; the source is rewritten to read the environment
and a `.bak` copy is kept.
Log lines starting with `OK `, `MSG `, `WARN `, `DB `, `ERROR ` or `INFO `
get coloured levels in Live Logs.

## Privacy and moderation

LeafHost is **local-first**:

- **No login, no account.** Your identity is a LeafHost ID generated on the
  device.
- **Bot tokens and env secrets never leave the phone.** They are stored in
  app-private storage, masked in logs, excluded from backups by default, and
  never uploaded — not for moderation, not for anything.
- **Moderation is disclosed, not hidden.** To keep illegal use off the
  platform, LeafHost records **activity metadata** (for example bot
  name/language/running state and app activity events), viewable and
  exportable in Settings. This is disclosed in the Privacy Policy and Terms
  and accepted on first run.
- **A separate private Admin app** — used only by the Owner and Moderators —
  reviews that metadata and, for flagged bots, bot files uploaded for
  review. File review **always excludes env/secrets, installed packages and
  databases**, and uploads are size-capped. The Admin app and its relay
  server are private and are **not in this public repository**; this app
  contains no Owner/Moderator panel, no role unlock and no moderation
  credential.
- **Enforcement:** warn, temporary suspend and permanent ban/unban. Only the
  Owner can permanently ban; Moderators can suspend for a maximum of
  **7 days**. A ban/suspension screen with an appeal route is shown in-app.
- **Encryption, honestly:** relay traffic uses TLS and relay data is
  encrypted at rest, but it is **not end-to-end private from platform
  moderation** — the Owner/Moderators can review the disclosed metadata and
  flagged files described above. That is the trade-off that makes moderation
  possible, and it is stated here rather than buried.
- **Relay connected (V0.4.7):** `RELAY_URL` points at the deployed
  relay. On launch the app registers its LeafHost ID and syncs existing
  unsynced activity, queued bug reports, bot-list metadata and its own
  status; a deduped heartbeat then reports online status (running-bot
  count, app version, platform) every 60 seconds while the app process
  and/or the foreground service is alive, backing off silently on
  failure. On launch and on each heartbeat the app also polls the
  moderation command queue (directory listing, file view, log request,
  remote start/stop/restart; Owner-only file edit with a `.bak`
  backup and an activity-log entry) and uploads each running bot's
  masked log tail (max 100 lines). Env/secrets, installed packages
  and databases are always excluded. The client contract is
  documented so the behaviour is auditable.

Read the full texts: [Privacy Policy](PRIVACY.md) · [Terms of Use](TERMS.md) ·
[Relay API contract](docs/RELAY_API.md)

## Build from source

You need:

- **JDK 17**
- **Python 3.13 or 3.11 on your `PATH`** (Chaquopy requires the host Python
  to match the embedded version, major.minor: 3.13 for the 64-bit builds,
  3.11 for the 32-bit and universal builds)
- Android SDK with **NDK 27.2.12479018** and **CMake 3.22.1**
- **Gradle 9.3.1** — there is **no Gradle wrapper (`gradlew`) in the repo
  yet**, so install Gradle 9.3.1 yourself or use the CI workflow below

`libnode.so` is not committed. Download the nodejs-mobile v18.20.4 Android
package (it ships `armeabi-v7a`, `arm64-v8a` and `x86_64` — there is no
32-bit `x86` build, so x86 uses a stub bridge and JS/TS bots report Node as
unavailable there), verify it, and place the libraries where the build
expects them:

```bash
curl -L --fail -o /tmp/nodejs-mobile.zip \
  https://github.com/nodejs-mobile/nodejs-mobile/releases/download/v18.20.4/nodejs-mobile-v18.20.4-android.zip
echo "bd7321eaa1a7602fbe0bb87302df2d79d87835cf4363fbdd17c350dbb485c2af  /tmp/nodejs-mobile.zip" | sha256sum -c -
mkdir -p app/libnode
unzip -q -o /tmp/nodejs-mobile.zip "bin/*/libnode.so" "include/*" -d app/libnode
for abi in arm64-v8a armeabi-v7a x86_64; do
  mkdir -p "app/src/main/jniLibs/$abi"
  cp "app/libnode/bin/$abi/libnode.so" "app/src/main/jniLibs/$abi/libnode.so"
done
```

Then build:

```bash
# Recommended arm64 build (default):
gradle :app:assembleRelease
# Older 32-bit ARM phones:
gradle :app:assembleRelease -PleafhostAbis=armeabi-v7a -PleafhostPython=3.11
# 32-bit x86 emulators (Python/Java only, no Node):
gradle :app:assembleRelease -PleafhostAbis=x86 -PleafhostPython=3.11
# 64-bit emulators / Chromebooks:
gradle :app:assembleRelease -PleafhostAbis=x86_64 -PleafhostPython=3.13
# Universal: all architectures, Python 3.11:
gradle :app:assembleRelease -PleafhostAbis=arm64-v8a,armeabi-v7a,x86,x86_64 -PleafhostPython=3.11
```

The CI workflow that builds and publishes the official APK is
[`.github/workflows/build-leafhost.yml`](.github/workflows/build-leafhost.yml).
It downloads and SHA-256-verifies `libnode`, installs the NDK/CMake above,
and **fails if the permanent-signing secrets are missing**. The secret
*names* are:

- `LEAFHOST_KEYSTORE_BASE64`
- `LEAFHOST_KEYSTORE_PASSWORD`
- `LEAFHOST_KEY_ALIAS`
- `LEAFHOST_KEY_PASSWORD`

(Values live only in GitHub Secrets — never commit a keystore or password.)
For local development without those secrets, the build falls back to debug
signing; debug-signed builds will not install over CI builds.

## Project structure

The full, file-by-file structure is documented in
**[docs/STRUCTURE.md](docs/STRUCTURE.md)**. Version history is in
**[CHANGELOG.md](CHANGELOG.md)**.

```text
LeafHost/
├── CHANGELOG.md                  # Version history, V0.2.0 to current
├── app/
│   ├── build.gradle.kts          # Android + Chaquopy config, signing
│   ├── CMakeLists.txt            # JNI bridge to libnode
│   └── src/main/
│       ├── java/com/j4k/leafhost/  # Native Java UI, runtime, installers
│       ├── python/               # Embedded Python bot runner
│       ├── cpp/                  # Node JNI bridge (C++)
│       ├── assets/node/          # Node supervisor + bundled Sucrase
│       └── res/                  # Icons, themes, layouts' resources
├── docs/
│   ├── assets/                   # Banner, icon and screenshots
│   ├── STRUCTURE.md              # Full file-by-file project structure
│   ├── RELAY_API.md              # Moderation relay client contract
│   ├── RELEASE_NOTES.md          # Notes published with leafhost-latest
│   └── F-DROID.md                # F-Droid readiness assessment
├── fastlane/metadata/android/    # Store metadata (title, descriptions)
├── .github/workflows/            # CI build + release publishing
├── PRIVACY.md · TERMS.md · SECURITY.md · NOTICE.md
└── LICENSE                       # MIT
```

## Roadmap

- [x] Python 3.13, Node.js 18 and TypeScript bots running on-device
- [x] In-app pip, npm and Maven package installers
- [x] Backup that survives uninstall (SAF), permissions onboarding
- [x] Permanent signing so updates install over previous versions
- [ ] Confirm V0.3.2 on the maintainer's Samsung A05 (phone test)
- [x] Deploy the private moderation relay and connect `RELAY_URL` (V0.4.6, with launch register/sync + 60s heartbeat)
- [x] Moderation command queue + live logs (V0.4.7, relay + user app; Admin UI follows)
- [x] PHP runtime (Termux closure bundled in CI, all four ABIs; wizard shows Ready only when bundled)
- [x] Go runtime (prebuilt Android binary; source cross-compiled on a computer)
- [x] Webhooks, website hosting, health monitor, crash auto-fix, alerts (off by default), database row editor (V0.6.0)
- [ ] Gradle wrapper (`gradlew`) committed to the repo
- [ ] Version-tagged releases (e.g. `v0.3.2`) alongside `leafhost-latest`
- [ ] F-Droid / IzzyOnDroid distribution (see [docs/F-DROID.md](docs/F-DROID.md))

## Contributing

Issues and pull requests are welcome. Please:

- Search existing issues first, and include your device model, Android
  version, LeafHost version and relevant log lines in bug reports.
- Keep changes focused; match the existing native-Java, no-WebView style.
- Never commit tokens, keystores, passwords or the private Admin/relay code —
  they do not belong in this public repo.
- Be honest in UI copy: if a runtime or feature does not work yet, say so in
  the app instead of faking it.

## Security

Found a vulnerability? Please follow [SECURITY.md](SECURITY.md) and report it
privately instead of opening a public issue.

## License

LeafHost is released under the [MIT License](LICENSE). Third-party
components and their licenses are listed in [NOTICE.md](NOTICE.md).

---

<p align="center"><strong>Powered by J4K iTeach, Inc.</strong></p>
