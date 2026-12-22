# LeafHost Privacy Policy (V0.6.0)

Powered by J4K iTeach, Inc.

## No login, device identity

LeafHost has no account or login. Your identity is a random **LeafHost ID**
generated on your device (a hashed Android ID is kept only as a fallback
hint, never shown raw). Losing the device, clearing app data, or a factory
reset loses the identity unless you restore a backup containing it.

## What stays on your phone

Bot code, env secrets/tokens, local databases and installed packages
stay in app-private storage. Logs stay on the phone except for the
masked live-log tails described under "Moderation commands and live
logs" below. **Env secrets are never uploaded and never
shown to the Owner or Moderators.** They are excluded from backups unless
you explicitly enable "Include env secrets in backup" (with a warning).

## Activity metadata (disclosed moderation)

LeafHost logs activity **metadata** on-device: bot created / started /
stopped / crashed, package installed/uninstalled, file imported/exported,
permission, backup and ban changes, with timestamps, your LeafHost ID,
and bot name/language/running state. You can view and export this log in
Settings > My Activity Log and clear the local copy.

The private LeafHost relay is connected by default (V0.4.6). On launch
this app registers your LeafHost ID with the relay and sends this same
metadata plus your bot list (name, language, running state) to the relay
(TLS in transit, encrypted at rest) so the **Owner and Moderators can
review platform activity** and enforce the rules. They do this in a
**separate private LeafHost Admin app**; this public user app contains
no moderation panel. Sync runs on app start and after activity events,
and a silent heartbeat every 60 seconds while the app or its foreground
service is alive reports your LeafHost ID, running-bot count, app
version and platform so moderators can see that you are online.

## Bot file review

Only on a user report or suspected rule violation may the relay flag a bot
for review; the app then uploads that bot's files (code, package manifests
such as `requirements.txt`/`package.json`, and logs) for the
Owner/Moderators to review in the separate private LeafHost Admin app.
Uploads always exclude env/secrets (`env.properties`, `.env*`, secret /
credential / key files), installed packages (`.leafhost-packages/`,
`node_modules/`), databases and binaries, and are capped (max 100 files,
256 KB per file, 2 MB total). Env secrets/tokens are excluded always.

## Moderation commands and live logs (V0.4.7)

To investigate reports and enforce the rules, the **Owner and Moderators**
may queue commands for your device through the relay. The app polls for
them on launch and every 60 seconds and executes them locally:

- **File list** — names, types and sizes of a bot's files (never contents).
- **File view** — the contents of one bot file, with token-like secrets
  masked before upload.
- **Log request** — the bot's recent log lines, secrets masked.
- **Remote start / stop / restart** of a bot.
- **Remote file edit — Owner only.** Moderators cannot edit files. Every
  remote edit keeps the previous version on your phone as a `.bak` backup
  and is recorded in your on-device activity log (Settings > My Activity
  Log), together with remote start/stop/restart actions.

While a bot is running, the app also sends its **recent log tail (at most
100 masked lines, once per minute)** to the relay so moderators can follow
live logs; the relay keeps at most the latest 500 lines per bot.

**Always excluded** from file lists, file views and remote edits: env
secrets (`env.properties`, `.env*`, secret/credential/key files), installed
packages (`.leafhost-packages/`, `node_modules/`), databases and binaries.
No command can read env secrets or run shell commands on your phone.

## Encryption honesty

Relay traffic uses TLS and relay storage is encrypted at rest. LeafHost is
**not end-to-end private from platform moderation**: authorized
the Owner/Moderators can review the metadata and reported files described
above. True E2E secrecy and moderation review conflict; we disclose moderation
instead of claiming both.

## Webhooks (optional, V0.6.0)

If you enable a webhook for a bot, LeafHost registers a public receiving
address on the relay
(`https://leafhost-admin.onrender.com/hook/<leafHostId>/<botId>/<secret>`).
Only a **hash of the webhook secret** is stored on the relay; the secret
itself is never stored there, and your bot token and environment values
never appear in the address. Incoming payloads (maximum 256 KB) are held
on the relay for a **maximum of 10 minutes**, then delivered to your bot
on this phone (`127.0.0.1`) and deleted; undelivered payloads expire.
Webhook payloads are **not read by the Owner or Moderators in normal
operation**; they pass through the relay only so they can reach your
phone. Keeping webhooks enabled maintains a long-poll connection from
your phone to the relay, which uses some battery and data. Disabling the
webhook revokes the address.

## Website hosting (optional, V0.6.0)

If you enable website hosting for a bot, its public address is
`https://leafhost-admin.onrender.com/site/<leafHostId>/<botId>/<secret>/...`.
Only a **hash of the website secret** is stored on the relay. Each visitor
request passes through the relay and is held there only briefly (about
20 seconds) while your phone answers; **request bodies and cookies are
never logged** on the relay. **Anyone who has the website address can
view the site** — the secret in the address is the only access control,
so share the address only with people you trust, and disable hosting or
rotate the secret if it leaks. When your phone is off or offline,
visitors see a formal offline page. Your bot token and environment values
never appear in the address.

## Alerts (off by default)

Alerts (bot crash, unexpected stop, critical health, low battery, update
available) are **off by default** and are enabled only in Settings >
Alerts. Alerts are generated and shown on this device; they are not sent
to the relay. This is separate from the foreground-service notification
permission LeafHost requests at startup, which Android requires for
running bots in the background.

## Never collected

Bot tokens, passwords, private chats, contacts, location, or secret code
silently. Network traffic goes where your bots send it (Telegram/Discord
APIs you configure), to package registries when you install packages
(PyPI, npm, Maven Central), and to GitHub for the optional update check.

## Backup

If you choose a backup folder, `leafhost-backup.zip` is written there via
the system folder picker and survives uninstalling LeafHost. A factory
reset or deleting that folder destroys it. You can also export a bot
backup (with a manifest) to `Downloads/LeafHost` or share it; environment
secrets are included only if you explicitly enable that option, which is
**off by default**. Anyone who obtains an exported backup file can read
its contents, so store and share backups carefully.

## Retention, children, changes

On-device activity is capped (rotated) and clearable. Relay metadata is
kept while needed for safety, bans and audit, then deleted. LeafHost is
not for children under 13 or your local minimum age. Material changes to
this policy will be disclosed in-app before they apply.
