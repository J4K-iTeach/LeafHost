# LeafHost V0.4.4 (BETA) — Hypersonic local bot hosting

Run Telegram and Discord bots directly on your own phone — no server, no
hosting bill, no login. Your device is the server.

**Powered by J4K iTeach, Inc.**

## Download and install

1. Download **LeafHost.apk** from this release.
2. Requires **arm64 Android 8.0+**. Updates install over the previous
   version — no uninstall needed.
3. On first open, accept the terms, then allow **notifications** and set
   battery to **Unrestricted** so bots keep running 24/7.
4. Create a bot: choose **Telegram or Discord**, choose a language, add
   your bot token in Environment, then press Start.

## What's new in V0.4.4

- **Hypersonic performance** — Telegram bots handle updates concurrently
  (128 in parallel), with keep-alive connections and minimal Discord
  intents, so replies stay fast even under command spam.
- **Anti-spam protection** — per-user cooldown and an outgoing rate gate
  under Telegram's message limit, so spam queues instead of earning a
  flood-wait ban.
- **Spam-proof live logs** — repeated lines collapse into a repeat count
  `(xN)`, floods are sampled with a summary, and logging never freezes
  the app or stops your bot.
- **Performance toggle** — Settings > Performance: **Hypersonic**
  (default) or **Balanced** for battery saving. Home shows CPU cores,
  RAM use, and thermal state.
- Runtime tuning: Node memory sized to your phone, faster Python log
  bridge, SQLite WAL helper in templates.

> Existing bots keep their current main file. Recreate the bot (or copy
> the new template code) to get the V0.4.3–V0.4.4 template improvements.

## Features

- **Languages that run on-device:** Python 3.13, Node.js 18 JavaScript,
  TypeScript, and Java (dex jar).
- **Package installers for every language:** Python **pip** (PyPI),
  Node/TypeScript **npm**, Java **Maven** jars — quick-install chips,
  `requirements.txt` / `package.json` support, integrity-verified.
- **Structured .zip projects** — import a full bot folder tree
  (`handlers/`, `src/commands/`, utils, data), automatic entry-file
  detection, built-in file manager and code editor.
- **Database tools** — per-bot SQLite with table browser, SQL console,
  **database import/export** (`.db`, `.sqlite`, `.sql`) with auto-backup.
- **Live logs** — real-time per-bot and All Bots view, search, pause,
  copy/share, token masking.
- **24/7 running** — bots resume after swipe-close, app update, and
  reboot until you stop them. Crash auto-restart with watchdog.
- **Backup that survives uninstall** — choose a backup folder; restore
  your bots after reinstalling (secrets excluded by default).
- **Create wizard with exact icons** — official Telegram/Discord marks
  and real language logos, platform-matched starter templates.
- **No login** — a LeafHost ID identifies your device. Formal Privacy,
  Terms, Security, and Acceptable Use included in the app.

## Honest limits

- Bots stop if the phone is **off, out of battery, force-stopped, or
  offline** — they run on your device, not in the cloud.
- **Telegram/Discord API rate limits still apply**, as do your phone's
  CPU, RAM, heat, and internet speed.
- **PHP and Go** projects can be imported and detected; their runtimes
  are coming in a later release.
- Native Python packages without an Android build cannot be installed at
  runtime; LeafHost tells you clearly when that happens.

## Changelog

- **V0.4.3** — Telegram template resilient on weak mobile data (30s
  timeouts, reply auto-retry, concise errors); fixed false
  requirements warning.
- **V0.4.2** — Fixed Telegram `set_wakeup_fd` crash in bot threads;
  fixed pip `requires_python: null` (pytz) and pyaes false-native error.
- **V0.4.1** — Pip metadata null handling (merged into V0.4.2).
- **V0.4.0** — Fixed pip package-name parsing and New Bot crash; crash
  log with Copy button on next launch.
- **V0.3.9** — Pip installer hardening: bundled packages skipped,
  pure-Python source packages install, clear native-package errors.
- **V0.3.8** — Database import/export with validation, preview,
  auto-backup, and `.sql` import with rollback.
- **V0.3.7** — Structured .zip projects with folder tree, entry
  detection, and file manager; exact Telegram/Discord/language icons.
- **V0.3.6** — Official brand icons in wizard, bot list, and Pkgs tab.
- **V0.3.5** — 24/7 hardening: desired-state resume, watchdog,
  wake/Wi-Fi locks, battery setup guidance.
- **V0.3.4** — Create Bot wizard (Platform → Language → Create),
  compact formal UI, moderator-review Acceptable Use.
- **V0.3.3** — Fixed-size buttons, clean bottom navigation, formal
  welcome dialog.
- **V0.3.2** — Permanent signing (updates install over) and smaller
  launcher icon.
- **V0.3.1** — No-login LeafHost ID, unified package installers,
  backup folder, permissions onboarding, activity log.

---

LeafHost is in **BETA** — please report bugs with your live logs so they
can be fixed fast. Thank you for testing!
