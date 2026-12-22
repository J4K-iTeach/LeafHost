# LeafHost V0.4.8 (BETA) — Local bot hosting for Android

LeafHost runs Telegram and Discord bots directly on your own phone. No cloud server, hosting fee, or login is required.

**Powered by J4K iTeach, Inc.**

## Download and installation
1. Download **LeafHost.apk** from this release (arm64, Android 8.0 or later).
2. Updates install over the previous version; uninstalling is not required.
3. On first launch, accept the terms, allow notifications, and set battery usage to **Unrestricted**.

## What's new in V0.4.8
- Top header bar removed; every screen now starts with its page title.
- Screenshots added to the GitHub README and F-Droid metadata.

## Features
- Python 3.13, Node.js 18, TypeScript, and Java run on the device.
- pip, npm, and Maven package installers with integrity verification.
- Structured .zip projects, file manager, and code editor.
- 24/7 running with crash auto-restart and boot resume.
- Live logs, per-bot SQLite database, and database import/export.
- No login; backup folder restores bots after reinstalling.

## Limitations
Bots stop when the phone is off, out of battery, force-stopped, or offline. Telegram/Discord API rate limits and device performance still apply; PHP and Go runtimes are coming later.

Please report defects via **Settings > Report Bug**. Thank you for testing.
