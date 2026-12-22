# Security Policy

LeafHost runs user bot code locally on the user's phone. Bot code is not
sandboxed beyond Android app-private storage: only run code you trust.

- Bot tokens belong in the Env tab, never hardcoded in code or shared in
  screenshots. Tokens are masked in LeafHost logs.
- Exported bot .zip files include the env file. Treat exports as secrets.
- Signing keys, keystores, `.env` files, databases and any private/admin
  tooling must never be committed to this public repository (see .gitignore).

Report security issues privately to the maintainer (J4K iTeach) instead of
opening a public issue with exploit details or tokens.
