# LeafHost

**Local bot hosting on your phone.** Telegram and Discord bots run on your
own device using its CPU, RAM, storage and internet — no cloud hosting bill.

Powered by J4K iTeach, Inc.

## V0.2 features

- **Home dashboard** — real RAM / storage / battery, running bots, live logs preview
- **My Bots** — real bot avatars, RUNNING/STOPPED + uptime, start/stop/restart
- **Languages actually used for Telegram/Discord bots** — Python 3.13,
  Node.js 18 JavaScript, and TypeScript (transpiled on-device with bundled
  Sucrase). Java dex jars (`classes.dex`) run; PHP/Go are detected/imported
  with a clear runtime-module-coming state (not faked)
- **Templates** — Telegram/Discord/Echo/Blank in Python and Node.js, plus
  Telegram TypeScript (all stdlib/fetch, no packages needed)
- **Import / export** — import `.py/.js/.ts/.php/.go/.jar` or `.zip`
  (entry-file detection incl. `package.json`), duplicate, delete, export `.zip`
- **Code editor** — edit the bot's main file in-app, save / save+restart
- **Env secrets** — `KEY=VALUE` editor, app-private storage, masked in logs
- **Live Logs** — per-bot + All, timestamps, colored INFO/OK/MSG/DB/WARN/ERROR,
  auto-scroll, pause, search, copy, share, clear, capped buffer + file rotation
- **Local database** — per-bot SQLite, table list + row counts, read-only
  SELECT console, export `.db`
- **Stable runtime** — foreground service, cooperative stop, crash capture,
  auto-restart with backoff, optional keep-awake and auto-start after reboot,
  battery-optimization exemption shortcut, force-restart engine
- **Settings** — dark/light theme (same layout), update checker, About,
  Privacy / Terms / Acceptable Use, first-run acceptable-use acceptance

## Tech

- Native Java Android Views (no Compose, no WebView)
- Chaquopy 17.2.0, embedded Python 3.13, standard library only
- nodejs-mobile v18.20.4 `libnode.so` (~62 MB arm64, downloaded + SHA-256
  verified in CI, never committed), JNI bridge, Node in a separate `:node`
  foreground-service process, file-based IPC for logs/state, Sucrase 3.35.1
  (MIT, bundled) for TypeScript
- `arm64-v8a` only, minSdk 26 (Android 8+), compileSdk 37, Java 17
- Python bots run in threads inside one embedded CPython interpreter;
  Node/TypeScript bots run in a supervisor inside the `:node` process
  (Node starts once per process; force-stop restarts that process)

## Honest limits

- Bots stop if the phone is off, out of battery, offline, or Android kills
  the app. Foreground service + battery exemption reduce this; they do not
  remove it. LeafHost is not 24/7 cloud hosting.
- Stop is cooperative: templates check `LEAFHOST_STOP`. Code that ignores it
  keeps its thread until it returns or you use Force Restart Engine.
- Discord gateway bots need the `ws`/`discord.js` package; the package
  installer is a later phase. Discord webhook bots work today in Python/Node.
- PHP/Go runtime modules and any account/relay are later phases. Plain JVM
  jars cannot run on Android; Java bots must be dex jars (`classes.dex`).
- No account and no telemetry. Code, secrets, databases and logs stay
  on the phone. See PRIVACY.md.

## Bot code contract

Python templates get `LEAFHOST_STOP`, `LEAFHOST_BOT_DIR`, `BOT_ENV`.
Node/TypeScript templates get `leafhost.env(key)`, `leafhost.shouldStop()`,
`leafhost.botDir`. Print/log lines starting with `OK `, `MSG `, `WARN `,
`DB `, `ERROR ` or `INFO ` for colored live-log levels. Never hardcode
tokens; use the Env tab.

## Language table

| Language | Status |
|---|---|
| Python 3.13 `.py` | Runs locally |
| JavaScript (Node.js 18) `.js` | Runs locally |
| TypeScript `.ts` | Runs locally (Sucrase transpile) |
| Java dex jar `.jar` | Runs (`classes.dex`, entry `Main`) |
| PHP `.php` | Import/detect, runtime module coming |
| Go `.go` | Import/detect, runtime module coming |

## Build

GitHub Actions workflow `.github/workflows/build-leafhost.yml` builds a debug
APK (JDK 17 + Python 3.13 + Gradle 9.3.1 + NDK/CMake + verified libnode download) and publishes it to the
`leafhost-latest` release. Before a public release, add a permanent signing
key via GitHub Secrets so updates install over previous versions.

## License

MIT. See LICENSE.
