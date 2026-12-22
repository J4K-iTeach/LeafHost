# LeafHost on F-Droid — readiness assessment

**Verdict: NOT ready for the main F-Droid repository now.** LeafHost is
FOSS (MIT) and the store metadata groundwork is done, but the way the app
is currently built — a prebuilt `libnode.so` downloaded in CI, Chaquopy
binary wheels, and build-time downloads from PyPI — conflicts with
F-Droid's build-from-source rules. Those are solvable, but they are real
engineering work, not paperwork. The phased plan at the end gets LeafHost
distributed sooner (own repo / IzzyOnDroid) while the main-repo blockers
are worked on.

A draft fdroiddata metadata file lives at
[`docs/f-droid/com.j4k.leafhost.yml`](f-droid/com.j4k.leafhost.yml). It is
marked **DRAFT — NOT SUBMITTABLE YET**; do not copy it into fdroiddata
until the blockers below are resolved.

## The two routes into main F-Droid

1. **Request for Packaging (RFP)** — open an issue at
   https://gitlab.com/fdroid/rfp/-/issues asking F-Droid packagers to
   package LeafHost. Low effort for us, but packaging happens only if a
   volunteer picks it up, and the build blockers below would still have to
   be fixed in this repo first — an RFP for an unbuildable-from-source app
   will stall.
2. **fdroiddata merge request** — we write the metadata YAML ourselves and
   open an MR against https://gitlab.com/fdroid/fdroiddata. More work, but
   we control the timeline and reviewers give concrete feedback. This is
   the realistic route once the build is F-Droid-compatible; an RFP issue
   can still be opened first to discuss the executable-code-download
   question (below) before investing in the build work.

## Inclusion criteria (summary)

F-Droid's inclusion policy roughly requires: the app and all its
dependencies are free/open-source software; it builds from source on
F-Droid's infrastructure with no network access during the build and no
prebuilt binaries; no proprietary libraries, tracking or ads; anti-features
(non-free network services, etc.) are declared; releases are tagged in a
public git repo; and the app is actively maintained. LeafHost already
satisfies the licensing-of-our-own-code, no-tracking and anti-feature
declaration parts. The build parts are the problem.

## Blockers in detail

### 1. F-Droid builds from source — no prebuilt binaries, no build network

F-Droid compiles every app itself from the tagged source. Anything the
build needs must be in the repo or fetched by F-Droid's own mechanisms
(srclibs) before the offline build starts. Two parts of the current build
break this:

- **Prebuilt `libnode.so`.** CI downloads the nodejs-mobile v18.20.4 zip
  from GitHub releases, SHA-256-verifies it, and packages the prebuilt
  arm64 `libnode.so`. F-Droid will not accept a downloaded binary blob,
  however well verified. Node.js would have to be **built from source**
  in the F-Droid build (typically via an srclib pointing at the
  nodejs-mobile source). Building Node/V8 from source is **hard and
  long** — large codebase, long compile times that may strain F-Droid's
  build timeouts, and a fragile cross-compile to maintain on every Node
  update. This is the single biggest blocker.
- **Chaquopy binary wheels + build-time pip.** Chaquopy embeds CPython
  using prebuilt binary components from its own package index, and the
  `pip` block in `app/build.gradle.kts` downloads the bundled packages
  (requests, httpx, aiohttp, python-telegram-bot, …) from PyPI/Chaquopy
  at build time. F-Droid builds have **no network access**, so every
  dependency must be vendored into the repo or supplied via srclibs, and
  every bundled component must be FOSS with an audited license. Native
  wheels (aiohttp's multidict/yarl/frozenlist) are prebuilt binaries
  again — the same source-build problem as libnode, at smaller scale.

### 2. No Gradle wrapper

The repo has no `gradlew`; CI installs Gradle 9.3.1 via a setup action.
F-Droid builds expect a committed wrapper (or an explicitly supported
Gradle version). Commit `gradlew` + `gradle/wrapper/` pinned to 9.3.1 —
easy, do it in Phase 0.

### 3. Version tags, not just a rolling release

F-Droid's `UpdateCheckMode: Tags` / `AutoUpdateMode: Version` flow needs
real version tags (e.g. `v0.3.2`) pointing at the exact source of each
release. Today there is only the rolling `leafhost-latest` release, which
is deleted and recreated per build — unusable for F-Droid. Tag every
release `vX.Y.Z` and publish a matching GitHub release per tag (keep
`leafhost-latest` as a convenience alias if wanted).

### 4. Signing: reproducible builds vs F-Droid's own key

By default F-Droid signs APKs with its own key, so the F-Droid build
cannot install over the GitHub-release build (different signature) — users
must pick one source. The alternative is a **reproducible build** with
`AllowedAPKSigningKeys`, letting F-Droid verify its build matches ours
byte-for-byte and ship our signed APK. Reproducibility is extra work
(timestamps, build paths, the libnode/Chaquopy inputs) and only worth
attempting after the source-build blockers are solved. Decide explicitly;
do not promise users cross-source upgrades until then. Note V0.3.2's new
permanent key at least makes our own GitHub updates install-over clean.

### 5. Anti-features: executable-code downloads and NonFreeNet

- **User-requested executable code.** LeafHost's headline feature is
  downloading and running code the user asks for (pip from PyPI, npm from
  the npm registry, jars from Maven Central, plus the user's own bot
  code). F-Droid restricts apps that download executable code outside its
  review — this will need an explicit discussion with F-Droid (RFP issue
  is a good venue) and likely an anti-feature declaration. The mitigating
  facts: downloads are user-initiated, from the canonical public
  registries, integrity-verified (SHA-256 / npm integrity / SHA-1), and
  running user code is the app's entire disclosed purpose (like a terminal
  emulator). Still, expect scrutiny; a "no" here would end the main-repo
  route regardless of build fixes.
- **NonFreeNet** is already declared in the draft metadata: the app is
  useless without Telegram/Discord's non-free APIs and the PyPI/npm/Maven
  registries.

### 6. LGPL python-telegram-bot audit

`python-telegram-bot` is **LGPL-3.0** (see [NOTICE.md](../NOTICE.md)).
Bundling it is not automatically a problem — F-Droid ships LGPL code —
but we must audit compliance: license text included, source availability,
and users' ability to replace the library. The same audit must cover all
bundled transitive dependencies and Chaquopy/Node components before
submission.

### 7. Real-device screenshots

**Done (2026-12-22):** five real screenshots from the maintainer's
Samsung A05 (720×1600) are in
`fastlane/metadata/android/en-US/images/phoneScreenshots/` as `1.png`–`5.png`
(Home, My Bots, Live Logs, Database, Settings), mirrored in
`docs/assets/screenshots/` for the README. They are unedited captures —
the status bar shows 2% battery. Optional later: add Pkgs-tab and
code-editor shots, and retake at higher battery for polish.

### 8. Maturity and maintenance

F-Droid favours apps that are usable and actively maintained. LeafHost is
V0.4.7 BETA with the maintainer's own phone test still pending; the
moderation relay is deployed and connected since V0.4.6. Shipping a few stable, tagged,
phone-verified releases first materially improves acceptance odds — and
the RFP/MR discussion will go better with a track record.

### 9. Toolchain availability in F-Droid's build environment

Verify before submitting: **compileSdk 37 / targetSdk 35** (is API 37's
platform available to F-Droid's builders yet?), **NDK 27.2.12479018** and
**CMake 3.22.1** (pinned versions must exist in their SDK), and Gradle
9.3.1 support. Pinning to versions F-Droid does not carry means adjusting
the build. **arm64-v8a-only is fine** — F-Droid supports per-ABI builds;
LeafHost simply ships one ABI.

## Phased plan

### Phase 0 — now (cheap, do regardless of route)

- [ ] Tag releases properly: `v0.3.2` tag + matching GitHub release,
      keep `leafhost-latest` as the rolling alias.
- [ ] Commit the Gradle wrapper (`gradlew`, Gradle 9.3.1).
- [x] Real Samsung A05 screenshots captured into
      `fastlane/metadata/android/en-US/images/phoneScreenshots/` (1.png–5.png).
- [ ] Keep fastlane metadata updated per release (changelog per
      versionCode).
- [ ] Audit NOTICE.md licenses against exact shipped versions, including
      transitive deps and the LGPL-3.0 python-telegram-bot obligations.

### Phase 1 — distribute without main F-Droid

- **Own F-Droid repo:** run `fdroidserver` (or Repomaker) to publish a
  LeafHost F-Droid repository from our own signed APKs, hosted e.g. on
  GitHub Pages. Users add the repo URL to the F-Droid client and get
  updates with our permanent signing key — full control, no source-build
  requirement, available as soon as Phase 0 is done.
- **IzzyOnDroid:** a well-known third-party F-Droid repo that accepts
  **prebuilt APKs from GitHub releases** (no source build), provided the
  app is FOSS-licensed, has fastlane metadata, contains no trackers, and
  declares its anti-features. LeafHost fits that shape once tagged
  releases + screenshots exist. Apply via their repo inclusion process
  and declare NonFreeNet + the code-download behaviour honestly.

### Phase 2 — main F-Droid (the hard part)

- [ ] Open an RFP issue (https://gitlab.com/fdroid/rfp/-/issues) to get
      F-Droid's position on user-requested executable-code downloads
      **before** investing in build rework.
- [ ] Build Node.js from source in the F-Droid build (srclib for
      nodejs-mobile), or evaluate **modularising the runtimes** —
      shipping a small core app and fetching runtime modules separately.
      Note: downloadable executable modules are *also* restricted by
      F-Droid policy, so this only works if F-Droid agrees to the model;
      discuss it in the RFP rather than assuming.
- [ ] Vendor or srclib all Python dependencies; remove build-time network
      (Chaquopy index + PyPI) from the build; source-build or drop native
      wheels.
- [ ] Confirm SDK/NDK/CMake/Gradle versions exist in F-Droid's builder;
      adjust pins if needed.
- [ ] Decide signing: F-Droid's key (separate install source) vs
      reproducible build + `AllowedAPKSigningKeys`.
- [ ] Finalise `docs/f-droid/com.j4k.leafhost.yml`, copy into fdroiddata,
      open the MR, iterate with reviewers.

## Exact next steps for Jodey

1. **Test V0.3.2 on your Samsung A05** and report what works/breaks —
   screenshots and every store route depend on this.
2. Say go on **Phase 0**: Muse tags `v0.3.2`, adds the Gradle wrapper,
   and prepares the tagged release (your one approval tap for the upload).
3. ~~Take real screenshots~~ Done 2026-12-22: 5 A05 screenshots committed
   locally (Home/Bots/Logs/Database/Settings); upload pending approval.
4. Pick the Phase 1 route: **own F-Droid repo** (Muse sets up
   fdroidserver + GitHub Pages), **IzzyOnDroid application**, or both.
5. Only then decide whether main F-Droid (Phase 2) is worth the
   Node/Python source-build effort — starting with the RFP discussion,
   which costs nothing but a GitLab issue.

---

Powered by J4K iTeach, Inc.
