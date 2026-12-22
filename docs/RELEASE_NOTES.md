# LeafHost V0.4.7 (BETA) — Local bot hosting for Android

LeafHost runs Telegram and Discord bots directly on the user's own
phone. No external server, hosting subscription, or account login is
required; the device itself provides the computing resources, storage,
and internet connection.

**Powered by J4K iTeach, Inc.**

## Download and installation

1. Download **LeafHost.apk** from this release.
2. LeafHost requires an **arm64 Android 8.0 or later** device. Updates
   install over the previous version; uninstalling is not required.
3. On first launch, review and accept the terms, allow
   **notifications**, and set battery usage to **Unrestricted** so that
   bots continue running continuously.
4. To create a bot, select **Telegram or Discord**, select a language,
   enter the bot token in the Environment section, and press Start.

## What's new in V0.4.7

- **Moderation command queue** — the Owner and Moderators can now
  investigate a reported bot without waiting for a manual review
  upload: they may request a bot's file list (names and sizes only),
  view a bot file, request recent logs, and start, stop, or restart a
  bot remotely. Only the Owner may edit a bot file remotely, and every
  remote edit keeps the previous version on the phone as a `.bak`
  backup and is recorded in the on-device activity log. Commands are
  polled on launch and every 60 seconds. Environment secrets,
  installed packages, and databases are always excluded from file
  lists, file views, and remote edits, and token-like secrets are
  masked in uploaded file content and logs. This behaviour is
  disclosed in the Privacy Policy and Terms of Use.
- **Live logs for moderators** — while a bot is running, the app sends
  its recent log tail (at most 100 masked lines, once per minute) to
  the safety service, which retains at most the latest 500 lines per
  bot, so the Owner and Moderators can follow live logs during an
  investigation.
- **Clearer navigation icons** — the Logs tab now shows a terminal
  window with a prompt, input line, and live dot, and the Settings
  tab shows a proper toothed gear instead of a sun-like symbol.

## What's new in V0.4.6

- **Report Bug delivery connected** — reports submitted in Settings are
  now delivered to the LeafHost Owner and Moderators, together with the
  disclosed platform-safety activity sync described in the Privacy
  Policy. Bot tokens and environment secrets are never uploaded.
- **Online status for moderators** — on launch the app registers its
  LeafHost ID and syncs existing activity and queued reports, then
  sends a silent heartbeat every 60 seconds (running-bot count, app
  version, platform) while the app or its foreground service is alive,
  so the Admin panel shows who is online. Failures back off quietly.
- **Duplicate-instance fix** — a bot can no longer run twice at the
  same time. Start, resume after an app update, the watchdog and
  Restart now share one single-instance lock per bot: a second start is
  a no-op, Restart shows RESTARTING instantly and waits for the previous
  instance to fully stop polling before the new one starts, and Stop
  cancels polling totally. This removes the Telegram
  "Conflict: terminated by other getUpdates request" storm after
  update/resume and stop/start/restart. The Telegram template also
  counts Conflict errors, logs them concisely and backs off.

## What's new in V0.4.5

- **Instant Stop and Restart** — pressing Stop updates the bot status
  to Stopped immediately, and pressing Restart starts the bot again
  without the previous fixed waiting period. Restart begins as soon as
  the previous instance has exited, and crash-recovery delays do not
  apply to a manual restart.
- **Improved stop handling in the templates** — the Telegram and
  Discord templates now check the stop signal more frequently, and the
  Node.js and TypeScript templates provide a stop function that closes
  the Telegram or Discord connection when the bot is stopped or
  restarted.
- **Report Bug** — a Report Bug option is now available in Settings.
  Submitted reports are received by the Owner and Moderators for
  review.

> Existing bots retain their current main file. The single-instance
> engine/runner fix applies to them automatically; to use the updated
> template Conflict handling, recreate the bot or copy the new template
> code into the existing bot.

## Features

- **Languages that run on the device:** Python 3.13, Node.js 18
  JavaScript, TypeScript, and Java (dex jar).
- **Package installers for every language:** Python **pip** (PyPI),
  Node.js and TypeScript **npm**, and Java **Maven** jars, with
  quick-install options, `requirements.txt` and `package.json`
  support, and integrity verification.
- **Structured .zip projects** — import a complete bot folder tree
  (`handlers/`, `src/commands/`, utilities, and data), with automatic
  entry-file detection, a built-in file manager, and a code editor.
- **Database tools** — per-bot SQLite storage with a table browser, an
  SQL console, and **database import and export** (`.db`, `.sqlite`,
  and `.sql`) with automatic backup.
- **Live logs** — real-time per-bot and All Bots views, with search,
  pause, copy and share functions, and token masking.
- **Continuous running** — bots resume after the app is closed from
  Recents, after an app update, and after a device restart, until the
  user stops them. A watchdog provides crash auto-restart.
- **Backup that survives uninstall** — select a backup folder and
  restore bots after reinstalling. Secrets are excluded by default.
- **Create wizard with exact icons** — official Telegram and Discord
  marks and real language logos, with platform-matched starter
  templates.
- **No login** — a LeafHost ID identifies the device. The Privacy
  Policy, Terms of Use, Security information, and Acceptable Use
  Policy are included in the application.

## Limitations

- Bots stop when the phone is **switched off, out of battery,
  force-stopped, or offline**, because they run on the device rather
  than in the cloud.
- Stop is cooperative for user code that does not check the LeafHost
  stop signal and does not provide a stop function. Such code may
  continue running until it exits or the engine is force-restarted
  from Settings. The templates provided by LeafHost stop promptly.
- **Telegram and Discord API rate limits continue to apply**, as do
  the phone's processor, memory, temperature, and internet speed.
- **PHP and Go** projects can be imported and detected; their
  runtimes will be provided in a later release.
- Native Python packages without an Android build cannot be installed
  at runtime. LeafHost reports this clearly when it occurs.

## Changelog

- **V0.4.7** — Moderation command queue (file list/view, logs, remote
  start/stop/restart; Owner-only file edit with `.bak` backup), masked
  live-log tails for moderators, and clearer Logs/Settings navigation
  icons.
- **V0.4.6** — Report Bug delivery and platform-safety sync connected;
  online heartbeat for moderators; duplicate-instance fix.
- **V0.4.5** — Instant Stop and Restart, formal release notes, and
  Settings > Report Bug.
- **V0.4.4** — Hypersonic performance mode with concurrent update
  handling, anti-spam protection, flood-resistant live logs, and a
  Performance setting with Hypersonic and Balanced modes.
- **V0.4.3** — Telegram template resilience on weak mobile data
  (30-second timeouts, reply auto-retry, concise errors); fixed a
  false requirements warning.
- **V0.4.2** — Fixed the Telegram `set_wakeup_fd` crash in bot
  threads; fixed pip `requires_python: null` (pytz) and a pyaes
  false-native error.
- **V0.4.1** — Pip metadata null handling (merged into V0.4.2).
- **V0.4.0** — Fixed pip package-name parsing and a New Bot crash;
  crash log with a Copy button on the next launch.
- **V0.3.9** — Pip installer hardening: bundled packages are skipped,
  pure-Python source packages install, and native-package errors are
  reported clearly.
- **V0.3.8** — Database import and export with validation, preview,
  automatic backup, and `.sql` import with rollback.
- **V0.3.7** — Structured .zip projects with folder tree, entry
  detection, and file manager; exact Telegram, Discord, and language
  icons.
- **V0.3.6** — Official brand icons in the wizard, bot list, and Pkgs
  tab.
- **V0.3.5** — Continuous-running hardening: desired-state resume,
  watchdog, wake and Wi-Fi locks, and battery setup guidance.
- **V0.3.4** — Create Bot wizard (Platform, Language, Create), compact
  formal interface, and moderator-review Acceptable Use Policy.
- **V0.3.3** — Fixed-size buttons, clean bottom navigation, and a
  formal welcome dialog.
- **V0.3.2** — Permanent signing, so updates install over the previous
  version, and a smaller launcher icon.
- **V0.3.1** — No-login LeafHost ID, unified package installers, backup
  folder, permissions onboarding, and activity log.

---

LeafHost is in **BETA**. Users are requested to report defects through
**Settings > Report Bug**, including the relevant live logs where
possible, so that each report can be reviewed and addressed. Thank you
for participating in testing.
