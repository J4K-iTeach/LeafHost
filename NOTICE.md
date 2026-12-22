# Third-Party Notices

LeafHost itself is licensed under the [MIT License](LICENSE)
(© J4K iTeach, Inc.). It bundles or embeds the third-party components below,
each under its own license. This file is a summary for convenience — the
upstream license texts govern.

> **Verify before F-Droid submission:** license names and versions below
> must be re-checked against the exact upstream releases actually shipped
> (including transitive dependencies) before any F-Droid / IzzyOnDroid
> submission. See [docs/F-DROID.md](docs/F-DROID.md).

## Embedded runtimes

| Component | Version | License | Notes |
|---|---|---|---|
| [Chaquopy](https://chaquo.com/chaquopy/) | 17.2.0 | MIT (check upstream) | Embeds CPython in the Android app. Chaquopy is distributed under the MIT License — confirm against the 17.2.0 upstream release before relying on this. |
| [CPython](https://www.python.org/) | 3.13 | PSF License | The Python interpreter embedded via Chaquopy, including its standard library. |
| [nodejs-mobile](https://github.com/nodejs-mobile/nodejs-mobile) / [Node.js](https://nodejs.org/) | 18.20.4 (`libnode.so`) | MIT, plus bundled dependencies under their own licenses | Node.js core is MIT; Node bundles other components (for example V8, OpenSSL, libuv, ICU, zlib) under their respective licenses — see the `LICENSE` file in the Node.js / nodejs-mobile distribution for the full list. `libnode.so` is downloaded and SHA-256-verified at build time, never committed to this repo. |
| [Sucrase](https://github.com/alangpierce/sucrase) | 3.35.1 | MIT | TypeScript transpiler bundled in `app/src/main/assets/node/sucrase/`, shipped with its upstream `LICENSE` file. |

## Bundled Python packages

Installed into the APK at build time (Chaquopy `pip` block in
`app/build.gradle.kts`) so common bots work without a download:

| Package | License | Notes |
|---|---|---|
| [requests](https://requests.readthedocs.io/) | Apache-2.0 | |
| [httpx](https://www.python-httpx.org/) | BSD-3-Clause | |
| [aiohttp](https://docs.aiohttp.org/) | Apache-2.0 | Pinned to 3.10.10 on Python 3.13 builds and 3.9.1 on Python 3.11 builds (the versions whose native dependencies have Chaquopy Android wheels for each Python); its native dependencies (multidict, yarl, frozenlist, …) carry their own licenses — audit the full set before F-Droid. |
| [python-telegram-bot](https://python-telegram-bot.org/) | **LGPL-3.0** | ⚠️ Copyleft — note this one. Bundling an LGPL-3.0 library in an MIT-licensed app is generally workable (the library stays under LGPL-3.0 and users must be able to relink/replace it), but it needs an explicit compliance audit before F-Droid submission, including how the bundled copy can be replaced. |
| [beautifulsoup4](https://www.crummy.com/software/BeautifulSoup/) | MIT | |
| [python-dotenv](https://github.com/theskumar/python-dotenv) | BSD-3-Clause | |
| [schedule](https://github.com/dbader/schedule) | MIT | |

Transitive dependencies of the packages above (for example urllib3,
certifi, anyio, soupsieve) are not listed individually here; generate the
full list from the exact resolved versions at release time.

## Bundled PHP runtime (V0.6.0)

| Component | License | Notes |
|---|---|---|
| [PHP](https://www.php.net/) | PHP License v3.01 | The PHP CLI (`libphp.so`) and its dependency closure are fetched at build time in CI by `tools/fetch-php.py` from the official [Termux](https://termux.dev/) package repository (per architecture: aarch64, arm, i686, x86_64), verified against the repository `Packages` index hashes, and bundled in the APK `jniLibs`. The PHP binaries are not committed to this repository. PHP is distributed under the PHP License v3.01; the Termux packages that provide PHP and its libraries are built by the Termux project from the respective upstream sources, each under its own license (for example OpenSSL, libxml2, SQLite, zlib and curl — see the Termux package metadata for the exact set). Composer, when installed in-app at the user's request, is downloaded from getcomposer.org, verified, and remains under its own MIT license. |

## Packages installed at runtime

Packages a user installs through the in-app pip / npm / Maven / Composer
installers are
downloaded by the user, onto the user's device, from PyPI / the npm registry
/ Maven Central. They are not part of LeafHost and remain under their own
licenses.

## Brand icons

Platform and language glyphs (Telegram, Discord, Python, JavaScript,
TypeScript, PHP, Go, OpenJDK) are exact paths from
[Simple Icons](https://simpleicons.org) (CC0 1.0), fetched from
`https://cdn.simpleicons.org/{slug}` and stored as Android vector
drawables in `app/src/main/res/drawable/ic_brand_*.xml`. The glyphs are
used nominatively in platform/language pickers and badges only.

## Trademarks

Telegram, Discord, Python, Node.js and other names are trademarks of their
respective owners. LeafHost is an independent project and is not affiliated
with or endorsed by them.

---

Powered by J4K iTeach, Inc.
