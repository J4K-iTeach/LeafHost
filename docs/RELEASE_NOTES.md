# LeafHost V0.3.3 (BETA)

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

Later phases: private relay + LeafHost Admin app deployment, PHP/Go runtimes. Bots stop if the
phone is off, out of battery, offline, or Android stops the app.


V0.3.2: permanent signing (updates install over; uninstall old debug-signed LeafHost once before first install) and smaller launcher icon.

V0.3.3: fixed-size buttons everywhere (primary 48dp, chips 40dp, single line), compact All Bots selector, equal Live Logs chips, clean bottom navigation with no selected pill and uniform larger line icons, and a formal welcome dialog on first open.
