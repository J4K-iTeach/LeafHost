# LeafHost Project Structure

This document describes the final structure of the **public** LeafHost
repository (V0.6.0 BETA): what each part is, and what is deliberately not in
this repository.

LeafHost is a native Java Android app (`com.j4k.leafhost`, Android 8.0+ /
API 26) that runs Telegram and Discord bots on the user's own phone. There
is no WebView UI and no login.

## Repository tree

```text
LeafHost/
├── README.md                     # Project overview, screenshots, install guide
├── CHANGELOG.md                  # Version history, V0.2.0 to current
├── LICENSE                       # MIT License
├── NOTICE.md                     # Third-party components and their licenses
├── PRIVACY.md                    # Privacy Policy (incl. disclosed moderation)
├── TERMS.md                      # Terms of Use / Acceptable Use
├── SECURITY.md                   # How to report a vulnerability
├── .gitignore                    # Excludes keystores, secrets, admin/, private/, APKs
├── build.gradle.kts              # Root Gradle build configuration
├── settings.gradle               # Gradle project settings (single :app module)
├── gradle.properties             # Gradle/AndroidX properties
├── app/
│   ├── build.gradle.kts          # Android + Chaquopy config, ABIs, signing
│   ├── CMakeLists.txt            # JNI bridge to libnode (and x86 stub)
│   └── src/main/
│       ├── AndroidManifest.xml   # Activities, services, receivers, permissions
│       ├── java/com/j4k/leafhost/  # Native Java app code (see table below)
│       ├── python/
│       │   └── runner.py         # Embedded Python bot runner
│       ├── cpp/
│       │   ├── native-lib.cpp        # Node.js JNI bridge (real libnode)
│       │   └── native-lib-stub.cpp   # x86 stub: no x86 libnode upstream
│       ├── assets/node/
│       │   ├── supervisor.js     # Node/TypeScript bot supervisor
│       │   └── sucrase/          # Bundled Sucrase (TypeScript transpiler)
│       └── res/
│           ├── drawable/         # Brand icons and launcher foreground
│           ├── mipmap-anydpi-v26/  # Adaptive launcher icons
│           └── values/           # Colours, strings, styles
├── docs/
│   ├── STRUCTURE.md              # This document
│   ├── RELEASE_NOTES.md          # Notes published with the leafhost-latest release
│   ├── RELAY_API.md              # Moderation relay client contract (auditable)
│   ├── F-DROID.md                # F-Droid readiness assessment
│   ├── f-droid/
│   │   └── com.j4k.leafhost.yml  # Draft F-Droid build metadata
│   └── assets/
│       ├── banner.svg / banner.png   # README banner
│       ├── icon.png                  # LeafHost icon
│       └── screenshots/              # Real device screenshots (see below)
├── tools/
│   └── fetch-php.py              # CI: fetch + verify PHP closure from Termux repo
├── fastlane/metadata/android/en-US/
│   ├── title.txt                 # Store title
│   ├── short_description.txt     # Store short description
│   ├── full_description.txt      # Store full description
│   ├── changelogs/               # One <versionCode>.txt per release
│   └── images/                   # Store icon and phone screenshots
└── .github/workflows/
    └── build-leafhost.yml        # CI: multi-architecture build + release
```

Downloaded at build time and **never committed** (see `.gitignore`):
`app/libnode/` and `app/src/main/jniLibs/` (nodejs-mobile `libnode.so`
libraries, SHA-256 verified in CI; and the PHP `libphp.so` dependency
closure fetched by `tools/fetch-php.py` from the official Termux
repository, verified against its `Packages` index).

## Java sources — `app/src/main/java/com/j4k/leafhost/`

| File | Purpose |
|---|---|
| `MainActivity.java` | The whole native UI: Home, My Bots, Live Logs, Database and Settings screens, create-bot wizard, file manager, code/env editors, Pkgs tab, permissions onboarding, Report a Bug |
| `LeafApp.java` | `Application` class; starts embedded Python only in the main process so the `:node` process stays light |
| `BotEngine.java` | Runtime supervisor: start/stop/restart, single-instance lock, enforced and instant smart restart, crash capture, auto-restart with backoff, scheduled restart |
| `BotStore.java` | Bot storage (`bots/<id>/`: code, `bot.json`, env, `data.db`, logs), templates, structured `.zip` import/export, entry detection |
| `RuntimeService.java` | 24/7 foreground service; closing or swiping the app away does not stop bots |
| `NodeService.java` | Node.js foreground service in its own `:node` process (Node starts once per process) |
| `NodeBridge.java` | JNI bridge to nodejs-mobile `libnode.so`; clear unavailable error on x86, where no `libnode` exists upstream |
| `JavaDexRunner.java` | Runs Java dex jars (`classes.dex`, entry class `Main`); plain JVM jars are reported as needing `d8` conversion |
| `PipInstaller.java` | Runtime pip installer for Python bots (PyPI, SHA-256 verified, pure-Python wheels and source packages) |
| `NpmInstaller.java` | npm installer for Node/TypeScript bots (recursive dependencies, registry integrity verified) |
| `MavenInstaller.java` | Maven Central jar installer for Java bots (`group:artifact:version`, SHA-1 verified) |
| `DbManager.java` | Per-bot SQLite database: browse, SELECT console, import/export, backup/restore, delete/clear table, integrity check, optimise |
| `LogStore.java` | Live logs in one formal format (`HH:mm:ss LEVEL message`), level filters, spam coalescing/sampling, Copy error, masked secrets |
| `TokenMigrator.java` | Moves bot tokens pasted into code into the bot environment (`.env`) automatically, with a `.bak` copy |
| `BackupManager.java` | Backup to a user-chosen folder (Storage Access Framework) that survives uninstall; per-bot export/share to `Downloads/LeafHost` with manifest; restore on reinstall/import; env secrets excluded unless explicitly enabled (off by default) |
| `HealthMonitor.java` | Per-bot health snapshot and counters (`health.json`): status, uptime, restarts, crashes, log rate, network/battery; memory labelled as estimate |
| `CrashAnalyzer.java` | Analyses crash output and offers a specific auto-fix (pip/npm install, env editor, code editor, clean restart) on Overview and Logs |
| `CodeEditor.java` | Advanced code editor: syntax highlighting, line numbers, find/replace, undo/redo, go-to-line; Python compile check, basic JavaScript check |
| `WebhookManager.java` | Optional per-bot webhook address via the relay tunnel; secret hashed, payloads delivered to 127.0.0.1 by long-poll |
| `SiteManager.java` | Optional per-bot website hosting via the relay tunnel; static `public/`/`www/` or bot process via injected `PORT`; traversal-safe, capped |
| `PhpRunner.java` | Runs PHP bots with the bundled `libphp.so` closure; verifies availability before claiming Ready; Composer install |
| `GoRunner.java` | Runs prebuilt Android Go binaries (PIE `bot`) via `/system/bin/linker64`; source cross-compile guidance |
| `NativeBotProcess.java` | Shared native-process runner for PHP/Go bots (environment, logs, stop) |
| `RowEditor.java` | Database row insert/edit/delete with type-aware fields and automatic backup |
| `AlertManager.java` | Optional alerts (off by default): crash, unexpected stop, critical health, low battery, update; per-type switches, quiet hours, dedupe |
| `Identity.java` | No-login LeafHost ID (device identity) and platform status (ban/suspension state) |
| `ActivityLog.java` | Disclosed local activity log — metadata only, never tokens, secrets or code |
| `RelayClient.java` | User-side relay sync: registration, heartbeat, bug reports, moderation command queue, masked live-log tails. Contains no Owner/Moderator credential |
| `BootReceiver.java` | Resumes desired-running bots after reboot, quick boot, app update and first unlock |
| `WatchdogReceiver.java` | Receives watchdog/recovery alarms and resumes desired-running bots |
| `KeepAlive.java` | 24/7 watchdog scheduling: periodic health check and fast service recovery |
| `Perf.java` | Performance mode: Hypersonic (default) or Balanced |
| `Ui.java` | Theme palette and small drawing helpers (no emoji icons) |

## Python runner — `app/src/main/python/runner.py`

Each Python bot runs in its own thread inside the single embedded CPython
interpreter (Chaquopy; Python 3.13 on 64-bit builds, 3.11 on 32-bit and
universal builds). The runner provides the bot code contract
(`LEAFHOST_STOP`, `LEAFHOST_BOT_DIR`, `BOT_ENV`), layered enforced stop
(cooperative flag, interruptible waits, then a forced asynchronous interrupt
for loops and long sleeps that ignore stop), the single-instance rule, and
the log bridge into `LogStore`. Bundled packages (`requests`, `httpx`,
`aiohttp`, `python-telegram-bot`, `beautifulsoup4`, `python-dotenv`,
`schedule`) ship inside the APK; further pure-Python packages are installed
at runtime by `PipInstaller`.

## Node supervisor — `app/src/main/assets/node/supervisor.js`

Runs inside the `:node` process (Node.js 18 via nodejs-mobile `libnode`).
It loads every desired Node/TypeScript bot, routes console output per bot,
and talks to the main process through files (`node-desired.json`,
`node-state.json`, `node-logs.log`). Stop is cooperative with tracked timers
cleared per instance and exported `stop()` hooks awaited, so a new instance
never starts while the old one still polls. TypeScript is transpiled
on-device by the bundled Sucrase in `assets/node/sucrase/` before running.
There is no 32-bit x86 `libnode` upstream, so the x86 build uses the stub
bridge (`native-lib-stub.cpp`) and JavaScript/TypeScript bots report Node as
unavailable there; Python and Java bots work.

## Resources — `app/src/main/res/`

- `drawable/ic_brand_*.xml` — exact brand icons used in the create wizard,
  bot list and Pkgs tab: `ic_brand_telegram.xml`, `ic_brand_discord.xml`,
  `ic_brand_python.xml`, `ic_brand_javascript.xml`,
  `ic_brand_typescript.xml`, `ic_brand_java.xml`, `ic_brand_php.xml` and
  `ic_brand_go.xml`.
- `drawable/ic_launcher_foreground.xml` — LeafHost launcher foreground.
- `mipmap-anydpi-v26/ic_launcher.xml` and `ic_launcher_round.xml` — adaptive
  launcher icons.
- `values/colors.xml`, `values/strings.xml`, `values/styles.xml` — colours,
  strings and styles for the dark/light themes.

## Documentation and screenshots — `docs/`

- `docs/STRUCTURE.md` — this document.
- `docs/RELEASE_NOTES.md` — the notes published with each `leafhost-latest`
  GitHub release (the CI workflow passes this file to `gh release create`).
- `docs/RELAY_API.md` — the moderation relay client contract, documented so
  the disclosed moderation behaviour is auditable.
- `docs/F-DROID.md` and `docs/f-droid/com.j4k.leafhost.yml` — F-Droid
  readiness assessment and draft build metadata.
- `docs/assets/screenshots/` — real device screenshots shown in the README:
  `1-home.png` (Home), `2-bots.png` (Bots), `3-logs.png` (Logs),
  `4-database.png` (Database) and `5-settings.png` (Settings).

## Store metadata — `fastlane/`

`fastlane/metadata/android/en-US/` holds the store title, short and full
descriptions, the store icon and phone screenshots under `images/`, and one
changelog file per release under `changelogs/`, named by Android
`versionCode` (for example `26.txt` for V0.6.0).

## CI workflow and release APK set — `.github/workflows/build-leafhost.yml`

The workflow builds five configurations in a matrix and publishes six APK
files to the `leafhost-latest` release:

| Matrix build | ABIs | Python | Published file |
|---|---|---|---|
| `LeafHost-arm64-v8a.apk` | arm64-v8a | 3.13 | `LeafHost-arm64-v8a.apk`, plus an identical copy as `LeafHost.apk` (recommended) |
| `LeafHost-armeabi-v7a.apk` | armeabi-v7a | 3.11 | `LeafHost-armeabi-v7a.apk` |
| `LeafHost-x86.apk` | x86 | 3.11 | `LeafHost-x86.apk` (Python/Java only; no x86 Node upstream) |
| `LeafHost-x86_64.apk` | x86_64 | 3.13 | `LeafHost-x86_64.apk` |
| `LeafHost-universal.apk` | arm64-v8a, armeabi-v7a, x86, x86_64 | 3.11 | `LeafHost-universal.apk` |

Each build sets up JDK 17 and the matching host Python, downloads and
SHA-256-verifies nodejs-mobile v18.20.4, installs the NDK and CMake,
syntax-checks `runner.py` and `supervisor.js`, fetches and verifies the
PHP closure for the matrix ABIs (`tools/fetch-php.py`, failing closed on
any missing package), and builds a permanently
signed release APK. The release job verifies that all six APK files exist
before publishing them with `docs/RELEASE_NOTES.md` as the release notes.

Permanent signing uses four GitHub Secrets, referenced by name only:
`LEAFHOST_KEYSTORE_BASE64`, `LEAFHOST_KEYSTORE_PASSWORD`,
`LEAFHOST_KEY_ALIAS` and `LEAFHOST_KEY_PASSWORD`. CI fails if any of them is
missing; there is no debug-signing fallback in CI.

## What is not in this public repository

The following are private and are **never** published here:

- **LeafHost Admin app** (Owner/Moderator app) — separate private project.
  This public app contains no Owner/Moderator panel, no role unlock and no
  moderation credential.
- **Moderation relay server** — private server. Only the user-side client
  (`RelayClient.java`) and its documented contract (`docs/RELAY_API.md`) are
  public.
- **Signing keystore and passwords** — stored only in GitHub Secrets and the
  maintainer's private backup. `.gitignore` excludes `*.keystore`, `*.jks`,
  `*.p12`, `.env` files, `admin/` and `private/`.
- **Bot tokens and user data** — tokens and environment secrets stay in
  app-private storage on each user's phone and are never uploaded.

---

Powered by **J4K iTeach, Inc.**
