# Security Policy

LeafHost runs user bot code locally on the user's phone. Bot code is not
sandboxed beyond Android app-private storage: only run code you trust.

- Bot tokens belong in the Env tab, never hardcoded in code or shared in
  screenshots. Tokens are masked in logs and activity metadata, excluded
  from backups by default, and never uploaded or shown to the Owner/Moderators.
- Exported bot .zip files include the env file. Treat exports as secrets.
- Package installs are integrity-verified: PyPI SHA-256 (pip), npm
  sha512/sha1 integrity, Maven Central SHA-1. Native-code packages that
  cannot run on Android fail with a clear error instead of half-installing.
- Two-APK architecture: this public APK is the **user** app only. It
  contains no Owner/Moderator panel, no role unlock, no moderation
  credential and no secret. Its only relay traffic is user-side sync
  (register LeafHost ID, disclosed activity metadata, bot list, own status,
  flagged bot-file upload with env/secrets and installed packages excluded
  and size caps) over HTTPS, and only when `Identity.RELAY_URL` is set.
- The **private LeafHost Admin app** (Owner/Moderators) and the private
  relay server — their code, credentials, signing keys and database — must
  never be committed to this public repository. Signing keys, keystores,
  `.env` files and databases are gitignored.
- Relay traffic: TLS in transit, encryption at rest. LeafHost is not
  end-to-end private from disclosed platform moderation (see PRIVACY.md).
- Ban enforcement is client-side from relay-issued state; the relay remains
  the source of truth for bans, Moderator appointments and audit.

Report security issues privately to the maintainer (J4K iTeach) instead of
opening a public issue with exploit details or tokens.
