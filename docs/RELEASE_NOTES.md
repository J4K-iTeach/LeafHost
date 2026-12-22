# LeafHost V0.4.4 (BETA)

- Hypersonic performance: bots keep working under command spam because
  they run on your own phone's CPU/RAM. Telegram Python template now
  handles updates concurrently (128 in parallel, 32-connection pool),
  Telegraf uses a keep-alive agent, Discord templates use minimal
  intents, and every template has a per-user 0.5s anti-spam cooldown
  plus (Telegram) an outgoing rate gate under Telegram's roughly
  30 messages/second bot limit, so spam queues instead of earning a
  flood-wait ban. Note: existing bots keep their current main file -
  recreate the bot or copy the new template code to get this.
- Spam-proof logs: identical lines coalesce into a repeat count (xN),
  unique-line floods are sampled per bot with a summary (ERROR lines
  never sampled away), log files are written buffered/async with
  rotation, Live Logs re-renders at most about 4x/second and only when
  changed, and the old flood guard no longer stops a bot for logging.
- Runtime tuning: Python batched log bridge + thread-switch/GC tuning,
  Node heap sized to phone RAM (clamped), larger libuv thread pool,
  batched/coalescing Node supervisor logs, SQLite WAL/cache helper in
  templates.
- Settings > Performance: Hypersonic (default) / Balanced toggle
  (LEAFHOST_PERF for bots). Home shows performance mode, CPU cores,
  LeafHost RAM and thermal state with hot/low-battery warnings.
  Honest limits: device CPU/RAM/heat/internet and Telegram/Discord API
  rate limits still apply.

# LeafHost V0.4.3 (BETA)

- Telegram Python template is resilient on weak mobile data: 30s
  connect/read/write/pool timeouts (polling read timeout 60s for the
  30s long-poll), bootstrap_retries=10 at start, replies retry once
  after a network timeout, and a concise error handler replaces the
  full traceback flood for TimedOut/NetworkError. Note: existing bots
  keep their current main.py - recreate the bot or copy the new
  template code to get this.
- Fixed false "requirements.txt found but not installed yet" warning
  on every start when all requirements are already bundled in the APK
  (e.g. python-telegram-bot) or installed for the bot.

# LeafHost V0.4.2 (BETA)

- Telegram Python bots no longer crash with "set_wakeup_fd only works in
  main thread": the template uses run_polling(stop_signals=None,
  close_loop=False) with a LEAFHOST_STOP watcher, and the Python runner
  guards signal.set_wakeup_fd / signal.signal / asyncio
  add_signal_handler in bot worker threads, so any user bot
  (python-telegram-bot, discord.py, Pyrogram, Telethon) is safe.
  Discord template stops via LEAFHOST_STOP watcher too.
- Pip: pure-Python source packages like pyaes (Pyrogram/Telethon
  dependency) are no longer misreported as native. Sdist native
  detection now inspects the actual build configuration: compiled
  binaries in the package, native build backends (maturin,
  setuptools-rust, scikit-build, meson-python), and extensions really
  declared in setup.py/setup.cfg (comments, docstrings, tests,
  examples and optional accelerators with a pure fallback no longer
  false-positive), with the reason named in the error.


- Pip fix: packages with `requires_python: null` on PyPI (e.g. pytz) no longer fail with a wrong Python-version error; Android JSON null coercion is handled for all pip metadata.


Local bot hosting on your phone. Powered by J4K iTeach, Inc.

- Fixed pip installs failing for every package: the requirement parser
  matched only the first letter of the package name (discord.py was
  resolved as "d"). discord.py, pyrogram and pytz now resolve correctly.
- Fixed New Bot crash: brand icon vector paths normalized for Android
  (packed SVG arc flags), icon drawing can no longer crash a screen, and
  the Create wizard has a crash guard with a simple fallback dialog.
- Crash log saved on any uncaught crash and shown on next launch with a
  Copy button.

# LeafHost V0.3.9 (BETA)

Local bot hosting on your phone. Powered by J4K iTeach, Inc.

- Package installers for every running language, unified Pkgs tab:
  Python pip (bundled + PyPI installer), Node/TypeScript npm (telegraf,
  discord.js, axios, ws, dotenv, node-telegram-bot-api quick chips,
  semver + recursive deps + integrity check + package.json install),
  Java Maven Central jars into libs/ (SHA-1 verified, dex classpath).
  PHP Composer / Go modules show runtime-module state (not faked)
- No login: LeafHost ID device identity in Settings
- Two-APK architecture: this public user APK has no Owner/Moderator panel,
  no role unlock and no moderation credential. Moderation lives in a
  separate private LeafHost Admin app (Owner/Moderators) + private relay,
  never public. User-side relay sync is implemented for real (HTTPS,
  background, best-effort): register LeafHost ID, upload unsynced activity
  metadata (marked synced), upload bot list (name/language/running), fetch
  own active/warned/suspended/banned status and enforce it, and upload
  flagged bot files for review excluding env/secrets and installed
  packages with size caps. Sync runs on app start and debounced after
  activity events; while `Identity.RELAY_URL` is empty it is an offline
  no-op (docs/RELAY_API.md)
- Disclosed activity metadata log (view/export in Settings); ban and
  suspension enforcement with appeal screen; env secrets never uploaded
- Backup to a chosen folder survives uninstall (auto + manual, restore on
  reinstall; env excluded by default; factory reset wipes it)
- Permissions onboarding: notifications, battery unrestricted, foreground
  service, backup folder, boot auto-start
- Bot search/sort, per-bot storage, scheduled restart, log-flood guard
- Complete Privacy / Terms / Security / Acceptable Use, first-run consent
- Python 3.13, Node.js 18, TypeScript, Java dex jars run locally;
  arm64-v8a, Android 8+

Later phases: private relay + LeafHost Admin app deployment, PHP/Go runtimes. Closing or
swiping the app away does not stop bots; Force Stop, phone off, dead battery or no internet do.


V0.3.2: permanent signing (updates install over; uninstall old debug-signed LeafHost once before first install) and smaller launcher icon.

V0.3.3: fixed-size buttons everywhere (primary 48dp, chips 40dp, single line), compact All Bots selector, equal Live Logs chips, clean bottom navigation with no selected pill and uniform larger line icons, and a formal welcome dialog on first open.

V0.3.4: create-bot wizard (1 Platform with Telegram/Discord cards and Custom/Import, 2 Language cards, 3 name + template summary), platform badges on bot avatars, matching templates (python-telegram-bot, discord.py, Telegraf, discord.js, TypeScript variants, Java/PHP/Go), BOT_TOKEN env placeholder, compact formal UI throughout (smaller header/buttons/cards/nav, bordered containers), and formal Acceptable Use / Privacy / Terms wording referring to review by LeafHost moderators.

V0.3.5: 24/7 hardening — desired-state persistence (started bots resume after
swipe-close, process kill, app update and reboot until you stop them),
stopWithTask=false foreground services with persistent notification (running
count, uptime chronometer, Open / Stop all actions), onTaskRemoved recovery
alarm, 15-minute watchdog + 60-second in-service health tick (crashed Python/
Node bots and dead Node process restarted with backoff), wake + Wi-Fi locks
while bots run, keep-awake and auto-start defaults ON, prominent unrestricted-
battery setup card, 24/7 status container in Settings with Samsung
Never-sleeping-apps guidance.

V0.3.7: actual brand icons — Telegram gradient circle with official paper-plane proportions, Discord blurple Clyde mark, and real language logos (Python blue/yellow snakes, JavaScript/TypeScript letter squares, Java cup with orange steam, PHP indigo oval, Go cyan lettering) in the create wizard, template summary, bot list language badge, avatar platform badge and Pkgs tab headers.

V0.3.7: structured .zip projects — import preserves the full folder tree (wrapper folder stripped, zip-slip rejected, generated folders skipped with a summary dialog showing files/folders, detected platform/language/entry, requirements/package.json/.env), entry detection from Procfile, package.json main/scripts.start, main.py/bot.py/app.py/run.py, index/bot/main.js and src/index.*, selectable entry file in Overview, project-root working directory so handlers/utils imports and relative requires work, TypeScript compiled preserving structure, file-manager tree (expand/collapse, create file/folder, rename, delete, edit any text file, upload into a folder, export single file), export .zip preserving structure with optional env/database inclusion, duplicate copies the whole project, and wizard templates start with handlers/src-commands, utils and data folders.

V0.3.8: database import/export complete — Database tab Import Database (.db/.sqlite/.sqlite3 any name, "SQLite format 3" header + integrity_check validated, preview with size/tables/row counts, replace data.db with auto-backup data-backup-<timestamp>.db last 3 kept + restore, or keep original name / in data/ folder; running bot warned with Stop Bot and Continue), .sql dump import in one transaction with rollback on error, all database files in the project listed with make-main/export actions, export named <bot>-data.db with WAL checkpoint before export/replace, and zip import detects a database inside the project (root or data/) in the summary with an option to use it as the bot database.

V0.3.9: pip installer bug-fix release — bundled packages and their bundled dependencies are skipped at any depth (reinstalling aiohttp/requests at runtime shadowed the APK build), pure-Python source packages (.tar.gz/.zip sdist, e.g. pyaes) install when no wheel exists so Pyrogram/Telethon work, py2.py3/py27 compatible wheels accepted, native packages (pydantic-core/aiogram) fail with a clear named error instead of a generic failure, environment markers evaluated for Android/Python 3.13 (and/or/parentheses), version specs fixed (==1.2.*, ~=, extras), downloads retry with redirects and specific network/404/timeout errors, requirements.txt supports -r includes, continuations and hash lines, quick-install chips only list installable packages (bundled shown separately, aiogram removed), error dialog with Retry and Copy error, and runner sys.path puts this bot's packages first with .pth support.
