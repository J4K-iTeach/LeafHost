# Changelog

All notable changes to LeafHost are documented in this file.

LeafHost is currently in **BETA**. Versions are listed newest first. Unless a
different date is stated, the versions below were prepared on **2026-12-22**.

> **Release note:** V0.4.9, V0.5.0, V0.5.1 and V0.6.0 were prepared
> locally and were not previously published as separate releases. Their
> changes are included together in the V0.6.0 release described at the top
> of this file. The V0.6.0 build still requires confirmation on a physical
> phone; a successful CI build is not, by itself, proof that every change
> works correctly on a real device.

## V0.6.7 — 2026-12-24

### Changed

- Performance is shown as running on **your own device** (Home and
  Settings). **Smart + Hypersonic**: a Smart governor scales
  concurrency (cores × 8/6/3, cap 64), connection pools, Node heap/
  threadpool and log rate by battery, charging and thermal state
  (Boost / Normal / Eco; bots are never killed for performance),
  Wi-Fi low-latency lock is governed, and the watchdog revives a
  killed process in about a minute instead of fifteen, so bots stay
  fast and stable with the screen off or swiped from recents.
- Anti-spam (per-user cooldown + log coalescing) is an enable toggle
  in Settings > Performance, on by default; off answers every
  message and shows every log line separately.

## V0.6.6 — 2026-12-24

### Changed

- **Hypersonic is built in and always on.** The Settings toggle and
  Balanced mode are removed; performance tuning is part of the system.
- **Faster, more stable response.** Shorter Telegram connect/pool
  timeouts with fast retry, 64 concurrent updates, deque-based rate
  gate (28/second under Telegram's limit), 0.25-second per-user
  cooldown, faster Python thread switching and live-log refresh.
- **Clean template first startup.** Telegram template stop watcher uses
  `asyncio.create_task` (no PTBUserWarning), templates filter library
  warnings, and the runner shows warnings as WARN, never ERROR.

## V0.6.5 — 2026-12-24

### Removed

- **Website/domain hosting and Alerts.** Both features are removed
  from the app, Settings, docs, and relay.

### Fixed

- **pip installs reflect immediately.** INSTALLED FOR THIS BOT
  rebuilds in place after textbox, quick, and requirements installs,
  and also scans .dist-info folders so the list matches reality.
- **Stronger pip textbox.** Paste several packages at once
  (`pyrogram telethon`), a full `pip install ...` line, version
  specs with spaces (`name >= 1.0`), or a direct `.whl` link.
  Android-tagged wheels are accepted when PyPI provides them.

### Improved

- **Database and Settings reorganized.** Database is now Tables,
  Query Console (query, run, and result together), Manage Database,
  project files, and backups. Settings is grouped into General,
  Performance, 24/7 Running, App, About, LeafHost ID, Backup,
  Report a Bug, and Privacy & Legal cards.

## V0.6.4 — 2026-12-23

### Improved

- **Sliding segmented buttons.** Bot tabs (Overview/Code/Env/Files/
  Pkgs) and the Live Logs level filter (All/Errors/Warnings) are now
  one pill track with a sliding indicator. Log actions are one
  compact scroll row.
- **Alerts options hidden until enabled.** Settings → Alerts shows
  only the master switch while alerts are off; per-type options,
  threshold, quiet hours, and the test button appear when enabled.

## V0.6.3 — 2026-12-23

### Removed

- **Webhook tunnel.** The per-bot webhook card, public webhook address,
  and relay webhook receiver are removed. Website hosting on the
  user's own domain remains.

## V0.6.2 — 2026-12-23

### Added

- **Custom domain for website hosting.** Each bot's Website card now
  takes the user's own domain only: save the domain, add the DNS record
  shown in the card (CNAME for a subdomain, ALIAS/A for a root domain),
  then Verify Domain. The relay routes requests by domain to the bot;
  no LeafHost/relay address is shown to visitors. One domain serves
  exactly one bot. HTTPS certificate setup is completed by the hosting
  platform; the card shows the exact domain status.

### Fixed

- **pip installs no longer fail with "stack size 1039KB".** A metadata
  helper called itself recursively, overflowing the thread stack when
  resolving packages such as pyrogram and telethon. Installs also now
  run on a large-stack thread.

### Removed

- **Health dashboard.** The Home bot-health card, the per-bot Health
  card, and the Health critical alert toggle are removed.
- **AUTO-FIX cards.** The Logs and Overview auto-fix cards are removed;
  Copy error and Report Bug remain.
- Shorter button labels throughout (for example Delete DB, Import DB)
  so text fits on phone buttons.

## V0.6.1 — 2026-12-23

### Fixed

- **Package installs no longer close the app or return to Home.**
  pip Quick Install, manual pip install, and requirements.txt installs
  (plus npm/Maven installs) now run exactly one at a time, stream wheel
  downloads to disk with SHA-256 verification instead of holding them in
  memory, cache PyPI metadata, coalesce status updates, and report
  failures — including low-memory failures — in a formal dialog with
  Retry and Copy error instead of crashing.
- **Navigation is restored after Activity recreation.** If Android
  recreates LeafHost under memory pressure, it returns to the same bot
  and tab instead of Home.
- After an install finishes, the installed list refreshes only when you
  are still on that bot's Pkgs tab; LeafHost never pulls you back from
  another screen.

## V0.6.0 (BETA) — 2026-12-22

Included in this release together with V0.4.9, V0.5.0 and V0.5.1 (see the
release note above).

### Added

- **Bot health monitor.** Each bot shows a health card (status, uptime,
  restarts, crashes, last error, log rate, network and battery), with a
  summary on Home. Counters are stored on-device in `health.json`. Memory
  figures are labelled as estimates, because Android does not attribute
  shared-process memory to a single bot exactly.
- **Crash auto-fix.** When a bot crashes, LeafHost analyses the error and
  offers a specific fix on the Overview and Logs screens: install the
  missing pip/npm package, open the environment editor for a missing
  variable, open the code editor at the faulty line, or restart cleanly.
  Nothing is changed without your confirmation.
- **Backup export and restore.** Export a bot backup (with a manifest) to
  `Downloads/LeafHost` or share it, and restore it later from the import
  flow. Environment secrets are excluded unless you explicitly enable
  including them; that option is off by default.
- **Advanced code editor.** Syntax highlighting, line numbers, find and
  replace, undo/redo and go-to-line. Python files get a real compile check
  before saving; JavaScript gets a basic check, labelled as such.
- **Webhooks.** A bot can receive webhooks at a public address
  (`https://leafhost-admin.onrender.com/hook/<leafHostId>/<botId>/<secret>`).
  Only a hash of the secret is stored on the relay; payloads (maximum
  256 KB) are held for a maximum of 10 minutes and delivered to the bot on
  this phone (127.0.0.1) over a long-poll connection. See PRIVACY.md.
- **Website hosting.** A bot can serve a small website at a public address
  (`/site/<leafHostId>/<botId>/<secret>/...`), from a static `public/` or
  `www/` folder or from the bot process itself via the injected `PORT`
  (Python, PHP and Go). Responses are capped (1 MiB request / 2 MiB
  response); when the phone is offline, visitors see a formal offline page.
  Anyone who has the website address can view the site. See PRIVACY.md.
- **PHP runtime.** PHP bots now run: the PHP CLI and its dependency closure
  are fetched in CI from the official Termux package repository for all
  four architectures, verified against the repository package index, and
  bundled as `libphp.so`. The wizard shows **Ready** only when PHP is
  actually bundled in the installed APK, otherwise **Not in this APK**.
  Composer can be installed in-app (verified download). PHP extensions
  beyond the bundled closure are not available.
- **Go runtime.** Prebuilt Android Go binaries (PIE, named `bot`) run
  directly. Go source must be cross-compiled on a computer first; the app
  shows the exact build guidance. Go source is not compiled on the phone.
- **Persistent relay storage.** The relay stores its data in SQLite
  (`node:sqlite`, with a JSON fallback) and reports its storage backend and
  persistence honestly in its health response and in the private Admin app.
  Persistence across restarts requires a persistent disk (see the private
  deployment guide); on free-tier ephemeral storage, data can still be
  lost on restart or redeploy.
- **Alerts (off by default).** Optional notifications for bot crash,
  unexpected stop, critical health, low battery and available updates,
  enabled in Settings > Alerts with per-type switches, quiet hours and
  duplicate suppression. Nothing is posted while alerts are off. The
  separate foreground-service notification permission requested at startup
  is unchanged and is not an alert.
- **Database row editor.** Insert, edit and delete individual rows in a
  bot's SQLite tables from the Database screen, with type-aware fields and
  an automatic backup before changes.

### Changed

- Formal, professional wording throughout the app, templates, alerts and
  documentation; compact 44 dp action buttons on the new cards.
- Privacy Policy, Terms of Use and the in-app texts now disclose webhooks,
  website hosting, alerts and backup exports.
- README, project structure and relay contract documentation completed for
  the new features; third-party notices cover the bundled PHP runtime.

### Known limits

- Webhooks and websites work only while the phone is on, online and
  LeafHost is running; webhook payloads expire after 10 minutes and website
  visitors see an offline page otherwise. Long-polling uses some battery
  and data.
- PHP is Ready only in APKs built with the PHP closure bundled; local
  builds without it report **Not in this APK** honestly.
- Go source cannot be compiled on the phone; a prebuilt Android binary is
  required.
- Phone confirmation of V0.6.0 on a physical device is still pending.

## V0.5.1 (BETA) — 2026-12-22

Prepared locally; included in the V0.6.0 release together with V0.4.9 and
V0.5.0 (see the release note above; not previously published separately).

### Added

- **Instant smart restart.** Restart is event-driven: the new instance starts
  as soon as the old instance confirms that it has stopped, instead of
  waiting on a fixed delay. Code that ignores the cooperative stop flag is
  handled by an adaptive forced stop, and the bot-token scan is cached so a
  restart does not rescan unchanged source code. The single-instance rule is
  preserved: two instances of one bot never run at the same time. Phone
  confirmation of this change is still pending.

### Changed

- **README screenshots** are now presented in a single equal-width table
  container (Home, Bots, Logs, Database and Settings), so the five
  screenshots stay aligned in one row on GitHub and in other Markdown
  renderers.
- Documentation completed for the release: this changelog, the full project
  structure in [docs/STRUCTURE.md](docs/STRUCTURE.md), and updated
  [release notes](docs/RELEASE_NOTES.md).

## V0.5.0 (BETA) — 2026-12-22

Prepared locally; included in the V0.6.0 release (not previously published
separately).

### Added

- **Enforced Stop and Restart.** Python bots that ignore the stop flag —
  including busy loops and long sleeps — are now interrupted and stop within
  seconds, with no duplicate instance left running. Node timers are cleared
  and stop hooks are awaited on stop.
- **Formal live logs.** All log output is normalised into one clean format
  (`HH:mm:ss LEVEL message`) with level filters (All / Errors / Warnings),
  search, pause and auto-scroll.
- **Copy error.** One tap copies the latest error block together with the bot
  name, app version and recent log context, with secrets masked, ready to
  paste into a bug report.
- **Database management.** Delete a database or a table, clear a table, run
  an integrity check and optimise (vacuum) the database. Destructive actions
  always create an automatic backup first and require the bot to be stopped.
- **Automatic token protection.** A bot token pasted directly into code is
  detected and moved to the bot environment (`.env`) automatically on save,
  import and start; the source is rewritten to read the environment and a
  `.bak` copy is kept.

### Changed

- Formal wording and status accuracy throughout the app and documentation.

## V0.4.9 (BETA) — 2026-12-22

Prepared locally; included in the V0.6.0 release (not previously published
separately).

### Added

- **All architectures are now built and listed.** Every release publishes six
  APK files:
  - `LeafHost.apk` — recommended build for modern phones (arm64-v8a,
    Python 3.13).
  - `LeafHost-arm64-v8a.apk` — the same recommended build (Python 3.13).
  - `LeafHost-armeabi-v7a.apk` — older 32-bit ARM phones (Python 3.11).
  - `LeafHost-x86.apk` — 32-bit x86 emulators (Python 3.11; Python and Java
    only, because there is no x86 Node.js build upstream).
  - `LeafHost-x86_64.apk` — 64-bit emulators and Chromebooks (Python 3.13).
  - `LeafHost-universal.apk` — all four architectures in one APK
    (Python 3.11 for the widest device support; largest file).
- The device ABI and Python version are shown in Settings > About.

## V0.4.8 (BETA) — 2026-12-22

### Changed

- Removed the top header bar (icon, title and LIVE pill) from all screens.
  Each screen now starts directly with its page title, leaving more room for
  bots, logs, database and settings. Bottom navigation is unchanged.
- Real device screenshots added to the README and store metadata.
- Release caption shortened and rewritten in formal English.

## V0.4.7 (BETA) — 2026-12-22

### Added

- **Moderation command queue.** The Owner and Moderators may request a bot
  file list or file view, request logs, and start, stop or restart a bot
  remotely. Only the Owner may edit a bot file, with an on-device `.bak`
  backup and an activity-log entry.
- **Live logs for moderation.** Running bots send masked log tails (maximum
  100 lines per minute) so moderators can follow live logs. Environment
  secrets, installed packages and databases are always excluded.
- **Downloads** of reviewed files to `Downloads/LeafHost` in the private
  Admin app.
- Owner permissions strengthened (maximum power, with no self-escalation) and
  Moderator permissions expanded, as disclosed in the Privacy Policy.

### Changed

- Logs and Settings navigation icons are now a terminal and a proper gear.

## V0.4.6 (BETA) — 2026-12-22

### Added

- **Relay presence.** On launch the app registers its LeafHost ID, syncs
  existing activity metadata and queued bug reports, and sends a silent
  60-second heartbeat (running-bot count, app version, platform) while the
  app or foreground service is alive, so the Owner and Moderators see users
  as Active or Inactive. Bot tokens and secrets are never uploaded.
- Report Bug delivery and platform-safety sync are connected to the relay.

### Fixed

- **Duplicate-instance fix.** One bot can never poll twice: start, resume,
  watchdog and restart share a single-instance lock, Restart waits for the
  old instance to fully stop, and Telegram Conflict errors are counted,
  reported concisely and backed off.

## V0.4.5 (BETA) — 2026-12-22

### Added

- **Report a Bug** form in Settings. Reports are sent to the LeafHost Owner
  and Moderators, with optional diagnostics, crash log and masked recent
  logs. Reports are queued while offline, with share and email fallback.

### Changed

- Stop and Restart respond instantly in the interface: the app shows
  Stopped/Restarting immediately, manual restart no longer waits on crash
  backoff, and Node bots stop cooperatively within about a second.
- Release notes rewritten in formal English.

## V0.4.4 (BETA) — 2026-12-22

### Added

- **Hypersonic performance.** Concurrent Telegram update handling, larger
  connection pools, per-user anti-spam cooldowns and an outgoing rate gate
  kept under Telegram and Discord API limits, so command spam keeps working
  on the user's own phone.
- **Spam-proof logs.** Repeated lines coalesce into a repeat count, unique
  line floods are sampled with a summary line, and ERROR lines are never
  sampled away, so logs never freeze the interface.
- Settings > Performance: Hypersonic (default) or Balanced. Home shows CPU,
  RAM and thermal state.

## V0.4.3 (BETA) — 2026-12-22

### Fixed

- The Telegram template survives weak mobile data: 30-second network
  timeouts (60-second polling read), connection retries at start, replies
  retry once after a timeout, and one concise warning line replaces
  traceback floods.
- False `requirements.txt` "not installed" warning when the packages are
  already bundled.

## V0.4.2 (BETA) — 2026-12-22

### Fixed

- Telegram Python bots no longer crash on start with the `set_wakeup_fd`
  main-thread error: the template uses `stop_signals=None` with a stop
  watcher, and the runner guards signal handling in bot threads for any
  library.
- Pip no longer misreports pure-Python source packages such as `pyaes` as
  native packages.

## V0.4.1 (BETA) — 2026-12-22

### Fixed

- Pip installs no longer fail for packages such as `pytz` whose PyPI
  metadata has no Python version restriction (`requires_python` null was
  read as the text `"null"` and rejected). Null metadata is now handled
  correctly everywhere, and Python-version errors show the actual
  requirement.

## V0.4.0 (BETA) — 2026-12-22

### Fixed

- Pip installs: the package name was parsed as a single letter, so packages
  such as `discord.py`, `pyrogram` and `pytz` failed to install.
- New Bot crash: brand icon paths are normalised, the create wizard has a
  crash guard with fallback, and a crash log is shown on the next launch.

## V0.3.9 (BETA) — 2026-12-22

### Fixed

- Pip installer fixes: Pyrogram, Telethon and discord.py install correctly,
  bundled packages are no longer reinstalled, pure-Python source packages are
  supported, native-package errors are clear and offer Retry, and package
  imports are reliable.

## V0.3.8 (BETA) — 2026-12-22

### Added

- **Database import.** Import `.db`, `.sqlite` or `.sqlite3` files with
  header and integrity validation, a preview, an automatic backup of the
  previous database (last 3 kept) and restore. `.sql` dump import runs in one
  transaction. Extra databases can be kept under their own name or in
  `data/`; zip projects detect their database; export writes
  `<bot>-data.db`.

## V0.3.7 (BETA) — 2026-12-22

### Added

- **Structured `.zip` projects.** Import a full bot folder tree with entry
  detection (`main.py`, `bot.py`, `src/index.js`, `package.json`,
  `Procfile`), an import summary, a selectable entry file, a file-manager
  tree with create/rename/delete/edit/upload, and structure-preserving
  `.zip` export. Wizard-created bots now start with `handlers`, `utils` and
  `data` folders.

## V0.3.6 (BETA) — 2026-12-22

### Changed

- Exact brand icons: Telegram and Discord brand marks and the real Python,
  JavaScript, TypeScript, Java, PHP and Go logos (Simple Icons) in the
  create wizard, bot list and Pkgs tab.

## V0.3.5 (BETA) — 2026-12-22

### Added

- **24/7 running.** Bots keep running when LeafHost is closed or swiped away
  from Recents, and resume after reboot or app update. Desired-state resume,
  a persistent notification with Open and Stop all, a watchdog with automatic
  recovery, wake and Wi-Fi locks, and a 24/7 status card. Unrestricted
  battery is recommended for best results.

## V0.3.4 (BETA) — 2026-12-22

### Added

- **Create Bot wizard:** choose Telegram or Discord, then the language, then
  the bot name, with platform badges and matching templates. (Exact brand
  icons for the wizard followed in V0.3.6.)
- Compact, formal interface refinements and clearer Acceptable Use, Privacy
  and Terms texts.

## V0.3.3 (BETA) — 2026-12-22

### Changed

- Fixed-size buttons on every screen: primary 48dp, chips 40dp, single line.
- Compact All Bots selector and equal Live Logs filter chips.
- Clean bottom navigation: no selected pill, uniform larger line icons.
- Formal welcome dialog on first open, with Terms and Privacy links.

## V0.3.2 (BETA) — 2026-12-22

### Changed

- **Permanent signing:** updates now install over previous versions. Older
  debug-signed builds must be uninstalled once before installing a
  permanently signed build.
- Smaller, cleaner app icon.

## V0.3.1 (BETA) — 2026-12-22

### Added

- **No-login LeafHost ID:** a copyable device identity in Settings; no
  account and no password.
- **Unified package installers** in each bot's Pkgs tab: pip (PyPI,
  SHA-256 verified), npm (recursive dependencies, integrity verified) and
  Maven jars for Java bots (SHA-1 verified).
- **Backup that survives uninstall:** bot code and manifests are backed up
  to a user-chosen folder (Storage Access Framework), and restore is offered
  on reinstall. Environment secrets are excluded by default.
- **Permissions onboarding:** guided setup for notifications, unrestricted
  battery, foreground service, backup folder and boot auto-start, each with
  live status and an Allow action.
- **Disclosed moderation:** activity metadata recording disclosed in the
  Privacy Policy and Terms and accepted on first run; warn, temporary
  suspend (Moderators, maximum 7 days) and permanent ban (Owner only), with
  an in-app ban/suspension screen and appeal route.

## V0.2.1 (BETA) — 2026-12-22

### Added

- In-app pip installer work. This version was not released separately; the
  pip installer was folded into the unified package installers delivered in
  later releases (see V0.3.1).

## V0.2.0 (BETA) — 2026-12-22

First public beta.

### Added

- **Python bots** running on-device in an embedded CPython interpreter
  (Chaquopy), with bundled packages including `requests`, `httpx`, `aiohttp`
  and `python-telegram-bot`.
- **Node.js 18 JavaScript bots** running in a separate supervised process,
  and **TypeScript bots** transpiled on-device with bundled Sucrase.
- **Java dex jars** (`classes.dex`, entry class `Main`) joining the app
  classpath; plain JVM jars are reported as needing `d8` conversion.
- **PHP and Go import and detection**, with a clear "runtime module coming"
  state. PHP and Go code does not execute yet and is not presented as
  working.
- Bot templates, code and environment editors, live logs, per-bot SQLite
  database, and import/export of bot code.
- Local-first design: bots run on the user's own phone using its CPU, RAM,
  storage and internet connection. No cloud server and no login.

---

Powered by **J4K iTeach, Inc.**
