# LeafHost

**Local bot hosting on your phone.** Telegram and Discord bots run on your
own device using its CPU, RAM, storage and internet — no cloud hosting bill.

Powered by J4K iTeach, Inc.

## V0.3.2 features

- **Home dashboard** — real RAM / storage / battery, running bots, live logs preview
- **My Bots** — real bot avatars, RUNNING/STOPPED + uptime, start/stop/restart
- **Languages actually used for Telegram/Discord bots** — Python 3.13,
  Node.js 18 JavaScript, and TypeScript (transpiled on-device with bundled
  Sucrase). Java dex jars (`classes.dex`) run; PHP/Go are detected/imported
  with a clear runtime-module-coming state (not faked)
- **Templates** — Telegram/Discord/Echo/Blank in Python and Node.js, plus
  Telegram TypeScript (all stdlib/fetch, no packages needed)
- **Python pip** — bundled at build time: requests, httpx, aiohttp,
  python-telegram-bot, beautifulsoup4, python-dotenv, schedule. Plus an
  in-app pip installer (bot > Pkgs tab): quick-install chips, any
  pure-Python package from PyPI (`name`, `name==1.2.3`, `name>=1.0`),
  requirements.txt install, installed list + uninstall, SHA-256 verified,
  per-bot `.leafhost-packages/` on `sys.path`
- **Import / export** — import `.py/.js/.ts/.php/.go/.jar` or `.zip`
  (entry-file detection incl. `package.json`), duplicate, delete, export `.zip`
- **Code editor** — edit the bot's main file in-app, save / save+restart
- **Env secrets** — `KEY=VALUE` editor, app-private storage, masked in logs
- **Live Logs** — per-bot + All, timestamps, colored INFO/OK/MSG/DB/WARN/ERROR,
  auto-scroll, pause, search, copy, share, clear, capped buffer + file rotation
- **Local database** — per-bot SQLite, table list + row counts, read-only
  SELECT console, export `.db`
- **Stable runtime** — foreground service, cooperative stop, crash capture,
  auto-restart with backoff, optional keep-awake and auto-start after reboot,
  battery-optimization exemption shortcut, force-restart engine
- **npm packages (Node/TypeScript)** — in-app installer like pip: quick chips
  (telegraf, discord.js, axios, ws, dotenv, node-telegram-bot-api),
  `name@range` semver, recursive dependencies, integrity verification,
  `package.json` install button, uninstall; native-addon packages fail clearly
- **Maven jars (Java)** — `group:artifact:version` from Maven Central into
  `libs/`, SHA-1 verified; dex jars join the classpath, plain JVM jars are
  reported as needing d8 conversion. PHP (Composer) / Go (modules) show a
  clear runtime-module state in the same Pkgs tab until those runtimes land
- **No login** — LeafHost ID (device identity) in Settings, copyable
- **Two-APK architecture** — this is the public **user** APK only: it has no
  Owner/Moderator panel, no role unlock and no moderation credential.
  Moderation (users/activity/bot-file review, warn, temporary suspend,
  permanent ban/unban, Moderator management, audit log) lives in a separate
  **private LeafHost Admin app** for the Owner/Moderators, talking to a
  private relay; neither is ever in this public repo. This app's user-side
  relay sync registers its LeafHost ID, uploads disclosed activity metadata
  and the bot list (name/language/running), applies its own
  active/warned/suspended/banned status, and uploads flagged bot files for
  review (env/secrets and installed packages always excluded, size-capped).
  Until the relay is deployed (`Identity.RELAY_URL` empty) sync is an
  offline no-op and the app runs fully local (contract: docs/RELAY_API.md)
- **Disclosed activity log** — metadata only, viewable/exportable in
  Settings; Owner/Moderator review of metadata and reported bot files (in
  the separate private LeafHost Admin app) is disclosed in Privacy/Terms
  and accepted on first run; env secrets never uploaded. TLS + at-rest
  encryption on the relay; not E2E-private from platform moderation
  (stated honestly)
- **Backup survives uninstall** — auto/manual backup of bot code + manifests
  to a user-chosen folder (SAF, persisted permission), restore offer on
  reinstall; env excluded by default; factory reset wipes it
- **Permissions onboarding** — notifications, battery unrestricted,
  foreground service, backup folder, boot auto-start, with status + Allow
- **More** — bot search/sort, per-bot storage usage, scheduled restart,
  log-flood resource guard, ban/suspension enforcement screen with appeal
- **Settings** — dark/light theme (same layout), update checker, About,
  Privacy / Terms / Acceptable Use, first-run consent

## Tech

- Native Java Android Views (no Compose, no WebView)
- Chaquopy 17.2.0, embedded Python 3.13, bundled bot packages via build-time pip (about +5-8 MB APK)
- nodejs-mobile v18.20.4 `libnode.so` (~62 MB arm64, downloaded + SHA-256
  verified in CI, never committed), JNI bridge, Node in a separate `:node`
  foreground-service process, file-based IPC for logs/state, Sucrase 3.35.1
  (MIT, bundled) for TypeScript
- `arm64-v8a` only, minSdk 26 (Android 8+), compileSdk 37, Java 17
- Python bots run in threads inside one embedded CPython interpreter;
  Node/TypeScript bots run in a supervisor inside the `:node` process
  (Node starts once per process; force-stop restarts that process)

## Honest limits

- Bots stop if the phone is off, out of battery, offline, or Android kills
  the app. Foreground service + battery exemption reduce this; they do not
  remove it. LeafHost is not 24/7 cloud hosting.
- Stop is cooperative: templates check `LEAFHOST_STOP`. Code that ignores it
  keeps its thread until it returns or you use Force Restart Engine.
- Discord gateway bots: install `discord.js`/`ws` in the bot Pkgs tab
  (pure-JS). Native npm addons (.node) cannot build on the phone.
- Python runtime pip installs pure-Python wheels only. Native-only packages
  cannot be installed at runtime on Android and must be bundled at build
  time. Known cases: aiogram (native pydantic-core, no Chaquopy wheel yet)
  cannot run; discord.py installs without its native voice helper
  (audioop-lts), so text bots work and voice does not; Pyrogram/Telethon
  install pure-Python without crypto speedups (slower).
- PHP/Go runtime modules, the private relay server and the private
  LeafHost Admin app are later phases; until the relay is connected the
  user-side sync is an offline no-op. Plain JVM jars cannot run on
  Android; Java bots must be dex jars (`classes.dex`).
- No login. Activity metadata is logged and, once the relay is connected,
  reviewable by the Owner/Moderators as disclosed. Code and env secrets
  stay on the phone; reported bot files can be uploaded for review
  (env/secrets excluded). See PRIVACY.md.

## Bot code contract

Python templates get `LEAFHOST_STOP`, `LEAFHOST_BOT_DIR`, `BOT_ENV`.
Node/TypeScript templates get `leafhost.env(key)`, `leafhost.shouldStop()`,
`leafhost.botDir`. Print/log lines starting with `OK `, `MSG `, `WARN `,
`DB `, `ERROR ` or `INFO ` for colored live-log levels. Never hardcode
tokens; use the Env tab.

## Language table

| Language | Status |
|---|---|
| Python 3.13 `.py` | Runs locally, pip bundled + in-app installer |
| JavaScript (Node.js 18) `.js` | Runs locally, npm installer |
| TypeScript `.ts` | Runs locally (Sucrase transpile), npm installer |
| Java dex jar `.jar` | Runs (`classes.dex`, entry `Main`), Maven libs |
| PHP `.php` | Import/detect, Composer + runtime module coming |
| Go `.go` | Import/detect, Go modules + runtime coming |

## Build

GitHub Actions workflow `.github/workflows/build-leafhost.yml` builds a debug
APK (JDK 17 + Python 3.13 + Gradle 9.3.1 + NDK/CMake + verified libnode download) and publishes it to the
`leafhost-latest` release. Before a public release, add a permanent signing
key via GitHub Secrets so updates install over previous versions.

## License

MIT. See LICENSE.
