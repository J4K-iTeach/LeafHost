# LeafHost Relay API (private server contract)

Two-APK architecture:

- **Public LeafHost user app** (this repo) — runs bots locally. It contains
  no Owner/Moderator panel, no role unlock and no moderation credential.
  Its only relay traffic is the user-side sync below, over HTTPS, to
  `Identity.RELAY_URL` (connected by default since V0.4.6). If that URL
  were empty/non-https, sync would be an offline no-op.
- **Private LeafHost Admin app** — a separate APK for the Owner/Moderators
  (review queue, users/activity, warn, temporary suspend, permanent
  ban/unban, Moderator management, audit log). It is never published and
  its code never goes in this public repo.
- **Private relay** — the server both apps talk to. Its code, credentials
  and database never go in this public repo.

## Identity and auth

- No login. The user app identifies by LeafHost ID (`LH-<uuid>`), generated
  on-device. The ID is an identifier, not a credential: the relay must
  rate-limit user endpoints and must never accept moderation actions from
  them. Owner/Moderator authentication is handled privately between the
  LeafHost Admin app and the relay and is not specified here.
- TLS (HTTPS) only. The user app refuses non-https relay URLs.

## User endpoints (implemented in this app, `RelayClient`)

Sync runs on every main-process launch (LeafApp, including boot /
package-replaced resume — register + existing unsynced activity +
queued bug reports + bot list + own status) and debounced (5 s) after
activity events, on a background thread, best-effort: failures are
swallowed and retried on the next trigger. Steps run in order; each is
independent. A single deduped heartbeat scheduler additionally POSTs
every 60 s while the app process and/or the RuntimeService foreground
service is alive (one scheduler for both, in-flight dedupe, exponential
backoff to 5 min on failure, no log spam), so the Admin panel can show
the user online.
The command queue is polled at the end of each sync and after every
successful heartbeat; live-log tails upload after each heartbeat.
Remote edits write a `.bak` backup first and record a
`remote_file_edited` activity event; remote start/stop/restart record
`remote_bot_start` / `remote_bot_stop` / `remote_bot_restart`.

| Method | Path | Body / response |
|---|---|---|
| POST | `/v1/users/register` | `{leafHostId}` — idempotent, on every launch |
| POST | `/v1/users/heartbeat` | `{leafhostId, runningBots, appVersion, platform}` — every 60 s while app/foreground service alive; `runningBots` is the count of running/starting bots, `platform` is `"android"` |
| POST | `/v1/activity` | `{leafHostId, events:[{id,t,type,bot,detail}]}` — unsynced disclosed metadata, max 200 per batch; events are marked synced on-device only after a 2xx. Dedupe server-side by event `id` |
| POST | `/v1/bots` | `{leafHostId, bots:[{id,name,platform,language,running}]}` — bot list metadata only, never code/env; `id` addresses moderation commands |
| GET | `/v1/me/status?leafHostId=<id>` | `{state, reason, until, pendingReview}` — see below |
| POST | `/v1/review/upload` | `{leafHostId, reviewId, files:[{path,contentBase64}]}` — flagged bot files, see review rules |
| GET | `/v1/device/commands?leafhostId=<id>` | Moderation command queue poll (launch/sync + every 60 s heartbeat): `{commands:[{id,type,botId,path,content}]}` oldest first, max 20; types `request_directory`, `view_file`, `edit_file` (Owner-created only), `stop_bot`, `start_bot`, `restart_bot`, `request_logs`. Delivered commands are not redelivered for 5 minutes (lease) and expire after 7 days |
| POST | `/v1/device/commands/{id}/complete` | `{leafhostId, status:"completed"|"failed", result, files?:[{path,type,size,modifiedAt}], content?, logs?:[lines], error?}` — caps: 500 tree entries, 256 KB file content, 500 log lines; env/secret paths dropped/rejected, content and logs secret-masked. Idempotent: the first completion wins |
| POST | `/v1/logs` | `{leafhostId, botId, lines:[...]}` — masked live-log tail of a running bot (app sends max 100 lines on each heartbeat); relay overlap-merges snapshots and keeps the latest 500 lines per bot |
| POST | `/v1/reports` (alias `/api/reports`) | Bug report from Settings > Report a Bug: `{leafHostId, category, title, description, diagnostics?, crashLog?, recentLogs?}` — caps: title 120, description 4000, logs 16 KB each; token-like secrets scrubbed server-side; rate-limited per device/IP. Queued on-device while the relay is unreachable and flushed on sync |

### Status response

```json
{
  "state": "active | warned | suspended | banned",
  "reason": "human-readable reason or empty",
  "until": 1735689600000,
  "pendingReview": { "id": "review-id", "botName": "Bot Name" }
}
```

- `until` is epoch millis for `suspended` (null/0 = suspended until the
  relay clears it); ignored for other states. `banned` is permanent.
- `pendingReview` is `null` when no review is pending.
- The app applies the state locally: warned shows in Settings;
  suspended/banned stops running bots, blocks create/start, and shows the
  ban/suspension screen with appeal info. The relay stays the source of
  truth; the app re-checks on every sync.

### Review upload rules

When `pendingReview` is set, the app uploads the named bot's files once
per review id:

- Always excluded: env/secrets (`env.properties`, `.env*`, files with
  `secret` in the name, `credentials*`, `id_rsa*`, `token*`, `*.key`,
  `*.pem`, `*.p12`, `*.keystore`, `*.jks`), installed packages
  (`.leafhost-packages/`, `node_modules/`), `__pycache__/`, `.git/`,
  databases (`*.db`, `*.sqlite*`) and binaries (`*.jar`, `*.zip`, `*.pyc`,
  `*.so`, `*.node`). Paths escaping the bot folder are never followed.
- Caps: max 100 files, 256 KB per file, 2 MB total (raw bytes, before
  Base64). Oversize files are skipped, not truncated.
- The relay must also reject env/secret files server-side if present.
- This is disclosed in PRIVACY.md / TERMS.md and accepted on first run.

## Webhook and website tunnel (V0.6.0, user-enabled)

Optional per-bot public addresses, enabled by the user in the app. Both
use the same device tunnel: the phone long-polls the relay and answers
locally. Only a **hash of each secret** is stored on the relay; the bot
token and environment values never appear in an address.

| Method | Path | Contract |
|---|---|---|
| POST | `/hook/:leafHostId/:botId/:secret` | Public webhook receiver. Body capped at 256 KB, queued for the device, held a maximum of 10 minutes, then expired. The device long-polls, acknowledges delivery, and forwards the payload to the bot on `127.0.0.1`. Payloads are not read by the Owner/Moderators in normal operation. |
| ANY | `/site/:leafHostId/:botId/:secret/*path` | Public website address. The request is held on the relay only briefly (about 20 seconds) while the phone answers from its static `public/`/`www/` folder or the bot process (`PORT` injected). Caps: 1 MiB request / 2 MiB response. Request bodies and cookies are never logged. Anyone with the address can view the site. When the device is offline, the relay serves a formal offline page (503). |

Device-side tunnel endpoints (registration of the secret hash, long-poll
and acknowledgement) are authenticated by the LeafHost ID plus the secret
hash registration; exact paths are implemented in `WebhookManager` /
`SiteManager` and the private relay. Keeping webhooks or a website enabled
maintains a long-poll connection, which uses some battery and data.

## Relay storage (V0.6.0)

The relay stores users, activity, commands, audit log and webhook
registrations/deliveries in SQLite (`node:sqlite`) with a JSON fallback
when SQLite is unavailable. Its health response reports the storage
backend and whether storage is persistent, honestly: persistence across
restarts requires a persistent disk; on ephemeral free-tier storage, data
can be lost on restart or redeploy, and phones re-register on next launch.

## Private endpoints (LeafHost Admin app only — not in this app)

Listed only so the relay contract is complete; the public user app never
calls them and contains no code or credential for them.

| Method | Path | Who | Purpose |
|---|---|---|---|
| GET | `/v1/users` | Owner/Mod | Users: ID, bots, last active, status |
| GET | `/v1/users/{id}/activity` | Owner/Mod | Activity metadata timeline |
| GET | `/v1/review` | Owner/Mod | Review queue (reports/violations) |
| GET | `/v1/review/{id}/files` | Owner/Mod | Uploaded bot files (never env) |
| POST | `/v1/users/{id}/commands` | Owner/Mod (`edit_file` Owner only) | Queue a moderation command `{type, botId, path?, content?}`; env/secret paths rejected |
| GET | `/v1/users/{id}/commands?status=&botId=&limit=` | Owner/Mod | Command list newest first, with `result`, `files`, `content`, `logs`, `error`, `status` (`pending|delivered|completed|failed|expired`) |
| GET | `/v1/users/{id}/logs?botId=&limit=` | Owner/Mod | Masked live-log tail per bot (latest 500 lines retained); omit `botId` for all bots |
| POST | `/v1/users/{id}/warn` | Owner/Mod | Warning `{reason}` |
| POST | `/v1/users/{id}/suspend` | Owner/Mod | Temporary suspend `{until, reason}` (Mod max 7d) |
| POST | `/v1/users/{id}/ban` | Owner | Permanent ban `{reason}` |
| POST | `/v1/users/{id}/unban` | Owner | Remove ban/suspension |
| POST | `/v1/users/{id}/moderator` | Owner | Grant/revoke Moderator `{moderator: bool}` |
| POST | `/v1/review/{id}/escalate` | Mod | Report to Owner |
| GET | `/v1/audit` | Owner | Moderation audit log |
| GET | `/v1/reports?status=open` | Owner/Mod | Bug reports submitted from the user app (newest first) |
| GET | `/v1/reports/{id}` | Owner/Mod | Bug report detail incl. diagnostics/logs |
| PATCH | `/v1/reports/{id}/status` | Owner/Mod | `{status: "open" \| "resolved"}` (also POST `.../resolve` / `.../reopen`); audited |

## Rules enforced server-side

- Moderators: no permanent ban, no Moderator management, suspend max 7 days.
- Moderators: no `edit_file` commands (Owner only); file list/view, log
  requests and remote start/stop/restart are Owner+Moderator. Every command
  creation and completion is audit-logged.
- Every moderation action writes an audit entry (actor, action, target,
  time, reason) that the actor cannot edit.
- Env secrets/tokens are never accepted by any endpoint.
- Ban state is source-of-truth on the relay; user clients poll
  `/v1/me/status` and enforce locally.
- Data encrypted at rest; metadata retained for safety/audit, then deleted.
