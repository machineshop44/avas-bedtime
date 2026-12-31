# AGENTS.md

## Code audit + pen test findings (2026-12-30)

Static audit + adversarial code review only (no code was built or run; an execution-risk check on cloned code blocked execution). Scope: 74 fetched text files (all Kotlin sources, manifests, Gradle, PowerShell publish scripts). Includes re-verification of the 2026-12-02 audit (1 Critical / 3 Important / 7 Minor) against current code (v0.6.21, versionCode 63). No hardcoded secrets found (secret-pattern scan clean).

**Dec 2 findings — re-verified status:**
- C1 debug-key release signing: **FIXED.** `app/build.gradle.kts:48-82` uses a private release keystore outside the repo and fails `assembleRelease` loudly without it (`:118-129`); `publish-apk-to-drive.ps1` re-signs with v3 key-rotation lineage and refuses a debug signer; see `SIGNING.md`.
- I1 cleartext/token: **MOSTLY FIXED, residual below.** `plex/PlexTransport.kt` blocks the token over public cleartext and guards redirects; network config trusts system CAs only.
- I2 no parent gate: **STILL OPEN** (finding 1 below).
- I3 exported alarm receiver: **FIXED.** `AndroidManifest.xml:45-48` `exported="false"`; only launcher + boot receiver export, enforced by the `verifyReleaseManifest` Gradle gate.
- M1 recovery counter, M2 old deps/lint off, M4 committed JDK path, M5 both exact-alarm permissions, M7 unbounded Wi-Fi lock: **STILL OPEN** (below). M3 settings-mapping duplication: still present. M6 no tests: **FIXED in part** — unit tests now cover transport, webhook validation, manifest security, log redaction, settings draft.

**Counts (current): 0 Critical, 2 Important, 6 Minor.**

### Important
1. **Settings still one tap from the kid home screen (Dec 2 I2, still open)** — `ui/KidHomeScreen.kt:422` gear `onClick = onOpenSettings`, no gate in `ui/BedtimeApp.kt`. A curious pre-reader can reach Plex sign-in (browser), server/playlist pickers, webhook field, and APK sharing. The hold-to-stop gesture already in this file is the pattern to reuse. Fix: press-and-hold (~3s, with progress) on the gear before navigating; keep Settings unlocked only until returning to the kid screen.
2. **Plex token can still cross the internet in cleartext via `*.plex.direct`, and ExoPlayer follows cross-protocol redirects with the token header** — `plex/PlexTransport.kt:30` treats any `http://*.plex.direct` host as safe, but plex.direct names resolve to the server's public address, so an http (not https) plex.direct connection sends `X-Plex-Token` unencrypted over the internet; separately `player/PlaylistPlayer.kt:40` sets `setAllowCrossProtocolRedirects(true)` with the token in default request properties (`:149-151`), so a redirect from the LAN server to a public http host would carry the header (the OkHttp path is guarded; the ExoPlayer path is not). Fix: require https for plex.direct (Plex offers it), rank https connections first, and disable cross-protocol redirects or strip the token on cross-host redirect.

### Minor
3. **Recovery counter never forgives (Dec 2 M1)** — `player/PlaylistPlayer.kt:61,253-258`: 8 errors spread across a whole night permanently drop to the offline tone. Fix: reset after ~30s of healthy playback or on track completion.
4. **Deps/toolchain a year+ behind; release lint disabled (Dec 2 M2)** — `build.gradle.kts` AGP 8.7.3/Kotlin 2.0.21; Compose BOM 2024.10.01, Media3 1.4.1, `targetSdk 35`; `app/build.gradle.kts:101-104` lint `checkReleaseBuilds=false, abortOnError=false`. Fix: one deliberate update pass; re-enable lint or baseline it.
5. **Machine-specific JDK path committed (Dec 2 M4)** — `gradle.properties:2` (`org.gradle.java.home=C:\Program Files\Microsoft\jdk-21...`) breaks the build on any other machine. Fix: move to user-level gradle.properties.
6. **Both exact-alarm permissions declared (Dec 2 M5)** — `AndroidManifest.xml:14-15`. Fix: keep `SCHEDULE_EXACT_ALARM` only.
7. **Wi-Fi lock with no timeout (Dec 2 M7)** — `session/BedtimeService.kt:702-707` `acquire()` unbounded for sessions up to ~14h. Fix: generous timeout with re-acquire while the session is active.
8. **Duplicated settings mapping (Dec 2 M3)** — `data/SettingsRepository.kt` still constructs `BedtimeSettings` in multiple places; a new setting added in one place silently won't stick. Fix: single `Preferences -> BedtimeSettings` mapper.

### UI review (code-only, not visually verified) — Grade: A-
Purpose-built kid UI: huge START/STOP targets, hold-to-stop with progress fill and hint state, themed scenes (unicorn/rainbow/ocean/forest/galaxy/night), calm night presentation, grown-ups hint text when unconfigured, content description on the settings gear. Top improvements: (1) the parent gate in finding 1 is also the top UI fix. (2) Gear target is 44dp (`KidHomeScreen.kt` ~line 438) — fine for adults, but its small size + corner placement is the only thing protecting Settings today; don't rely on obscurity. (3) Settings screen is ~1,015 lines in one file — group into collapsible sections (Music / Schedule / Stir detection / Notifications) so a tired parent at 8pm finds one knob fast. (4) Check subtitle/theme text contrast on the lightest themes (Rainbow) at night brightness — code uses theme tokens, but this audit couldn't render it.

### Keep or abandon? — Keep
No existing product does this job: Little Ears (kids' player, parental PIN, sleep timer) pulls from Jellyfin/local files, not a Plex playlist, and has no stir detection or parent notifications; Plex/Plexamp and kids' sleep-sound apps have no scheduled all-night session, microphone stir monitoring, Discord night summary, or offline-tone fallback. The integration with Andrew's Plex library and Ava's routine is the product. Verdict: **keep** — fix the parent gate and plex.direct cleartext, then let it be boring and reliable; resist feature growth.

## 2026-12-31 safe-fix pass

Branch `fix/2026-12-31-safe-pass`, merged into `master`. Built and unit-tested on Linux (debug APK, 26 unit tests passing, lint run).

- DONE — Parent gate: the settings gear no longer opens Settings on a tap. A grown-up holds it for 3 seconds (a ring fills around the gear), then answers a simple addition question. START no longer opens Settings when no playlist is picked; the hint now says "hold the gear".
- DONE — Recovery counter: `recoverySkips` resets after 30 seconds of healthy playback following a recovery, and when a track finishes normally, so scattered hiccups no longer add up to the offline tone over a night.
- DONE — Exact-alarm permissions: `SCHEDULE_EXACT_ALARM` is now limited to Android 12–12L (`maxSdkVersion=32`) and `USE_EXACT_ALARM` covers Android 13+. Dropping `USE_EXACT_ALARM` outright would have made bedtime auto-start inexact on Android 14+, where `SCHEDULE_EXACT_ALARM` is denied by default.
- DONE — Wi-Fi lock: `WifiLock` has no timeout API, so a watchdog checks every 15 minutes and releases the lock if no bedtime session is active. Normal stop/destroy still release it.
- DONE — README: removed the local Windows project path.
- STILL NEEDS WORK — Left alone on purpose (need Andrew's device testing): the JDK path in `gradle.properties`, Plex cleartext/redirect token handling, and release signing.
- STILL NEEDS WORK — Parent gate not yet tried on Ava's phone (hold + math dialog, keyboard, rotation).
- STILL NEEDS WORK — Older audit items not in this pass: dependency updates / release lint, duplicated settings mapping.

## 2026-12-31 follow-up pass

Docs only: complete list of what is still open. No code changed.

### Still open (complete list as of this pass)

- **Not released or installed.** No version bump or new APK since 0.6.21. These changes reach Ava's phone only with the next signed build, copied to Drive with `publish-apk-to-drive.ps1`.
- **Signing.** The only build made for this pass was a debug-signed APK, which must not be published. Publishing needs Andrew's own private release keystore and the publisher script described in `SIGNING.md`. The repo is configured to use that release key and to fail a release build without it; this pass did not build or verify a release APK. Keep the offline backup of that keystore, because without it the installed app can't be updated.
- **Plex token over unencrypted connections.** The Plex token can still cross the internet unencrypted over `http://*.plex.direct`, and ExoPlayer follows cross-protocol redirects with the token header (`player/PlaylistPlayer.kt`). Left unchanged pending Andrew's device testing. Fix: require HTTPS for plex.direct, prefer HTTPS connections, and disable cross-protocol redirects or strip the token on redirect.
- **JDK path.** `gradle.properties` still sets a machine-specific Windows JDK path, which breaks builds on other machines unless overridden. Move it to the user-level Gradle properties. Also referred to in `publish-apk-to-drive.ps1`.
- **Linux wrapper.** There is no committed `gradlew` script for macOS/Linux, only `gradlew.bat`; this pass built with the system Gradle.
- **Phone checks.** Try the parent gate on Ava's phone (3-second hold, addition question, keyboard, screen rotation), confirm bedtime still auto-starts on schedule, and run one full night to confirm playback recovery and the Wi-Fi lock.
- **Parent gate strength.** The gate is a hold plus a single-digit addition question, meant for a young child. A child who can do simple addition could get through it. There is no PIN option.
- **Accessibility.** The settings gear no longer opens through a screen reader's normal activate action, because it only responds to holding it. A visually impaired parent would have trouble opening Settings.
- **Wi-Fi lock.** Android gives Wi-Fi locks no timeout, so while a bedtime session is active the lock is still held for the whole night (as intended). The new watchdog only releases it if the session is no longer active. The lock uses `WIFI_MODE_FULL_HIGH_PERF`, which Android deprecates.
- **Tests.** The recovery-counter reset, the parent gate and the Wi-Fi watchdog have no dedicated automated tests; the added test covers only the alarm permissions.
- **Dependencies and lint.** AGP, Kotlin, Compose and Media3 are behind. Release lint is still disabled. Debug lint reports existing errors (a manifest entry that removes the ProfileInstallReceiver, and Media3 opt-in API warnings).
- **Duplicated settings mapping.** `data/SettingsRepository.kt` still builds `BedtimeSettings` in more than one place, so a new setting added in only one place may not be saved.
- **UI review items** from 2026-12-30: the Settings screen is one long file and could be grouped into sections; text contrast on the lightest themes at night should be checked.
- **Git history.** Older commits of this public repo still contain the local Windows path that was removed from `README.md`. History was not rewritten.

## Repo layout

`master` is the default branch and the single source of truth. The duplicate `main` branch no longer exists on the remote.

## 2026-12-31 branch cleanup addendum

- Removed from GitHub on 2026-12-31: `fix/2026-12-31-followup`, `fix/2026-12-31-safe-pass` and `main`.
- `master` is the default branch and is now the single source of truth.

## New build needed (2026-12-31)

- STILL NEEDS WORK — The 2026-12-31 safe-fix/second-pass changes are on the default branch only; nothing was installed or released. A new build/install (or update from the default branch, for non-packaged apps) is needed before these fixes take effect on Andrew's devices. Verify on-device after installing.
