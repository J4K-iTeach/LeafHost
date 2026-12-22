# LeafHost Terms of Use (V0.6.0)

Powered by J4K iTeach, Inc.

## Local hosting

LeafHost runs bots on your phone using your CPU, RAM, storage, battery and
internet. Bots stop when the phone is off, out of battery, offline, or
Android stops the app. No 24/7 uptime is guaranteed.

## No login, your identity

Your LeafHost ID is your identity. Keep your device, backup folder and bot
tokens safe. A lost identity cannot be recovered without your backup.

## Acceptable use

No illegal services/content, scams, phishing, stolen accounts/tokens,
spam or mass unsolicited messages, malware, copyright abuse, or evading a
ban with a new identity. Follow the terms of Telegram, Discord and every
platform your bots use. You are responsible for your bots and code; only
run code you trust (bot code is not sandboxed beyond Android app-private
storage).

## Enforcement, roles, appeal

- **Moderators** can review reports/activity, warn users, and temporarily
  suspend. They cannot permanently ban or manage Moderators. For
  investigation they may request a bot's file list, view a bot file,
  request or follow masked live logs, and start, stop or restart a bot
  remotely (see PRIVACY.md).
- The **Owner** can additionally permanently ban/unban, appoint/remove
  Moderators, and edit a bot file remotely; every remote edit keeps an
  on-device `.bak` backup and an activity-log entry. Moderators cannot
  edit files.
- Moderation is done in a separate **private LeafHost Admin app** for the
  Owner/Moderators, against a private relay. Neither is part of this
  public user app, which contains no moderation panel or credential.
- Every moderation action is audit-logged (actor, action, target, time,
  reason).
- Banned/suspended users cannot start or create bots. Appeal via J4K iTeach
  support with your LeafHost ID.

## Moderation and encryption

As disclosed in PRIVACY.md, activity metadata, reported bot files,
requested file lists/views and masked live-log tails of running bots can
be reviewed by the Owner/Moderators, who may also start, stop or restart
a bot remotely (file edit is Owner-only, with an on-device backup); env
secrets never leave your phone. Relay
data is encrypted in transit and at rest, but LeafHost is not end-to-end
private from platform moderation.

## Webhooks and website hosting

If you enable a webhook or website address for a bot, you are responsible
for what you receive and publish through it and for keeping its secret
private. Anyone who has a website address can view that site. Webhook and
website traffic passes through the relay as described in PRIVACY.md; these
features must not be used for illegal content, spam, phishing, malware,
or evading a suspension or ban. Availability depends on your phone being
on, online and running LeafHost; no uptime is guaranteed, webhook
payloads expire after 10 minutes, and website visitors see an offline
page when your phone cannot answer.

## Alerts

Alerts are optional and off by default. Enabling them does not guarantee
delivery: Android, battery settings and network conditions can delay or
suppress notifications.

## Backups, warranty, liability, updates

Backups survive uninstall only in your chosen folder; factory reset wipes
them. Exported backup files (for example in `Downloads/LeafHost`) are your
responsibility to store securely, especially if you chose to include
environment secrets. LeafHost is provided as-is without warranty; liability is limited to
the maximum extent allowed by law. Updates may change features and these
terms; material changes will be disclosed in-app.
