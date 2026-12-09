# filex for Android and iOS: plan

*Written 2026-12-09. Dates are Istanbul time (TSİ, UTC+3). Facts about stores
and prices carry a source number; the list is at the bottom. What could not be
verified says so.*

The app answers [Discussion #119](https://github.com/BRF-Tech/filex/discussions/119),
the most-voted idea: filex on a phone, built on the same interface as the web
and desktop apps, for what a browser tab cannot do there - back up the camera
roll in the background, share to filex from any app, show filex in the phone's
Files app, keep uploads going in the background, unlock with fingerprint or
face.

Contents:

1. [Decision](#1-decision)
2. [What the PoC proves](#2-what-the-poc-proves)
3. [Architecture](#3-architecture)
4. [Phases and dates](#4-phases-and-dates)
5. [Google Play](#5-google-play)
6. [Apple App Store](#6-apple-app-store)
7. [iOS build environment](#7-ios-build-environment)
8. [Outside Google Play](#8-outside-google-play)
9. [Versions and the filex release process](#9-versions-and-the-filex-release-process)
10. [Updates and rollback](#10-updates-and-rollback)
11. [Decisions for the owner](#11-decisions-for-the-owner)
12. [Human steps](#12-human-steps)
13. [Costs](#13-costs)
14. [Sources](#14-sources)

---

## 1. Decision

**Capacitor 9**, the explorer bundled unchanged, the native work as local
plugins and app extensions in the committed `android/` and `ios/` projects.
The comparison with Tauri 2, React Native / Expo, Flutter, Kotlin / Compose
Multiplatform, .NET MAUI, NativeScript and the rest is in
[FRAMEWORK.md](FRAMEWORK.md). In one line each:

- **Tauri 2**: runs the explorer too, but no mobile push / share / background
  plugins and a regenerated `gen/` directory where our extensions would live.
- **React Native / Expo, Flutter, KMP, NativeScript-Vue, Lynx**: the interface
  written a second time.
- **.NET MAUI**: can host the explorer, every native piece in C# bindings, one
  more language for nothing in return.
- **Hotwire Native, Ionic Portals, TWA / PWABuilder**: wrong shape, no longer
  sold, or Android-only.

## 2. What the PoC proves

Measured on 2026-12-09 between 06:41 and 07:01 TSİ against a throwaway filex
0.66.0 on our Linux build machine, in an Android 16 (API 36, Google Play, x86_64) emulator,
the server reached over `adb reverse` as `http://localhost:5212`. Screenshots
are not in this repository; the report that came with this plan lists where
they are.

| What | Result |
|---|---|
| Build | `assembleDebug` (JDK 21, AGP 9.4.1, Gradle 9.8.2) in 1 min 27 s cold, 10 s warm. Debug APK **9.25 MB** (9,254,579 bytes, not minified: `classes.dex` alone is 9.6 MB uncompressed); `sh.brf.filex`, compile/target SDK 37, one permission (`INTERNET`). |
| Connect screen | ✅ |
| Browser sign-in | ✅ A Custom Tab opened the server's own `/admin/login` (on a fresh device Chrome first shows its "Use without an account" screen, once). After signing in the page went to `filex://auth` **by itself**, Android handed the link to the app, the app exchanged the code: login → complete → exchange in 1.4 s. With the browser still signed in, the second pairing took 0.65 s with no tap at all. |
| `http://localhost` from the `https://localhost` WebView | ✅ Loopback counts as a secure origin, so no `allowMixedContent`; CORS preflights pass (filex answers `*`). |
| Token at rest | ✅ SharedPreferences holds only `iv:ciphertext` (Keystore AES-GCM); after a force-stop the app reopened straight into the files with it. |
| Browse | ✅ after a fix. ⚠ The first run showed an empty folder: given no `storages`, the explorer opens an adapter called `brf`, which the server answers with 404. The web app and the desktop app both list the storages first and hand them to the explorer; the shell now does the same (§3, shared code point 1). |
| Upload from the phone | ✅ Explorer → ⋮ → Upload opened the system file picker (Capacitor's WebView file chooser); the photo arrived byte for byte (109,888 bytes). |
| Share to filex | ✅ The system share sheet lists **filex - Upload to filex**; choosing it opened the app with "1 file to upload", and **Upload here** put the file into the open folder through the explorer's own upload. Byte for byte (280,419 bytes); the app's share cache was empty afterwards. |
| The server's own explorer | ✅ Advanced → "Load the file view from the server" imported `/embed/filex.js` and its chunks across origins (filex sends `Access-Control-Allow-Origin: *`). |
| Token name and leftovers | ⚠ Every pairing is named `filex desktop - Linux armv81` (what Chrome on Android reports, even on an x86_64 emulator). Reinstalling or clearing the app left the earlier tokens alive on the server: three after this run (§3, shared code point 4). |
| iOS | Project generated on Linux (Capacitor 9, Swift Package Manager, iOS 16) and the Swift written; **nothing compiled** - that needs macOS (§7). |

Not measured yet: a real phone, iOS, large files, leaving the app during an
upload, the app being killed while the browser is open (the pending attempt
is kept for 10 minutes for that case), the Turkish strings, dark mode, a
server older than 0.66.

Emulator note for the build machine: a 4 GB container limit OOM-killed the emulator with
2.5 GB of guest memory (software rendering adds about 1.5 GB); 2 GB of guest
memory in a 5 GB container worked.

## 3. Architecture

### One interface

The app is a shell around `<filex-explorer>`, the web component the web app,
the desktop app and every embed run (`@brftech/filex` on npm).
`scripts/copy-explorer.mjs` copies the published package into
`public/explorer/` **byte for byte**, as the desktop's `sync-web.mjs` does; it
is not re-bundled (re-bundling would make it a different artifact, and Rollup
trips over the package's optional `monaco-editor` import). The shell's own
screens are the ones the explorer does not have: the server address, the
sign-in wait, "signed out", the share bar.

filex's rule - no behaviour that only one surface has - holds here: anything
that is not truly platform-specific goes into filex's shared packages, not
into this repository. What is platform-specific:

| | Android | iOS |
|---|---|---|
| Share to filex | `ACTION_SEND` / `SEND_MULTIPLE` intent filter (**in the PoC**) | Share Extension target + App Group |
| Token store | Android Keystore AES-GCM (**in the PoC**) | Keychain, this device only (**written, not compiled**) |
| Sign-in browser | Custom Tabs via `@capacitor/browser` (**in the PoC**) | `ASWebAuthenticationSession` (small local plugin; `@capacitor/browser` is SFSafariViewController) |
| Files app | `DocumentsProvider` (SAF) | File Provider extension (`NSFileProviderReplicatedExtension`, iOS 16+) |
| Camera-roll backup | periodic WorkManager work over MediaStore | PhotoKit background upload extension (iOS 26.1+), `BGContinuedProcessingTask` for "Back up now" |
| Uploads in the background | user-initiated data transfer job (API 34+) | background `URLSession` |
| Unlock | BiometricPrompt gating the Keystore key | Face ID / Touch ID gating the Keychain item |
| Push | UnifiedPush (no Firebase) | APNs through a relay (see below) |
| Downloads, "open in" | `DownloadManager`, `ACTION_VIEW` | share sheet / `UIDocumentInteractionController` |

### Which explorer the app runs

The app ships the explorer of the filex release it was built with. A
self-hosted server may be older or newer, and the explorer reads what a server
can do from `/api/files/capabilities` ("`@brftech/filex` 0.55 needs a filex
0.55 server": against an older server some actions are simply not offered).
Store review means the app always lags filex's daily release train by days or
weeks.

Two ways, both kept measurable in the PoC (Connect → Advanced):

- **Bundled (default, recommended).** What the store reviewed is what runs;
  it works offline; App Review guideline 2.5.2 asks bundles to be
  self-contained. The cost: a server far ahead of the app offers features the
  app's explorer does not draw yet, and a server behind it misses some. The
  app states a minimum server version and says so on connect when a server is
  below it.
- **The server's own explorer** (`<server>/embed/filex.js`, which every full
  filex image serves). Always the server's version. Kept as an experiment:
  it is code fetched at run time (2.5.2 / 4.7 risk), and it breaks offline
  and on servers that serve no UI.

### Signing in

Exactly the desktop app's flow, unchanged on the server
([docs/DESKTOP.md → Signing in](https://github.com/BRF-Tech/filex/blob/main/docs/DESKTOP.md#signing-in)):
PKCE with the verifier kept in the app, the server's own login page in the
system browser (so OIDC, passkeys and MFA work), the code back over
`filex://auth`, or typed by hand from the page when the link does not come
back. The token is a personal `user` token with the desktop's scopes.

### Push without Firebase

- **Android: UnifiedPush.** The phone's distributor (ntfy, NextPush, …) gives
  the app an endpoint (`org.unifiedpush.android:connector`, 3.3.6 on
  2026-11-19 [F33]). Recent UnifiedPush versions take Web Push (RFC 8291)
  encrypted messages, which filex already sends for browsers
  ([NOTIFICATIONS.md → Web Push](https://github.com/BRF-Tech/filex/blob/main/docs/NOTIFICATIONS.md#web-push));
  if that holds (to confirm in phase 3), the server side is mostly a new
  subscription kind. One APK for Google Play and F-Droid.
- **iOS: APNs needs the app publisher's key.** A self-hosted server cannot
  hold BRF Tech's APNs key, so iOS push means a small relay run by BRF Tech
  (the server sends an opaque, encrypted payload to the relay, the relay to
  APNs), as Nextcloud and Home Assistant do. Until that exists, iOS shows
  notifications only while the app runs. A decision (§11).

### Shared code to move into filex

The PoC copies or works around these; each belongs in filex itself so the
desktop app and the phone app share one implementation:

1. **Mounting the explorer for an account.** Given no `storages`, the
   explorer opens an adapter called `brf` and a server without one answers
   404 (measured, §2). The web app (`web/src/views/Explore.vue`), the desktop
   app (`desktop/ui/app.html` → `mountExplorer`) and now this shell each
   list the storages (`GET /api/files/manager?action=index`) and pass
   `storages`, `multiStorageRoot` and `initialPath` themselves. The
   explorer should find them on its own when it is given none, so an
   embedder cannot get this wrong and three copies become one.
2. **`server-url.ts` and the sign-in client** (PKCE, deep-link parsing, the
   exchange, the waiting-screen state) into a shared package both apps
   import. The PoC's `src/server-url.ts` and `src/signin.ts` are ports of
   `desktop/src/server-url.ts`, `browser-auth.ts` and `signin-flow.ts`.
3. **`uploadFiles(files, path?)` on the explorer's exposed API**
   (`FileExplorer.vue` `defineExpose`). The PoC hands shared files to the
   explorer as a synthetic drop; a planned "Send to filex" in the desktop
   app needs the same entry.
4. **The token's name and life.** The SPA labels every pairing
   `filex desktop - <navigator.platform>` (`web/src/lib/desktopHandoff.ts`),
   so a phone shows up as "filex desktop - Linux armv81" in the API keys
   list. The browser half should take the client's own name (a `client`
   parameter on the same deep-link pairing) so a phone can be told apart
   from a computer. And "Sign out" in the app must revoke its token on the
   server, not only forget it: a reinstall left three live tokens in the
   PoC run.
5. **A resumable-upload door the iOS backup extension can speak.** PhotoKit's
   background upload extension uses the IETF resumable-upload draft
   (`OPTIONS` with `Upload-Limit`, a `104` response) [F15]; filex's staged
   protocol (`/api/files/upload/*`) is close in spirit but not that wire
   format.
6. **Push subscriptions for UnifiedPush endpoints**, and the APNs relay if
   chosen.
7. **Office editor and print frames from an app origin.** The explorer frames
   filex's print page and the ONLYOFFICE editor; in the app the page's origin
   is `https://localhost` (Android) or `capacitor://localhost` (iOS), which
   `FILEX_FRAME_ANCESTORS` does not list. To be measured and, if needed,
   allowed by default for the app's two origins.

### The camera-roll backup, concretely

- A per-device folder chosen in the app (default
  `<home>/Camera/<device name>`), files named as the phone names them.
- The app keeps a local record of which photos (asset id + modification
  date) are uploaded; uploads use the staged protocol with `hash` and
  `expect=none`, so a retry never duplicates or overwrites.
- Android: periodic WorkManager work (unmetered network and charging by
  default, switchable), a notification while it runs. Not a `dataSync`
  foreground service: Play refuses those for fully automatic backup (§5).
- iOS: the PhotoKit background upload extension where available (iOS 26.1+,
  needs the server door in shared code point 5), `BGContinuedProcessingTask` for
  "Back up now", and the honest fallback Immich documents: backup is most
  reliable while the app is open.

## 4. Phases and dates

| Phase | What | Needs | Target (TSİ) |
|---|---|---|---|
| 0. PoC | This repository: shell, sign-in, browse, upload, Android share target, Keystore token, iOS project | - | **2026-12-09, done** |
| 1. Android internal test | Release signing + AAB, Play internal testing track, sign-in polish (Custom Tabs return, manual code), biometric lock, downloads / "open in", app icon and name, minimum server version check | Play Console organization account (D-U-N-S); filex: explorer finds its storages, token name and revocation, `uploadFiles` (§3, shared code points 1, 4, 3) | **2027-01-08** |
| 2. iOS TestFlight (internal) | Compile and fix the iOS half, ASWebAuthenticationSession, Share Extension + App Group, Keychain + Face ID, TestFlight internal testers | Apple Developer organization membership (D-U-N-S); a macOS build path (§7) | **2027-01-22** |
| 3. The native features | Android: WorkManager backup, DocumentsProvider, UnifiedPush. iOS: File Provider extension, backup (`BGContinuedProcessingTask`; PhotoKit extension once the server door exists), APNs (relay decision). filex: resumable-upload door, push subscriptions, shared sign-in package | Phase 1 and 2 accounts; filex releases carrying the server parts | **2027-02-12** |
| 4. Wider testing | Play closed testing; TestFlight external testing (Beta App Review); review demo server live; store listings, screenshots, privacy answers | Review server (§11); listing assets | **2027-02-26** |
| 5. Store release | Play production (staged rollout); App Store submission with review notes | Phase 4 green, no open crash | **2027-03-12** |
| 6. Outside Play | GitHub / GitLab release APKs for Obtainium; F-Droid if decided (§8) | The repository public | after phase 5 |

The dates assume the D-U-N-S number and both developer accounts are in hand by
**2026-12-31**. D-U-N-S alone can take up to 30 days [S2]; every week it is
late moves phases 1-5 by a week. The build machine runs no emulator
on 12-14 December; phase 1 work starts on 2026-12-15.

## 5. Google Play

**Account.** An **organization** developer account: US$25 once [S1]. It needs
a D-U-N-S number whose legal name and address match the Google payments
profile exactly, an organization website, an official phone number, a contact
e-mail on the organization's domain, and a developer e-mail and phone shown on
the store (both verified by one-time code) [S2]. An organization account is in
practice outside the "12 testers for 14 days" rule, which applies to personal
accounts created after 2023-11-13 [S3][S1].

**Tracks, in order** [S4]:

1. **Internal testing**: up to 100 testers, available within minutes, not
   necessarily subject to the full policy review. Every build of `main` can go
   here.
2. **Closed testing**: e-mail lists of up to 2,000 testers each or a Google
   Group; for the first wider test.
3. **Open testing** is skipped.
4. **Production**, as a staged rollout (§10).

**Target API.** Since 2026-08-31 new apps and updates must target Android 16
(API 36) [S5]. Capacitor 9 targets API 37: already above.

**Signing.** Play App Signing: Google holds the app signing key, we sign
uploads with an **upload key** [S6]. The upload key is generated once and
stored in the team's password vault (machine-only, with a second copy kept
offline); the CI job signs with it. A lost upload key can be reset from Play
Console ("Request upload key reset", admin only) [S6]. The release keystore is
never in this repository (`.gitignore` already refuses `*.jks`, `*.keystore`,
`keystore.properties`).

**Data safety form** (required even when nothing is collected [S7]).
"Collect" means sending data off the device; data a person sends to their own
storage that the developer never reaches is the closest exception the help
page names [S7]. A self-hosted server is not named there (unverified). Two
comparable apps answer differently: Nextcloud "No data collected", Immich
"Photos and videos collected (optional), for app functionality, encrypted in
transit" [S8]. Recommendation: Immich's conservative answer; a decision (§11).

**Photo and video permissions.** `READ_MEDIA_IMAGES` / `READ_MEDIA_VIDEO` are
allowed only to apps whose core function needs broad photo access, with a
Play Console declaration (enforced since 2025-05-28) [S9]. Backup apps are not
named among the examples (unverified whether they qualify); the declaration
has to argue that ongoing automatic backup cannot work through the system
photo picker. `MANAGE_EXTERNAL_STORAGE` is **not** needed [S10].

**Foreground services.** Every declared type needs a description and a video;
for `dataSync` the video "cannot show fully automatic or background backup or
recovery" [S11], and on Android 15+ `dataSync` runs 6 hours per 24 [S12].
Hence WorkManager for automatic backup and a user-initiated data transfer job
for uploads a person starts [S13]; the `dataSync` type is not declared.

**App access for review.** A demo server URL, user and password in the
sign-in instructions, in English, always reachable and not expiring [S14].
The demo account must be able to upload (filex's public demo is read-only).

**Account deletion.** Required when a person can create an account in the app
or is sent to a sign-up flow [S15]. filex's own login page shows sign-up only
when the server's administrator opens registration; to be safe the app links
to the server's account deletion and the listing explains that accounts belong
to the person's own server.

**Developer verification (2026-2027).** Installs from outside Play on
certified Android devices will require the app to be registered to a verified
developer: Brazil, Indonesia, Singapore and Thailand since 2026-09-30, all
countries during 2027 [S16]. Play-distributed apps are registered
automatically. See §8 for what it means for F-Droid.

## 6. Apple App Store

**Account.** Apple Developer Program, **organization**: US$99 a year, charged
in local currency at enrollment [S20][S21] (a Turkish card was charged
1,029 TRY on 2026-08-13 per a forum post [S23]; several threads report
Turkish cards declined). Requirements: a legal entity (trade names and
branches are not accepted), a D-U-N-S number, a person with authority to bind
the company, a work e-mail and a public website on the company's domain, and
an Apple Account with two-factor authentication in the person's legal name
[S20]. ⚠ A sole proprietorship enrolls as an **individual**, and the store
then shows the person's name as the seller.

**TestFlight** [S24][S25]:

1. **Internal**: up to 100 team members, no review. Every build of `main`.
2. **External**: up to 10,000 testers or a public link; the first build goes
   through Beta App Review. Builds expire after 90 days.

**Review guidelines that apply** [S26]:

- **2.1**: demo account information "and turn on your back-end service" when
  the app has a login; the demo account must not expire [S28]. Same review
  server as Play.
- **4.2 / 4.2.2**: minimum functionality. The answer is the native feature set
  (FRAMEWORK.md → "Guideline 4.2 and WebView apps"); **the first App Store
  submission waits for phase 3**.
- **2.5.4**: background modes only for their intended purpose. Backup uses
  PhotoKit's background upload extension and `BGContinuedProcessingTask`, not
  a background mode used as a timer.
- **5.1.1(v)**: account deletion in the app when it supports account
  creation, including sign-up through a browser [S27]: as for Play.

**Privacy labels.** "Collect" = data sent off the device in a way the
developer or partners can access [S29]. Nextcloud and Immich both show "Data
Not Collected" [S30], which is defensible for filex: BRF Tech never reaches
the person's server. A decision (§11).

**Privacy manifest** (`PrivacyInfo.xcprivacy`, required since 2024-05-01 for
"required reason" APIs [S31]): declare UserDefaults (`CA92.1`, used by
Capacitor's preferences) and the file timestamp and disk space reasons the
backup and the File Provider touch (exact codes to be checked against Apple's
list) [S32].

**Export compliance** [S33][S34]. filex's interface encrypts in JavaScript
(end-to-end folders: AES / AES-SIV), an industry-standard algorithm not
provided by the OS. Apple's table puts that in the middle row: no CCATS, but a
**French encryption declaration** if the app is offered in France. US annual
self-classification reports for mass-market items were dropped in 2021 [S35]
(whether filex's code counts as mass market or as published open source is a
legal reading to confirm). So: `ITSAppUsesNonExemptEncryption = true` with the
documentation uploaded, and either the French declaration or no French
storefront. A decision (§11). The PoC's `Info.plist` deliberately does not set
the key yet.

**Toolchain.** Since 2026-04-28 uploads need Xcode 26 / the iOS 26 SDK; from
April 2027 the iOS 27 SDK [S36][S37]. Capacitor 9 already builds with Xcode 27.

**Age rating.** The 2025-2026 questionnaire (13+ / 16+ / 18+) is answered on
the first submission [S38]; a file manager with no user-to-user content rates
4+ unless sharing links count as user-generated content (to answer honestly at
submission).

## 7. iOS build environment

iOS apps are built, signed and uploaded only on macOS with Xcode. What can be
done without it, and was done here: `npx cap add ios` (Capacitor 9 with Swift
Package Manager) generates the Xcode project on Linux; the Swift code is
written; nothing is compiled, signed, run in a simulator or uploaded. The
extension targets (Share, File Provider, Photos upload) are added in Xcode's
target editor, which also needs a Mac.

| Option | Price | Fits for |
|---|---|---|
| GitHub Actions `macos-26`, public repository | free on standard runners [S41][S43] | **CI builds, TestFlight uploads** once the repository is public. Private: $0.062/min [S40] - and our rule is no CI on private repositories at all. |
| Xcode Cloud | 25 compute hours a month with the membership; 100 h $49.99/month [S44] | CI alternative tied to Apple; no Linux steps. |
| Codemagic | personal accounts 500 free M2 minutes a month; M2 $0.095/min [S45] | CI while the repository is still private (a personal account, not the team plan). |
| Expo EAS | free 15 iOS builds a month; $19 Starter [S46] | not designed for Capacitor (unverified, needs custom config). |
| Ionic Appflow | new sales ended February 2025 [S47] | not an option. |
| Scaleway Mac mini M4 | €0.22/hour, 24-hour minimum (about €5.3 a day), €149/month, before VAT [S49] | **interactive work**: adding the extension targets, debugging on the simulator and a device. |
| AWS EC2 `mac-m4.metal` | $1.23/hour, 24-hour minimum [S50] | expensive for this. |
| MacStadium M4.S | $149/month [S51] | as Scaleway, pricier. |
| Mac mini (M6, the base model since 2026-08-25) | $899 US; 62,499 TL in Türkiye [S52][S53] | owning it pays off after about 10-12 months of the cloud monthly rate. |

**Recommendation.**

1. **Phase 2 interactive work on a rented Mac**: Scaleway Mac mini M4 by the
   day for the first sessions (create the extension targets, fix the first
   compile, set up signing), monthly only if iOS work turns continuous.
   Access the same way as the build machine (SSH + VNC), credentials in the vault.
2. **Builds on GitHub Actions `macos-26`** once the repository is public:
   free, and fastlane uploads to TestFlight headless with an App Store Connect
   API key (key id, issuer id, `.p8` in the vault and as an Actions secret)
   [S54]. Until it is public: Codemagic's personal free minutes, or the rented
   Mac.
3. **Buy a Mac mini** only if iOS work stays continuous after the store
   release: 62,499 TL against about €149 a month.

## 8. Outside Google Play

The 2026-09-12 decision: phones without Google Play get the app too. One APK
without Firebase serves every channel.

- **GitHub / GitLab release APKs + Obtainium.** No inclusion process: people
  add the releases URL to Obtainium, which polls it [S58]. The APK must be
  signed with one key every time (the upload key's sibling, a separate
  "direct" key in the vault). From 2027 a certified device will want the
  package registered to a verified developer [S16]; registering the package
  and its certificate in the Android Developer Console keeps it installable.
- **F-Droid**: builds from source with a fully free toolchain, no Firebase or
  Google Play Services [S55]; the app has none (the PoC already removed the
  template's `google-services` plugin). Signs with its own key unless the
  build is reproducible. ⚠ F-Droid advises developers against the developer
  verification program [S18]; an F-Droid-signed build is registered only by
  adding F-Droid's certificate fingerprint [S17]. Whether F-Droid's build
  servers fetch npm packages for the web part is unverified.
- **IzzyOnDroid**: takes APKs from upstream releases, about 30 MB per APK, no
  trackers [S56]. ⚠ **Its policy rejects apps "fully or in part created by
  generative AI tools"** and asks the code to be free of it [S56]; this app's
  code is written with an AI agent. Not applicable unless that changes.
- **Accrescent**: developer-signed split APKs, follows Play's target SDK
  rules, manual review for camera or storage permissions; onboarding appears
  to be by allowlist (unverified) [S57].

## 9. Versions and the filex release process

- **The app has its own version**, `0.x` until the first store release, then
  `1.x`. filex ships a minor every morning
  ([CONTRIBUTING.md → Release process](https://github.com/BRF-Tech/filex/blob/main/docs/CONTRIBUTING.md#release-process));
  each store release is reviewed, and an app update every day would be noise
  for people and reviewers alike. The release notes name the explorer inside
  ("filex explorer 0.66.0").
- **`@brftech/filex` is pinned exactly** (`"0.66.0"`). Moving it is a commit
  of its own (`chore(explorer): 0.66.0 -> 0.67.0`), the same pattern the
  vendored embeds already follow elsewhere.
- **When the explorer moves**: on a filex minor that changes something a phone
  shows, not every day. filex's release step "every release updates every
  packaged deployment target" gains one line: the mobile bump is *considered*,
  and done when the change is visible on a phone.
- **Android `versionCode`** = a monotonic number derived from the app version
  (e.g. `1.4.2` → `10402`, plus a build counter if needed); iOS
  `CFBundleVersion` the same number.
- **Minimum server version**: the app reads `release` from
  `/api/files/capabilities` and says so plainly below its floor. The floor
  moves only with filex's compatibility window
  (`backend/internal/compat/windows.json`: 6 minors or 12 months, whichever
  is longer), so a store app keeps working with servers that update slowly.
- **Gates** for an app release: typecheck + build, Android lint and unit
  tests, an emulator smoke run (sign in, list, upload, share) on the build machine under
  the heavy-work lock, the iOS build on macOS CI, and the screenshot check the
  filex release process already demands (English store screenshots, looked
  at before they are uploaded).

## 10. Updates and rollback

- **Neither store can roll a version back.** Play needs a higher
  `versionCode` and App Store a new build: rollback means building the last
  good commit with the next number ("roll forward").
- **Play**: internal → closed → production as a **staged rollout** (10 %,
  then 50 %, then 100 % over a few days), halted from Play Console if crash
  rates rise.
- **App Store**: **phased release** over 7 days, pausable; expedited review
  for a fix that cannot wait.
- **Over-the-air web bundle updates** (Capgo-style live updates) are possible
  with Capacitor and allowed by Apple for interpreted code that does not
  change the app's purpose, but they are **not** planned: every explorer
  version the app runs is one a store reviewed, and it keeps the release story
  simple.
- **Server-side safety**: features follow what `/api/files/capabilities`
  says, never a version number guessed by the app, so a server ahead of or
  behind the app degrades rather than breaks.
- **Crash reports**: filex's GlitchTip is self-hosted and
  could take the app's reports, but any reporting is **off by default** and
  declared in the privacy answers if enabled.

## 11. Decisions for the owner

1. **Framework**: Capacitor 9 (recommended) - confirm.
2. **App id**: `sh.brf.filex` (Android package and iOS bundle id; permanent
   once a store has it). The desktop is `sh.brf.filex.desktop`.
3. **Publisher**: which legal entity appears as the seller, and whether it
   already has a D-U-N-S number. Known: the company is BRF TEKNOLOJİ LİMİTED
   ŞİRKETİ, a limited company and so a legal entity: it can enroll at Apple
   as an **organization**, and the stores show the company as the seller.
4. **Store name**: "filex" (availability to be checked at listing time), or
   "filex - files on your server".
5. **iOS build path**: rented Mac by the day + GitHub Actions once public
   (recommended), or buy a Mac mini now.
6. **iOS push**: run a small APNs relay at BRF Tech, or ship iOS without push
   in 1.0.
7. **Which explorer**: bundled (recommended) or the server's own.
8. **Camera-roll backup in 1.0**: yes on Android (needs the Play photo
   permission declaration) and on iOS 26.1+ (needs the server's
   resumable-upload door), or 1.1.
9. **Privacy answers**: Play "collected for app functionality" (Immich) or
   "no data collected" (Nextcloud); Apple "Data Not Collected".
10. **Encryption**: file the French declaration, or leave France out of the App
    Store storefronts.
11. **Review demo server**: a permanent writable instance (e.g.
    `review.filex.sh`) with an account reset every night.
12. **Distribution outside Play**: Obtainium-ready release APKs (recommended);
    F-Droid yes / no; whether to register the direct APK under Android
    developer verification.
13. **Repository**: `BRF-Tech/filex-mobile` on GitHub (public), GitLab mirror
    like filex, MIT.

## 12. Human steps

None of these can be done by an agent.

1. Check whether the legal entity has a D-U-N-S number, and request one if
   not. Both are free:
   - **Apple's D-U-N-S lookup tool** [S22][S60]: sign in with an Apple
     Account, enter the legal name exactly as registered (BRF TEKNOLOJİ
     LİMİTED ŞİRKETİ) and the Bursa head-office address. A number already on
     file shows at once; if there is none, the same page sends a free request
     to D&B (Apple: about 5 business days; Google and D&B: up to 30 days
     [S2]).
   - In Turkey D&B's only authorised D-U-N-S provider is **CRIF Türkiye**
     (it bought Dun & Bradstreet Turkey) [S61][S62]: request form on its
     site or e-mail `dunstalep@crif.com`. The form is a pre-application; the
     process starts when the company documents arrive (tax plate, trade
     registry gazette or chamber certificate), and the delivery date comes by
     e-mail. Standard processing is free; a faster route is paid (price for
     Turkey not confirmed, ask CRIF) [S59].
   - Order: Apple's tool first; if nothing has come in about 5 business
     days, ask CRIF about that request instead of filing a second one. Do
     not pay third-party "D-U-N-S services" [S2].
   - The same number serves Google Play. The legal name and address on the
     Google payments profile must match D&B's record exactly; a mismatch
     gives 28 days to fix before the account and apps are removed [S2].
   - The free route at its slowest (30 business days from 10 December) ends
     around 21 January and moves phase 1 by about two weeks.
2. Open the **Google Play Console organization account** (US$25) and pass its
   verification; create the app `sh.brf.filex`.
3. Enroll in the **Apple Developer Program as an organization** (US$99/year);
   accept the agreements; create the app record and an **App Store Connect API
   key** for CI.
4. Pay for the macOS option chosen (Scaleway day rental or a Mac mini).
5. Put the secrets in the vault: Play upload keystore and its password, the
   direct-APK keystore, the App Store Connect `.p8`, the Play service account
   JSON for CI uploads.
6. Provide the store listing: privacy policy and support URLs, icon approval,
   descriptions (English first), screenshots looked at before upload.
7. Fill in the Play forms: Data safety, photo and video permissions
   declaration, content rating, target audience, app access (demo server);
   Apple: privacy labels, age rating, export compliance.
8. File the French encryption declaration, if chosen.
9. Make the repository public; only then turn GitHub Actions on for it.

## 13. Costs

| Item | Kind | Price | Source |
|---|---|---|---|
| Google Play developer account | once | US$25 | [S1] |
| Apple Developer Program | yearly | US$99 (1,029 TRY reported, Aug 2026) | [S20][S23] |
| D-U-N-S number | once | free (paid expedite available; in Turkey via CRIF Türkiye) | [S2][S22][S59][S61] |
| GitHub Actions macOS, public repository | - | free (standard runners) | [S41] |
| Codemagic, personal | monthly | 500 free M2 minutes; then $0.095/min | [S45] |
| Xcode Cloud | monthly | 25 h included; 100 h $49.99 | [S44] |
| Scaleway Mac mini M4 | per day / month | €0.22/h with a 24 h minimum (≈ €5.3/day), €149/month, before VAT | [S49] |
| Mac mini M6 (base) | once | US$899 / 62,499 TL | [S52][S53] |
| Review demo server | monthly | runs on existing BRF hardware: no new cost | - |

First year, recommended path: **US$25 + US$99 + a few Scaleway days
(≈ €5-30)**, the rest free.

## 14. Sources

Accessed 2026-12-09 unless a date is given. [F*n*] numbers point to
[FRAMEWORK.md → Sources](FRAMEWORK.md#sources).

- S1. https://support.google.com/googleplay/android-developer/answer/6112435
- S2. https://support.google.com/googleplay/android-developer/answer/13628312
- S3. https://support.google.com/googleplay/android-developer/answer/14151465
- S4. https://support.google.com/googleplay/android-developer/answer/9845334
- S5. https://support.google.com/googleplay/android-developer/answer/11926878
- S6. https://support.google.com/googleplay/android-developer/answer/9842756
- S7. https://support.google.com/googleplay/android-developer/answer/10787469
- S8. https://play.google.com/store/apps/datasafety?id=app.alextran.immich ; https://play.google.com/store/apps/datasafety?id=com.nextcloud.client
- S9. https://support.google.com/googleplay/android-developer/answer/14115180 (policy of Oct 2023, enforced 2025-05-28)
- S10. https://support.google.com/googleplay/android-developer/answer/10467955
- S11. https://support.google.com/googleplay/android-developer/answer/13392821
- S12. https://developer.android.com/develop/background-work/services/fgs/timeout
- S13. https://developer.android.com/about/versions/15/changes/datasync-migration
- S14. https://support.google.com/googleplay/android-developer/answer/15748846
- S15. https://support.google.com/googleplay/android-developer/answer/13327111
- S16. https://developer.android.com/developer-verification
- S17. https://developer.android.com/developer-verification/guides/open-source-app-registration
- S18. https://f-droid.org/en/2026/02/24/open-letter-opposing-developer-verification.html (2026-02-24)
- S19. https://accrescent.app/blog/posts/android-developer-verification/ (2025-11-25)
- S20. https://developer.apple.com/programs/enroll/
- S21. https://developer.apple.com/support/purchase-activation/
- S22. https://developer.apple.com/help/account/membership/D-U-N-S/
- S23. https://developer.apple.com/forums/thread/842153 (2026-08)
- S24. https://developer.apple.com/help/app-store-connect/test-a-beta-version/testflight-overview
- S25. https://developer.apple.com/testflight/
- S26. https://developer.apple.com/app-store/review/guidelines/
- S27. https://developer.apple.com/support/offering-account-deletion-in-your-app/
- S28. https://developer.apple.com/help/app-store-connect/reference/app-review-information
- S29. https://developer.apple.com/support/app-privacy-on-the-app-store
- S30. https://apps.apple.com/us/app/nextcloud/id1125420102 ; https://apps.apple.com/us/app/immich/id1613945652
- S31. https://developer.apple.com/news/?id=pvszzano (2024)
- S32. https://capacitorjs.com/docs/ios/privacy-manifest
- S33. https://developer.apple.com/help/app-store-connect/reference/app-information/export-compliance-documentation-for-encryption/
- S34. https://developer.apple.com/help/app-store-connect/manage-app-information/determine-and-upload-app-encryption-documentation
- S35. https://www.jonesday.com/en/insights/2021/04/commerce-reduces-requirements-relating-to-massmarket-encryption-items-and-publicly-available-software (2021-04) ; https://www.govinfo.gov/content/pkg/FR-2021-03-29/pdf/2021-05481.pdf
- S36. https://developer.apple.com/support/upcoming-requirements/
- S37. https://developer.apple.com/ios/submit/
- S38. https://developer.apple.com/support/upcoming-requirements/requirement-20260131a
- S40. https://docs.github.com/en/billing/reference/actions-runner-pricing
- S41. https://docs.github.com/en/billing/concepts/product-billing/github-actions
- S43. https://github.blog/changelog/2026-02-26-macos-26-is-now-generally-available-for-github-hosted-runners/ (2026-02-26)
- S44. https://developer.apple.com/xcode-cloud/
- S45. https://docs.codemagic.io/billing/pricing/
- S46. https://expo.dev/pricing ; https://docs.expo.dev/build/introduction/
- S47. https://ionic.io/blog/?p=6282 (2025-02-11)
- S49. https://www.scaleway.com/en/pricing/apple-silicon/ (prices read from search results; the page answered 403)
- S50. https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/ec2-mac-instances.html ; https://dev.classmethod.jp/en/articles/ec2-mac-m3ultra-metal-pricing-api/ (2026-07-14)
- S51. https://pricingsaas.com/companies/macstadium (unverified, third party)
- S52. https://www.apple.com/newsroom/2026/09/the-new-mac-mini-and-mac-studio-are-available-today/ (2026-08-25 / 2026-09)
- S53. https://www.teknoblog.com/apple-macbook-neo-mac-mini-studio-fiyat-artisi/ (2026-10-28)
- S54. https://docs.fastlane.tools/app-store-connect-api/
- S55. https://f-droid.org/en/docs/Inclusion_Policy/
- S56. https://izzyondroid.org/docs/general/AppInclusionPolicy/
- S57. https://accrescent.app/docs/guide/publish/requirements.html
- S58. https://github.com/ImranR98/Obtainium
- S59. https://www.dnb.com/duns/get-a-duns.html
- S60. https://developer.apple.com/support/D-U-N-S/
- S61. https://www.crif.com.tr/duns-numarasi/
- S62. https://www.crif.com/news-events/press/crif-acquires-dun-bradstreet-turkey-finar-and-kompass-turkey/
