# filex for Android and iOS: plan

*Written 2026-12-09; the owner's decisions taken the same day, the beta's on
2026-12-16 (§11). Dates
are Istanbul time (TSİ, UTC+3). Facts about stores and prices carry a source
number; the list is at the bottom. What could not be verified says so.*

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
11. [Decisions](#11-decisions)
12. [Human steps](#12-human-steps)
13. [Costs](#13-costs)
14. [Sources](#14-sources)

---

## 1. Decision

**Capacitor 9** (confirmed 2026-12-09), the backup explorer bundled unchanged, the
native work as local plugins and app extensions in the committed `android/`
and `ios/` projects. The comparison with Tauri 2, React Native / Expo,
Flutter, Kotlin / Compose Multiplatform, .NET MAUI, NativeScript and the rest
is in [FRAMEWORK.md](FRAMEWORK.md). In one line each:

- **Tauri 2**: runs the explorer too, but no mobile push / share / background
  plugins and a regenerated `gen/` directory where our extensions would live.
- **React Native / Expo, Flutter, KMP, NativeScript-Vue, Lynx**: the interface
  written a second time.
- **.NET MAUI**: can host the explorer, every native piece in C# bindings, one
  more language for nothing in return.
- **Hotwire Native, Ionic Portals, TWA / PWABuilder**: wrong shape, no longer
  sold, or Android-only.

Android comes first: it is built, tested on real phones and taken to a beta
before any iOS work starts (§4).

## 2. What the PoC proves

Measured on 2026-12-09 between 06:41 and 07:01 TSİ against a throwaway filex
0.66.0 on our Linux build machine, in an Android 16 (API 36, Google Play,
x86_64) emulator, the server reached over `adb reverse` as
`http://localhost:5212`. Screenshots are not in this repository; the report
that came with this plan lists where they are.

| What | Result |
|---|---|
| Build | `assembleDebug` (JDK 21, AGP 9.4.1, Gradle 9.8.2) in 1 min 27 s cold, 10 s warm. Debug APK **9.25 MB** (9,254,579 bytes, not minified: `classes.dex` alone is 9.6 MB uncompressed); `sh.brf.filex`, compile/target SDK 37, one permission (`INTERNET`). |
| Connect screen | ✅ |
| Browser sign-in | ✅ A Custom Tab opened the server's own `/admin/login` (on a fresh device Chrome first shows its "Use without an account" screen, once). After signing in the page went to `filex://auth` **by itself**, Android handed the link to the app, the app exchanged the code: login → complete → exchange in 1.4 s. With the browser still signed in, the second pairing took 0.65 s with no tap at all. |
| `http://localhost` from the `https://localhost` WebView | ✅ Loopback counts as a secure origin, so no `allowMixedContent`; CORS preflights pass (filex answers `*`). Since 2026-12-16 `allowMixedContent` is on for http servers elsewhere (§3 → Signing in). |
| Token at rest | ✅ SharedPreferences holds only `iv:ciphertext` (Keystore AES-GCM); after a force-stop the app reopened straight into the files with it. |
| Browse | ✅ after a fix. ⚠ The first run showed an empty folder: given no `storages`, the explorer opens an adapter called `brf`, which the server answers with 404. The web app and the desktop app both list the storages first and hand them to the explorer; the shell now does the same (§3, shared code point 1). |
| Upload from the phone | ✅ Explorer → ⋮ → Upload opened the system file picker (Capacitor's WebView file chooser); the photo arrived byte for byte (109,888 bytes). |
| Share to filex | ✅ The system share sheet lists **filex - Upload to filex**; choosing it opened the app with "1 file to upload", and **Upload here** put the file into the open folder through the explorer's own upload. Byte for byte (280,419 bytes); the app's share cache was empty afterwards. |
| The server's own explorer | ✅ Advanced → "Load the file view from the server" imported `/embed/filex.js` and its chunks across origins (filex sends `Access-Control-Allow-Origin: *`). |
| Token name and leftovers | ⚠ Every pairing is named `filex desktop - Linux armv81` (what Chrome on Android reports, even on an x86_64 emulator). Reinstalling or clearing the app left the earlier tokens alive on the server: three after this run (§3, shared code point 4). |
| iOS | Project generated on Linux (Capacitor 9, Swift Package Manager, iOS 16) and the Swift written; **nothing compiled** - that needs macOS (§7). |

Not measured by the PoC: a real phone, iOS, large files, leaving the app
during an upload, the app being killed while the browser is open (the pending
attempt is kept for 10 minutes for that case), the Turkish strings, dark mode,
a server older than 0.66. Since 2026-12-23 the emulator run of every push
measures all of them but the first two (README, "Checks, device tests and the
release gate"); the Turkish strings and dark mode are in its pictures, which
somebody has to look at.

Emulator note for the build machine: a 4 GB container limit OOM-killed the
emulator with 2.5 GB of guest memory (software rendering adds about 1.5 GB);
2 GB of guest memory in a 5 GB container worked.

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
| Share to filex | `ACTION_SEND` / `SEND_MULTIPLE` intent filter (**in the PoC**) | Share Extension target + App Group (`ios/App/Share`) |
| Token store | Android Keystore AES-GCM (**in the PoC**) | Keychain, this device only |
| Sign-in browser | Custom Tab opened from the app's own activity (`FilexNativePlugin.openAuth`; the PoC used `@capacitor/browser`, whose 9.0.2 starts its own activity before setting the listener that activity reads, and on an Android 16 emulator opened nothing) | `ASWebAuthenticationSession` (small local plugin; `@capacitor/browser` is SFSafariViewController) |
| Files app | `DocumentsProvider` (SAF) | File Provider extension (`NSFileProviderReplicatedExtension`, iOS 16+; `ios/App/Files`): one place in the Files app for each folder kept on the phone, and one for the account's whole server when the person turns it on. Android shows both under the account's one root |
| Camera-roll backup | WorkManager over MediaStore: when a photo is added, and every six hours | PhotoKit background upload extension (iOS 26.1+), `BGContinuedProcessingTask` for "Back up now" |
| Uploads in the background | user-initiated data transfer job (API 34+) | `BGContinuedProcessingTask` (iOS 26+); on an older iOS while the app runs, and what is left at its next start |
| Unlock | BiometricPrompt gating the Keystore key | Face ID / Touch ID gating the Keychain item |
| Push | UnifiedPush (no Firebase) | APNs through a relay run by BRF Tech, encrypted end to end (below) |
| Downloads, "open in" | `DownloadManager`, `ACTION_VIEW` | the system's save dialog, share sheet, `UIDocumentInteractionController` |

### Privacy rule

Decided 2026-12-09: **the app sends nothing to BRF Tech or to any third
party.** What it sends goes to the server the person signed in to, and
nowhere else:

- no analytics, no usage statistics;
- no crash reports to us (§10), no crash or error SDK;
- no Firebase, no Google Play Services, no advertising identifier.

The store answers follow from the rule and are only true while it holds:
Google Play "No data collected", App Store "Data Not Collected" (§5, §6).
A change that would send anything anywhere else changes those answers, so it
needs the owner's decision before it is written.

What is outside the app's reach and not collection by us: the system browser
showing the person's own server's sign-in page; the UnifiedPush distributor
the person installed (it carries Web Push messages encrypted end to end,
RFC 8291); and Apple's APNs on iOS, reached through the relay below, which
keeps nothing.

### Which explorer the app runs

**Live first (2026-12-14).** On Connect, the primary action probes the HTTPS
`<base>/drive/` document without credentials, redirects, referrer or cache.
The probe needs CORS, a 200 HTML response, the filex app root and an admin
assets script (512 KiB limit, 8 s). It is a compatibility hint, not a trust
signal. The shell never evaluates this document or imports remote JS. The old
PoC import above is retired. Native receives only the clean entry URL.

The user signs in directly on the site. No app token, account, cookies,
script handler, share inbox or native bridge is installed there. Android uses
a fresh AndroidX WebKit profile per visit (requires MULTI_PROFILE); removal
is requested on close, stale profile cleanup retried at next open. iOS uses
a fresh nonpersistent WKWebView. Top-level navigation stays on that HTTPS
origin. Site subresources are still controlled by the site; review privacy
and store eligibility separately. External IdP redirects, popups and some
file operations may require the backup. Closing is not server revocation.

Each new opening gets the current server UI without a mobile release. No
app-initiated reload on resume, polling or deployment: the shell cannot see
web transfers. Refresh and close require confirmation. Finish transfers
first; close and reopen for a new profile if a site worker caches an older UI.
The website itself controls its own update prompts. No OTA app replacement.

If unavailable, offer the packaged explorer, never silently pair. Saved
accounts, biometric unlock, offline copies and incoming shares are separate
backup features, offered on Connect next to the server interface as "Add the
account to this phone", not behind a disclosure.

**Saved account first on start (2026-12-16).** When the phone has a saved
account, the app opens the one used last on start, behind its lock when it
has one; a cancelled lock leaves the lock screen (Unlock, another account).
Connect, with the saved accounts listed at its top, is behind the file view's
menu (Switch or add account). Reason: the first round on a real phone, where
a person who had saved a locked account found Connect on every start and the
account folded away under the backup disclosure. Opening a saved account
never happens for the live site: it keeps no token. Pending browser pairing
still takes precedence on restart, and a live site that stopped unexpectedly
lands on Connect with its notice.

### Signing in (backup only)

Exactly the desktop app's flow, unchanged on the server
([docs/DESKTOP.md → Signing in](https://github.com/BRF-Tech/filex/blob/main/docs/DESKTOP.md#signing-in)):
PKCE with the verifier kept in the app, the server's own login page in the
system browser (so OIDC, passkeys and MFA work), the code back over
`filex://auth`, or typed by hand from the page when the link does not come
back. The token is a personal `user` token with the desktop's scopes.

### Connecting from a code

The browser, where the person is signed in already, shows
`filex://connect?server=...&ticket=...`; the app claims the ticket with a PKCE
challenge, shows the server, the account and a number, and gets its key once
the person chose that number out of three in the browser (`/api/auth/device/*`,
[docs/BACKEND.md](https://github.com/BRF-Tech/filex/blob/main/docs/BACKEND.md)).
What arrives becomes a key when the app confirms it, so an answer lost on the
way is asked for again and leaves nothing behind. The question's heading is the
address in the code; the name the server gives itself is shown as that, cleaned
and cut, because the server may be a stranger's. No request with the ticket or
the key follows a redirect.
The key is the one a browser sign-in gives. A server without the routes answers
404, and the app says to type the address.

The camera is the WebView's own (`getUserMedia`) and the code is read by jsQR
(Apache-2.0) in the page: one scanner for both platforms, no Google service, no
native library for F-Droid to look at. jsQR has had no release since 2021; it
is 1 file of plain JavaScript that decodes pixels, and `src/qr-scan.ts` is the
only place that knows it. Phones without a camera are not filtered out
(`uses-feature` is not required). `filex://connect` is also what the phone's
own camera app opens; since any page can carry such a link, the app asks before
it says a word to that server, and asks again with the account's name after.

One widening against the desktop's address rule (2026-12-16): plain http is
allowed. A bare address on this device or a private network (`localhost`,
`127.x`, `10.x`, `172.16-31.x`, `192.168.x`, `.local`) is tried over https and
then http; a bare public name never falls back to http, because on the open
internet a silent switch would hand the sign-in to anyone on the path; a typed
`http://` is used as typed, for any server. An http account is marked
"Connection not encrypted" wherever it is shown. On Android this needs
`cleartextTrafficPermitted="true"` in `network_security_config.xml` (the file
cannot list an address range) and Capacitor's `android.allowMixedContent`,
since the shell stays on `https://localhost` and its requests to an http server
would otherwise be blocked as mixed content; every request still goes only to
the account's own server. iOS allows arbitrary loads (`NSAllowsArbitraryLoads`)
for the same reason. Store review uses an https demo server.

### Push without Firebase

- **Android: UnifiedPush.** The phone's distributor (ntfy, NextPush, …) gives
  the app an endpoint (`org.unifiedpush.android:connector`, 3.3.6 on
  2026-11-19 [F33]). Recent UnifiedPush versions take Web Push (RFC 8291)
  encrypted messages, which filex already sends for browsers
  ([NOTIFICATIONS.md → Web Push](https://github.com/BRF-Tech/filex/blob/main/docs/NOTIFICATIONS.md#web-push)).
  Confirmed 2026-12-23 with the connector's own encryption: the server side is
  a new subscription kind (`unifiedpush`), which it says it has in
  `push_kinds` of `/api/files/capabilities`. The push names the server's
  notification, not a path; the app asks the server for the place when it is
  tapped. An account behind the app's lock shows only that something came.
  One APK for Google Play, GitHub Releases and F-Droid.
- **iOS: APNs through a relay, in 1.0 (decided).** APNs only takes pushes
  signed with the app publisher's key, and a self-hosted server cannot hold
  BRF Tech's key, so BRF Tech runs a small relay, as Nextcloud and Home
  Assistant do. How it keeps the privacy rule:
  1. The app gives its APNs device token and a public key **only to the
     person's own server**, never to the relay.
  2. That server encrypts each notification for that device and sends the
     token with the ciphertext to the relay; a Notification Service
     Extension on the phone decrypts it with the private key from the
     Keychain. The relay never sees the content and cannot read it.
  3. The relay forwards to APNs in real time and **keeps nothing**: no
     database, no request log with tokens or addresses (the token travels in
     the request body, never in the URL, and the relay's access log is off),
     rate limits in memory only. Apple: data "sent to your servers then
     immediately discarded after servicing the request" does not need to be
     disclosed [S63]. "Data Not Collected" stays true as long as the relay
     keeps nothing; logging tokens or addresses there would break it.
  4. What the relay sees while forwarding, and drops: the sending server's
     address, the device token, the size and time of the message. Anyone
     holding a device token could send noise; the extension shows only a
     generic "filex" line for what it cannot decrypt.

  Until the relay is up, iOS builds show notifications only while the app
  runs.

### Shared code to move into filex

The PoC copies or works around these; each belongs in filex itself so the
desktop app and the phone app share one implementation. Points 1-4, 8 and the
UnifiedPush half of 6 are wanted before phase 2, point 5 and the relay half
of 6 before phase 4; the filex release each lands in is decided in filex's
own weekly release rounds.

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
   PoC run. The app side is in (2026-12-16): it sends
   `client=filex Android - <maker> <model>`, and on sign-out calls
   `DELETE /api/auth/token` with the key when `/api/files/capabilities`
   answers `token_self_revoke: true` (filex 0.70 and later); on older servers
   it forgets the key here and says to remove it under API keys.
5. **A resumable-upload door the iOS backup extension can speak.** PhotoKit's
   background upload extension uses the IETF resumable-upload draft
   (`OPTIONS` with `Upload-Limit`, a `104` response) [F15]; filex's staged
   protocol (`/api/files/upload/*`) is close in spirit but not that wire
   format.
6. **Push subscriptions for UnifiedPush endpoints**, and for iOS devices
   through the relay (device token + the app's public key; the server
   encrypts, §3 "Push without Firebase").
7. **Office editor and print frames from an app origin.** The explorer frames
   filex's print page and the ONLYOFFICE editor; in the app the page's origin
   is `https://localhost` (Android) or `capacitor://localhost` (iOS), which
   `FILEX_FRAME_ANCESTORS` does not list. To be measured in phase 1 and, if
   needed, allowed by default for the app's two origins.
8. **Download and Back for a host that signs in with a key.** The explorer's
   Download of one file opens the server's download link in a new window
   (`window.open`): a browser signs that with its session cookie, a host with
   a bearer key cannot, and Android hands the link to the browser. The shell
   routes that link to a native save (`src/save.ts`), and gives the
   explorer's other saves the system's dialog behind `showSaveFilePicker`.
   Android's Back presses the explorer's own keys (Esc, Alt+↑) and reads the
   breadcrumb to see whether it moved. A download hook (or the explorer's
   own authenticated fetch-and-save for bearer hosts) and a navigation API
   (`canGoUp`, a path-change event) would replace both.
9. **Previews without a public CDN.** In the app since the explorer 0.74.1:
   - pdf.js's worker and the decoders of a 3D model (Draco, Basis, Lottie) come
     inside the package; the app no longer carries a worker of its own.
     `tests/explorer-addresses.test.mjs` stops on a CDN address in the package
     or on a part it names and does not bring, the `PDF` and `PREVIEWS` device
     tests on a request to one.
   - The explorer draws a PDF itself where the browser has no viewer, as in
     Android's WebView.
   - Still to take: 3D models. The explorer fetches a model with the host's key
     now, but the package leaves `@google/model-viewer` to its host, and the app
     does not carry it yet: it says a model cannot be shown and asks nobody.
   - Still to take: `fill` and the `theme-change` event (`{ mode, dark }`) in
     place of the shell's own height and theme handling, where they cover it.

### The camera-roll backup, concretely

In 1.0 on both platforms (decided).

- A per-device folder chosen in the app (default
  `<first storage>/Camera/<device name>`, no folders under it), files named as
  the phone names them; a name taken by another file gets a number.
- The app keeps a local record of which photos (asset id + modification
  date) are uploaded; uploads use the staged protocol with `hash` and
  `expect=none`, so a retry never duplicates or overwrites. When the record is
  lost (a new install), a photo already in the folder is recognised by its
  SHA-256, on servers whose listing has none by name and size.
- The backup has a key of its own from the server, confined to its folder and
  without the right to delete, so it runs while the account is locked.
- Android (written 2026-12-23): WorkManager, woken by a new photo and every six
  hours (unmetered network by default; only while charging and videos are the
  person's choice), a notification while it runs. Not a `dataSync`
  foreground service: Play refuses those for fully automatic backup (§5).
- iOS: the PhotoKit background upload extension where available (iOS 26.1+,
  needs the server door in shared code point 5), `BGContinuedProcessingTask`
  for "Back up now", and the honest fallback Immich documents: backup is most
  reliable while the app is open.
- The iOS backup has a key of its own that reaches the backup folder only and
  cannot delete. A file name the folder already has belongs to the same photo
  when the size (and the digest, where the server gives one) agrees; any other
  photo gets a number. An edited photo goes as the original and, beside it,
  `IMG_E1234`, as the phone names it; a Live Photo's film goes when videos do.

### The whole server in the Files app

- **Android** (`sync/ServerFiles.kt`, `sync/Edits.kt`): the provider lists the
  account's storages beside its kept folders, as they are browsed. A listing
  gives up after 14 seconds (the Files app ends a provider that keeps it
  waiting for 20) and says so in the list. A file is fetched whole when it is
  opened, since apps seek in it; 30 seconds without a byte end the fetch, a
  notification shows a long one, and closing the asking app cancels it. A save
  is written to the app's own storage first and sent when the writing app
  closes the file, by WorkManager, so it outlives the process and a dead
  connection. When the file changed on the server meanwhile, the kept folders'
  rule holds: this phone's version keeps the name, the server's is put beside
  it as "(server copy ...)". A kept folder met on the way is the kept one.
- **What counts as a save** (Android). Only a file its app closed itself takes
  the place of the one on the server. An app that stopped, reported an error or
  took the raw descriptor over (`detachFd`) may have left half a file: it goes
  beside the file as "(unfinished copy ...)", the file stays, and a
  notification says so. A descriptor that was taken over and then closed is
  most likely whole: there is one such copy of a file, and the next takes its
  place unless somebody changed it. What was cut off (an error, a process that
  ended) gets a copy of its own and replaces nothing. Opened with "w" and closed untouched,
  nothing was saved; "wt" empties the file. The phone's copy goes when the server is seen to have
  it; a large file (uploaded in stages) is listed before it is stored, so there
  the server must also have said that it is. When the server took a save and
  keeps listing something else, the save waits for the person instead of being
  uploaded under one more name. A save the server refuses (no right, no room, a folder of that name) waits for
  the person and holds up no other: **Offline files** lists it, to try again,
  save a copy elsewhere or delete; opening the app tries it again. One that has
  waited an hour is told of. Signing out asks first when any is left.
- **What an app was given** (Android). The account's root has an id of its own
  since the whole server is in it (`root:`). Leave to a tree that an app was
  given earlier names the old id (`account:`) and stays leave to the kept
  folders; so does leave given while the switch is off. Signing out takes back
  what was given, and the account gets another id the next time.
- **Keys.** No new key and no other way of keeping one: Android uses the
  account's key where it can be had without asking the person, which for an
  account behind the lock is only while it is open in the app. iOS runs its
  extension apart from the app, so it gets keys of the kind kept folders have
  (held to one storage each, in the same Keychain group).
- **The lock.** Android hides the account as it hides kept folders and deletes
  the fetched copies. A save that has not reached the server is the only copy,
  so it stays in the app's own storage meanwhile, not encrypted by the app. iOS has no way to hide a place for a while, so an account
  behind the lock is not offered there, and one that gets the lock loses it.

### What iOS does differently

- **A new place starts turned off.** iOS adds a File Provider place to the
  Files app switched off, and only the person can switch it on there. Until
  then nothing of the folder is fetched, so the app says it right after a
  folder is kept, and again on "Sync now", with a button that opens Files.
- **A place iOS lost.** After an update iOS drops the old extension only when
  it is next used, and with it a place added in that moment. An added place is
  therefore looked at again, and at each opening the app puts back the places
  it has written down and iOS does not have, three times at most in one run.
  A list iOS does not give counts as no answer, not as a lost place, and
  nothing is removed in order to be added. A place put back is turned off, as
  any new one: the app says so. Tests: `PlaceTests`, and `UpdateTests`, which
  install the app over a place that is turned on and has an unsent file.
- **Changes that are not on the server.** Taking a place away deletes them, so
  the app asks first: when a kept folder is removed, the server's place is
  turned off, the account is signed out, or its place goes because the account
  is behind the lock now. iOS's own list of pending changes stayed empty for a
  minute with an unsent file in the place (measured, iOS simulator, server out
  of reach), and after the server had everything it still named four files
  (measured too), so the files are asked one by one, and a complete look at
  them is the answer. The list counts only when a folder could not be read, a
  file did not say, or the time was up. Where neither can tell, the app says
  that, and asks all the same; it never counts as none. The price: a rename or
  a deletion that has not reached the server yet is not asked about.
  Signing out also cancels uploads that wait, on both platforms: the question
  says how many. On Android a folder is written down only once the server gave
  its key: it takes in folders kept inside it, and is never taken back.
- **Open: a deletion in the Files app.** The code behind it is tested against
  a live server, but the way through the Files app is not proven: in the
  simulator iOS once turned the place on by itself, showed it as "Syncing
  with filex Paused", and a deletion there never reached the extension; the
  file came back. The screen test records this step as an expected failure
  instead of requiring it. To be settled on a real iPhone or with a signed
  build before the first release.
- **Kept folders and the lock.** iOS cannot take a folder out of the Files app
  for a while without deleting its copies (`isHidden` and `disconnect` are
  macOS only). Keeping a folder of a locked account therefore says first that
  anyone who can unlock the phone can open it there; the lock covers the app.
- **"Kept" is as strong as iOS allows.** The "keep downloaded" policy is macOS
  only too. The app reads every file of the folder once, which downloads it,
  and does so again after a change; when the phone runs out of room iOS may
  still remove copies, and the next pass brings them back.
- **Deletions are not held.** Android's two-way sync holds a pass that would
  delete a lot. In the Files app each deletion is the person's own act on one
  item, and goes to the server's trash.
- **Notifications** need the person's permission only when they turn them on
  for an account. The Notification Service extension opens them with a key
  that never leaves the phone (P-256 in the Keychain, this device only).
- **The PhotoKit extension's `BackgroundUploadURLBase`.** Apple wants one fixed
  address in `Info.plist`, which a self-hosted app does not have. It is used to
  see whether there is a network, not as the destination: each upload names the
  person's own server. The value is `https://www.apple.com`, so that the check,
  too, reaches nobody but the phone's own maker.

## 4. Phases and dates

Two tracks. The **build track** needs no store account and has dates. The
**distribution track** waits for the store accounts, which wait for the
company's D-U-N-S number; that has no date we control, so the distribution
dates count from the day each account is ready. Android goes first; iOS
starts after the Android open beta, once this repository is public (§7).
Android 1.0 does not wait for iOS.

No builds or emulator runs on the build machine on 12-14 December; phase 1
starts on 2026-12-15.

**Decided 2026-12-16: an early beta with phase 1's content**, so that the
store work can start the day the D-U-N-S number arrives:

- about **2026-12-24**: `0.2.0-beta.1`, a release APK signed with the direct
  key (§5), to testers through a closed link;
- about **2027-01-13**: the **open beta** on GitHub Releases + Obtainium (§8).
  This repository is made public that day, after a gitleaks run over its
  whole history and a scan for internal names both come back clean;
- phase 2 (camera-roll backup, DocumentsProvider, UnifiedPush) arrives in
  later betas;
- the day the D-U-N-S number arrives: Play internal testing and the package's
  registration in the Android Developer Console, both at once.

### Build track

| Phase | What | Needs | Target (TSİ) |
|---|---|---|---|
| 0. PoC | This repository: shell, sign-in, browse, upload, Android share target, Keystore token, iOS project | - | **2026-12-09, done** |
| 1. Android release candidate | Release signing (upload key and direct key) with AAB and APK, R8; minimum server version check; sign-in polish (typed code, "signed out", browsers other than Chrome); sign-out revokes the token; biometric lock; downloads and "open in"; icon, name, dark mode, strings; unit tests, lint and an emulator smoke run; a direct-signed APK on a real phone through a filex share link | nothing outside this repository; the filex parts (§3 points 1, 3, 4, 7) land in parallel | 2026-12-15 → **2026-12-30**; the closed-link beta `0.2.0-beta.1` about **2026-12-24** |
| Open beta | Phase 1's content as signed APKs on GitHub Releases (Obtainium); this repository made public after a gitleaks run and an internal-name scan, GitHub Actions turned on | phase 1; both scans clean | about **2027-01-13** |
| 2. Android native features | Camera-roll backup (WorkManager), uploads that continue in the background (user-initiated data transfer jobs), DocumentsProvider, UnifiedPush; the explorer moved to the filex release carrying §3 points 1-4; each piece ships in the next beta when it is ready | filex: §3 points 1-4 and the UnifiedPush half of 6 | 2027-01-04 → **2027-01-29** |
| 3. Android 1.0 preparation | F-Droid metadata and its merge request, with the explorer buildable from source (§8); the review server live (§5); English store listing and screenshots, looked at; the privacy policy page on docs.filex.sh | the open beta | 2027-02-01 → **2027-02-12** |
| 4. iOS (**built ahead of its date, 2026-12-23**: compiled, archived without a signature and tested in the simulator on GitHub Actions; what needs the Apple account is listed in §7) | Compile and fix on GitHub Actions `macos-26`; extension targets added by script (Share, File Provider, Notification Service, PhotoKit upload); `ASWebAuthenticationSession`; Keychain + Face ID; backup; the APNs relay and end-to-end encrypted push | the open beta (public repository); filex: §3 point 5 and the relay half of 6; the relay service running | 2027-02-15 → **2027-03-26** |

### Distribution track

**D** = the day the D-U-N-S number arrives;
**P** = the day the Google Play Console organization account is verified;
**A** = the day the Apple Developer organization membership is active. Both
wait for the D-U-N-S number (§12).

| Step | When | Needs |
|---|---|---|
| Android Developer Console: `sh.brf.filex` registered with the direct key's certificate (§8) | D | the organization's verification there |
| Play internal testing | P + 2 working days (the signed AAB exists from phase 1) | the app `sh.brf.filex` created in Play Console; the Play service account for uploads |
| Play closed testing | P + 5 working days | Data safety "No data collected", the photo and video permission declaration, content rating, target audience, app access (review server) |
| **Android 1.0**: Play production (staged), GitHub Releases, F-Droid | the later of P + 15 working days and two weeks of beta with no open crash | phase 3; F-Droid's own review time; Android developer verification registration (§8) |
| TestFlight internal | A + 2 working days, not before phase 4 compiles in CI | App Store Connect API key |
| TestFlight external | A + 5 working days, after phase 4 | Beta App Review |
| **iOS 1.0** on the App Store | after phase 4 and two weeks of external testing | privacy labels "Data Not Collected", export compliance; the France storefront opens when the French encryption declaration is approved (§6) |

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
3. **Open testing** is not used: the open beta runs on GitHub Releases +
   Obtainium (§4, §8; decided 2026-12-16).
4. **Production**, as a staged rollout (§10).

Until the account exists, real phones get a release APK signed with the
direct key through a closed link, then from GitHub Releases (§4).

**Target API.** Since 2026-08-31 new apps and updates must target Android 16
(API 36) [S5]. Capacitor 9 targets API 37: already above.

**Signing (decided 2026-12-16).** **One app signing key for every channel**:
the **direct key** (RSA 4096, alias `filex`, certificate subject
`CN=filex, O=BRF Tech, C=TR`, valid until 2059). It is generated once on the build machine and goes straight
into the project's vault, where the build machine and agents can read it;
the owner keeps a second copy offline. It signs the APKs outside Play from
the first closed-link beta on (§8). When the Play account exists, Play App
Signing gets **a copy of this key** ("Use a different key", the encrypted
export Play Console asks for) instead of a key Google generates, and Play
gets its own **upload key**, generated and stored the same way, which signs
only what is uploaded to Play [S6]. Copies from Play, GitHub Releases and,
when its build is reproducible, F-Droid are then the same app with the same
signature: a person can switch channel without reinstalling. A lost upload
key can be reset from Play Console ("Request upload key reset", admin only)
[S6]; the direct key cannot be replaced without every installation
reinstalling, hence the offline copy. No keystore is ever in this
repository (`.gitignore` refuses `*.jks`, `*.keystore`, `*.p12`,
`keystore.properties`).

**Data safety form** (required even when nothing is collected [S7]).
**Decided: "No data collected"**, which the privacy rule (§3) makes true
of what reaches BRF Tech. Google's page defines "collect" as sending data off
the device "irrespective of whether data is transmitted to you or a
third-party server" [S7] and does not name self-hosted servers; the second set
of answers is ready in [store/forms.md](store/forms.md#data-safety).
Nextcloud answers the same way [S8]; Immich declares photos and videos
collected [S8].

**Photo and video permissions.** `READ_MEDIA_IMAGES` / `READ_MEDIA_VIDEO` are
allowed only to apps whose core function needs broad photo access, with a
Play Console declaration (enforced since 2025-05-28) [S9]. Backup apps are not
named among the examples (unverified whether they qualify); the declaration
has to argue that ongoing automatic backup cannot work through the system
photo picker. `MANAGE_EXTERNAL_STORAGE` is **not** needed [S10].
**Decided 2026-12-23:** two builds of the same source and package, the full one
and one without the camera backup and its permissions
(`-PcameraBackup=false`). Play gets the full one first; if the declaration is
refused, it gets the other ([store/forms.md](store/forms.md#two-builds)).
GitHub always has the full one.

**Foreground services.** Every declared type needs a description and a video;
for `dataSync` the video "cannot show fully automatic or background backup or
recovery" [S11], and on Android 15+ `dataSync` runs 6 hours per 24 [S12].
Hence WorkManager for automatic backup and a user-initiated data transfer job
for uploads a person starts [S13]; the `dataSync` type is not declared.

**App access for review.** A demo server URL, user and password in the
sign-in instructions, in English, always reachable and not expiring [S14].
The demo account must be able to upload (filex's public demo is read-only),
so the review server is a permanent writable instance, `review.filex.sh`,
whose account is reset every night (decided). The same server serves Apple's
review.

**Account deletion.** Required when a person can create an account in the app
or is sent to a sign-up flow [S15]. filex's own login page shows sign-up only
when the server's administrator opens registration; to be safe the app links
to the server's account deletion and the listing explains that accounts belong
to the person's own server.

**Developer verification (2026-2027).** Installs from outside Play on
certified Android devices will require the app to be registered to a verified
developer: Brazil, Indonesia, Singapore and Thailand since 2026-09-30, all
countries during 2027 [S16]. Play-distributed apps are registered
automatically. See §8 for the APKs outside Play.

## 6. Apple App Store

**Account.** Apple Developer Program, **organization**: US$99 a year, charged
in local currency at enrollment [S20][S21] (a Turkish card was charged
1,029 TRY on 2026-08-13 per a forum post [S23]; several threads report
Turkish cards declined). Requirements: a legal entity (trade names and
branches are not accepted), a D-U-N-S number, a person with authority to bind
the company, a work e-mail and a public website on the company's domain, and
an Apple Account with two-factor authentication in the person's legal name
[S20]. The publisher is BRF TEKNOLOJİ LİMİTED ŞİRKETİ, a limited company, so
it enrolls as an organization and the store shows the company as the seller.

**TestFlight** [S24][S25]:

1. **Internal**: up to 100 team members, no review. Every build of `main`.
2. **External**: up to 10,000 testers or a public link; the first build goes
   through Beta App Review. Builds expire after 90 days.

**Review guidelines that apply** [S26]:

- **2.1**: demo account information "and turn on your back-end service" when
  the app has a login; the demo account must not expire [S28]. Same review
  server as Play (`review.filex.sh`).
- **4.2 / 4.2.2**: minimum functionality. The answer is the native feature set
  (FRAMEWORK.md → "Guideline 4.2 and WebView apps"): share extension, Files
  app, camera-roll backup, Face ID lock and push, all in 1.0; **the first App
  Store submission waits for phase 4 to be complete**.
- **2.5.4**: background modes only for their intended purpose. Backup uses
  PhotoKit's background upload extension and `BGContinuedProcessingTask`, not
  a background mode used as a timer.
- **5.1.1(v)**: account deletion in the app when it supports account
  creation, including sign-up through a browser [S27]: as for Play.

**Privacy labels.** **Decided: "Data Not Collected."** "Collect" = data sent
off the device in a way the developer or partners can access for longer than
it takes to service the request [S29][S63]; under the privacy rule (§3) the
app sends nothing to BRF Tech, and the push relay discards what it forwards.
Nextcloud and Immich both show "Data Not Collected" [S30].

**Privacy manifest** (`PrivacyInfo.xcprivacy`, required since 2024-05-01 for
"required reason" APIs [S31][S32]): the app and every extension carry the same
one. UserDefaults `CA92.1` (the app's own settings); file timestamps `C617.1`
(files in the app's and the App Group's own folders) and `3B52.1` (files the
person picked or shared). Nothing asks for disk space or boot time. No data
types, no tracking.

**Export compliance** [S33][S34]. filex's interface encrypts in JavaScript
(end-to-end folders: AES / AES-SIV), an industry-standard algorithm not
provided by the OS. The native part uses only Apple's CryptoKit, to open
notifications (RFC 8291: ECDH P-256, HKDF-SHA-256, AES-128-GCM). Apple's table puts that in the middle row: no CCATS, but a
**French encryption declaration** if the app is offered in France. US annual
self-classification reports for mass-market items were dropped in 2021 [S35]
(whether filex's code counts as mass market or as published open source is a
legal reading to confirm). **Decided:** `ITSAppUsesNonExemptEncryption =
true` with the documentation uploaded, the French declaration filed, and the
France storefront off until it is approved; then it opens, without waiting
for an app update. `ios/App/App/Info.plist` sets the key to `true`.

**Toolchain.** Since 2026-04-28 uploads need Xcode 26 / the iOS 26 SDK; from
April 2027 the iOS 27 SDK [S36][S37]. Capacitor 9 already builds with Xcode 27.

**Age rating.** The 2025-2026 questionnaire (13+ / 16+ / 18+) is answered on
the first submission [S38]; a file manager with no user-to-user content rates
4+ unless sharing links count as user-generated content (to answer honestly at
submission).

## 7. iOS build environment

iOS apps are built, signed and uploaded only on macOS with Xcode. What can be
done without it: `npx cap add ios` (Capacitor 9 with Swift Package Manager)
generates the Xcode project on Linux, and so does the script that describes
its targets.

**Decided (2026-12-09): no Mac of our own and no rented Mac.** iOS work runs on
GitHub Actions, free for public repositories [S41][S43] (`ios.yml`), and the
same script builds on any MacBook:

- `scripts/ios/build.sh` is the only way it is built: it says what the Mac
  lacks, builds for the simulator, runs the unit and screen tests against a
  filex server of its own (screenshots kept), and makes a device archive
  without a signature. It installs nothing, writes only under `build/ios` and
  `node_modules` of the checkout, deletes the simulator it made, and
  `clean --yes` removes the rest.
- The file view's own Upload is measured on the screen: a photo is picked, the
  app is ended while the server has not taken it, and it arrives after the next
  start (`test7UploadsFromTheFileView`).
- `scripts/ios/project.rb` describes the Xcode project (targets, extensions,
  settings, versions from `package.json`) with the `xcodeproj` Ruby library.
  It runs on Linux and Windows too, always writes the same file, and CI fails
  when the committed project is not what it describes, or when a method of
  `src/native.ts` has no Swift half.
- Two runners: `macos-26` (Xcode 26.6) runs the tests; `xcode-27` (Xcode 27.1)
  makes the device archive. Capacitor 9 asks for Xcode 27, and the iOS 27
  protocol of the PhotoKit extension is compiled only there.
- Real iPhones test through TestFlight internal testing.
- If something can only be solved interactively in Xcode, a Mac rented by
  the day is the fallback, and the owner is asked first.

**On a borrowed MacBook**: the source and the build only. No certificate, key,
provisioning profile or password is copied to it, and nobody signs in to an
Apple account on it for filex. It needs macOS 26.2 or later with Xcode 26.4-26.6
(Apple silicon, or one of the last Intel models macOS 26 still runs on), or
macOS 26.6 with Xcode 27 (Apple silicon only); an iOS simulator in that Xcode;
Node 22 or later; and 25 GB free besides Xcode. No Homebrew, no CocoaPods.

**Signing, once the Apple account exists** (nothing of it is set up yet). It
happens on GitHub Actions only:

1. In the developer portal: the App ID `sh.brf.filex` with App Groups and Push
   Notifications, the ids `sh.brf.filex.Share`, `.Files`, `.Notify` and
   `.PhotoBackup` with App Groups, and the group `group.sh.brf.filex`.
   (`-allowProvisioningUpdates` creates what is missing.)
2. An App Store Connect API key (role App Manager) goes to the vault and to
   three secrets of a protected GitHub **environment** `app-store` (required
   reviewer: the owner; allowed branches: `main` and release tags):
   `ASC_KEY_P8`, `ASC_KEY_ID`, `ASC_ISSUER_ID`; the team id is a variable.
3. A separate workflow, started by hand only (`workflow_dispatch`), writes the
   key to a file in the runner's temporary folder, runs `scripts/ios/build.sh
   ipa` (Xcode's cloud signing: no certificate file exists anywhere), uploads
   the `.ipa` with `xcrun altool --upload-app` and the same key, and removes
   the file in an `always()` step. `ios.yml` keeps running without secrets.
4. The APNs key is a different `.p8` and goes to the push relay only, never
   to this repository.

**Not measured until then**: a push through Apple's real gateway, and iOS
starting the extension for it (`simctl push` shows the relay's line without
it; the tests run the extension's code themselves); the App Group
and the shared Keychain items under a real signature (the simulator enforces
neither); the PhotoKit upload extension, which only a device runs, with a
server that has the resumable-upload door; Face ID on a device; background
refresh and `BGContinuedProcessingTask` as a real iPhone schedules them.

The options that were compared:

| Option | Price | Fits for |
|---|---|---|
| GitHub Actions `macos-26`, public repository | free on standard runners [S41][S43] | **chosen**: CI builds and TestFlight uploads once the repository is public. Private: $0.062/min [S40] - and our rule is no CI on private repositories at all. |
| Xcode Cloud | 25 compute hours a month with the membership; 100 h $49.99/month [S44] | CI alternative tied to Apple; no Linux steps. |
| Codemagic | personal accounts 500 free M2 minutes a month; M2 $0.095/min [S45] | CI while a repository is private (a personal account, not the team plan). |
| Expo EAS | free 15 iOS builds a month; $19 Starter [S46] | not designed for Capacitor (unverified, needs custom config). |
| Ionic Appflow | new sales ended February 2025 [S47] | not an option. |
| Scaleway Mac mini M4 | €0.22/hour, 24-hour minimum (about €5.3 a day), €149/month, before VAT [S49] | the fallback for interactive work, asked first. |
| AWS EC2 `mac-m4.metal` | $1.23/hour, 24-hour minimum [S50] | expensive for this. |
| MacStadium M4.S | $149/month [S51] | as Scaleway, pricier. |
| Mac mini (M6, the base model since 2026-08-25) | $899 US; 62,499 TL in Türkiye [S52][S53] | not bought. |

## 8. Outside Google Play

The 2026-09-12 decision: phones without Google Play get the app too. One APK
without Firebase serves every channel. (Play may get the
build without the camera backup instead: §5.) **Decided 2026-12-09: GitHub Releases
for Obtainium and F-Droid, both in 1.0, and the package registered under
Android developer verification.** **Decided 2026-12-16: GitHub Releases +
Obtainium is the open beta's channel (about 2027-01-13); Huawei AppGallery is
optional; F-Droid follows in phase 3.**

- **GitHub Releases + Obtainium.** No inclusion process: people add the
  releases URL to Obtainium, which polls it [S58]. It needs the repository
  public, so it starts with the open beta, the day the repository is made
  public after a gitleaks run and an internal-name scan. The APK is signed
  with one key every time: the **direct key** (§5), the same key Play App
  Signing will hold. It signs the closed-link beta APKs too, so testers
  update in place from the first beta to 1.0. Its certificate fingerprint is
  in [store/README.md](store/README.md#signing-certificate), for people who
  verify the APK or pin it in Obtainium.
- **Huawei AppGallery**: optional, for Huawei phones without Google Play; it
  takes the same APK. Not looked at in detail yet (developer account,
  review); it does not hold up any other channel.
- **F-Droid**: builds from source with a fully free toolchain, no Firebase or
  Google Play Services [S55]; the app has none (the PoC already removed the
  template's `google-services` plugin), and Capacitor's Android code is Java
  source compiled in the Gradle build. Read on 2026-12-09:
  - **AI-written code**: the inclusion policy has no rule about it [S55]. An
    interim contributor policy adapted from Debian's is proposed: it "neither
    endorses nor prohibits" generative AI and encourages disclosure [S64]; a
    separate proposal would label apps that *use* AI with an anti-feature
    [S65] (this app uses none). The merge request says (decided 2026-12-23):
    "AI tools helped in developing
    this app. Its design and every decision in it were made by the project's
    owner and its community." Read again on 2026-12-23: still no
    rule, the proposals still open. The earliest date is 2027-06-12 (six
    months of public maintenance); to read again that day.
  - **Build from source**: "Library dependencies must be built from source or
    provided in a trusted Maven repo" [S55]. F-Droid's own guide for
    JavaScript apps installs npm dependencies in an `init` step and leaves the
    vetting of each one to the packager [S67]; whether npm packages must be
    built from source is unsettled [S66]. The explorer is a built, minified
    bundle copied from npm, so F-Droid may ask for it to be built from
    filex's source (public, MIT) at the matching tag. Phase 3 therefore gives
    `copy-explorer.mjs` a from-source path and checks that it yields the same
    files.
  - **Signing**: F-Droid signs with its own key unless the build is
    reproducible; then it can ship our signature, and F-Droid and GitHub APKs
    update each other. Reproducible builds are the goal; without them the two
    channels are separate installs.
  - ⚠ F-Droid advises developers against the developer verification program
    [S18]; an F-Droid-signed build is registered only by adding F-Droid's
    certificate fingerprint [S17].
- **Android developer verification**: `sh.brf.filex` is registered in the
  Android Developer Console with the direct key's certificate, and with
  F-Droid's if F-Droid signs its own builds, so the APKs outside Play stay
  installable on certified phones from 2027 [S16][S17].
- **IzzyOnDroid**: takes APKs from upstream releases, about 30 MB per APK, no
  trackers [S56]. ⚠ **Its policy rejects apps "fully or in part created by
  generative AI tools"** and asks the code to be free of it [S56]; AI
  tools helped in developing this app. Not a channel unless that changes.
- **Accrescent**: developer-signed split APKs, follows Play's target SDK
  rules, manual review for camera or storage permissions; onboarding appears
  to be by allowlist (unverified) [S57]. Not planned.

## 9. Versions and the filex release process

- **The app has its own version**, `0.x` until the first store release, then
  `1.x`. filex ships a minor every week and patch releases when a fix needs
  one ([CONTRIBUTING.md → Release process](https://github.com/BRF-Tech/filex/blob/main/docs/CONTRIBUTING.md#release-process));
  each store release is reviewed, and an app update for every filex minor
  would be noise for people and reviewers alike. The release notes name the
  explorer inside ("filex explorer 0.66.0").
- **`@brftech/filex` is pinned exactly** (`"0.66.0"`). Moving it is a commit
  of its own (`chore(explorer): 0.66.0 -> 0.67.0`), the same pattern the
  vendored embeds already follow elsewhere.
- **When the explorer moves**: on a filex minor that changes something a phone
  shows, not every week. filex's release step "every release updates every
  packaged deployment target" gains one line: the mobile bump is
  *considered*, and done when the change is visible on a phone.
- **The version lives in `package.json`** and nowhere else: Android's
  `versionName` is that string, and `versionCode` is computed from it by
  `android/app/build.gradle`:
  `(((major × 100 + minor) × 100 + patch) × 1000 + stage) × 2`, where `stage` is
  `100 + N` for `-alpha.N`, `200 + N` for `-beta.N`, `300 + N` for `-rc.N`
  and `999` for the release. `0.2.0-beta.3` → `400406`, `0.2.0` → `401998`,
  `1.4.2` → `20805998` (the first two betas were `200201` and `200202`). Every later version gets a higher code; minor and
  patch stay below 100, `N` from 1 to 99, and any other form fails the
  build. The build without the camera backup (§5) takes the odd code after it:
  Play accepts it after refusing the full one, and the next version with the
  backup is above both. `VersionTest` checks the built app against the rule.
  iOS `CFBundleVersion` takes the number before the doubling.
- **A release** is one commit that changes `package.json`'s version (and the
  two copies `npm install` writes into `package-lock.json`); its tag is
  `v<version>`.
- **Minimum server version: filex 0.54.0** (`src/server-version.ts`). Before
  pairing, and before a saved account opens, the app reads `release` from
  `/api/files/capabilities` (public, no credentials sent) and says plainly
  when the server is older, or does not say its release at all. A saved
  account whose server cannot be reached still opens its offline files;
  servers built from source (`0.1.0-dev`) are not refused. Features still
  follow capabilities, never the version (§10). 0.54.0 is the first filex
  whose capabilities carry `release`, and it sits inside filex's
  compatibility window (`backend/internal/compat/windows.json`: 6 minors or
  12 months, whichever is longer), so a store app keeps working with servers
  that update slowly. The floor moves only with that window. Every push
  runs the device tests against 0.54.0 too (`android-oldest-server`).
- **Gates** for an app release: the three GitHub Actions checks on its commit,
  `android-checks` (typecheck, Node tests, build, Android lint and unit
  tests, the debug, device-test and release builds),
  `android-oldest-server` (the device tests against 0.54.0) and
  `android-device-tests` (the device tests on an emulator against a
  throwaway server: the upgrade from the previous release with its accounts
  and lock, kept folders, the Files app, two-way sync, the deletion hold,
  folder keys, the lock, notifications; README → "Checks, device tests and
  the release gate"); the same build again on our Linux build machine under
  its heavy-work lock, which signs only after `scripts/release-gate.mjs`
  found the commit on `main` with all three passed; the iOS build on macOS
  CI; and the screenshot check the filex release process already demands
  (English store screenshots, looked at before they are uploaded). The
  first check and the device tests are required on `main` by branch
  protection, administrators included. Nobody is asked to test on a phone:
  what a phone shows is measured by the device tests, and a behaviour they
  cannot reach gets the nearest measurement there, not a manual step.

## 10. Updates and rollback

- **Neither store can roll a version back.** Play needs a higher
  `versionCode` and App Store a new build: rollback means building the last
  good commit with the next number ("roll forward").
- **Play**: internal → closed → production as a **staged rollout** (10 %,
  then 50 %, then 100 % over a few days), halted from Play Console if crash
  rates rise.
- **App Store**: **phased release** over 7 days, pausable; expedited review
  for a fix that cannot wait.
- **No OTA changes to the shell, plugins or backup bundle.** The isolated
  website follows server deployments and rollback (see §3).
- **Server-side safety**: features follow what `/api/files/capabilities`
  says, never a version number guessed by the app, so a server ahead of or
  behind the app degrades rather than breaks.
- **Crash reports**: none are sent to us (privacy rule, §3): no crash SDK,
  no reporting to filex's own error tracker. Crashes are seen in the stores'
  own consoles, which the operating system feeds when the person has allowed
  it, and in the reports people file.

## 11. Decisions

1-13 taken by the owner on 2026-12-09, 14-17 on 2026-12-16.

1. **Framework**: Capacitor 9.
2. **App id**: `sh.brf.filex` (Android package and iOS bundle id; permanent
   once a store has it). The desktop is `sh.brf.filex.desktop`.
3. **Publisher**: BRF Tech (BRF TEKNOLOJİ LİMİTED ŞİRKETİ), enrolled as an
   **organization** at both stores; the stores show the company as the
   seller. The D-U-N-S number is being arranged by the owner, with no date
   assumed (§4).
4. **Name**: "filex" on the home screen; the store title is set at listing
   time, after checking which names are free.
5. **iOS build path**: GitHub Actions (`macos-26`, `xcode-27`); no Mac bought
   or rented; a borrowed MacBook may build, never sign (§7).
6. **iOS push**: in 1.0, through an APNs relay run by BRF Tech that keeps
   nothing and cannot read the messages (§3).
7. **Which explorer**: isolated server site first, bundled backup.
8. **Camera-roll backup**: in 1.0 on both platforms.
9. **Privacy**: the app collects nothing, and the forms say so: Play "No data
   collected", Apple "Data Not Collected" (§3 privacy rule).
10. **Encryption**: file the French declaration; the App Store's France
    storefront stays off until it is approved.
11. **Review demo server**: `review.filex.sh`, a permanent writable instance
    with an account reset every night.
12. **Outside Play**: GitHub Releases for Obtainium and F-Droid, both in 1.0;
    the package registered under Android developer verification.
13. **Repository**: `BRF-Tech/filex-mobile` on GitHub, **private** for now
    (GitHub Actions off), with a private GitLab twin; made public on the
    open beta day (decision 15). MIT.
14. **Beta scope and dates**: an early beta with phase 1's content: a
    closed-link APK about 2026-12-24, the open beta about 2027-01-13; phase 2
    arrives in later betas. The day the D-U-N-S number arrives, Play internal
    testing and the Android Developer Console registration start (§4).
15. **Open beta channel**: GitHub Releases + Obtainium; the repository is
    made public that day, after a gitleaks run and an internal-name scan come
    back clean. Huawei AppGallery optional; F-Droid in phase 3 (§8).
16. **Signing**: one direct key (RSA 4096) for every channel; Play App
    Signing gets a copy of it and Play a separate upload key, so nobody
    reinstalls when switching channel (§5).
17. **Publisher name and privacy policy**: BRF Tech; the privacy policy is a
    mobile page under docs.filex.sh.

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
   - However long it takes, only the distribution track waits (§4).
2. Open the **Google Play Console organization account** (US$25) and pass its
   verification; create the app `sh.brf.filex`; create the Play service
   account for uploads and hand its JSON to the vault.
3. Enroll in the **Apple Developer Program as an organization** (US$99/year);
   accept the agreements; create the app record and an **App Store Connect API
   key** (`.p8`) for CI, handed to the vault.
4. Install the direct-signed beta APK on an Android phone from the closed
   link and go through the phase 1 checklist (about 2026-12-24).
5. Take the offline copy of the direct key from the vault and keep it off
   any connected machine (§5).
6. On the open beta day (about 2027-01-13), once the gitleaks run and the
   internal-name scan are clean, make the repository public; GitHub Actions
   goes on for it then.
7. Provide the store listing: the privacy policy page under docs.filex.sh
   (it states the privacy rule) and support URLs, icon approval,
   descriptions (English first), screenshots looked at before upload.
8. Fill in the Play forms: Data safety ("No data collected"), photo and video
   permissions declaration, content rating, target audience, app access
   (review server); Apple: privacy labels ("Data Not Collected"), age rating,
   export compliance.
9. File the French encryption declaration; it does not need the Apple
   account and can go in early.
10. Register `sh.brf.filex` under Android developer verification in the
    Android Developer Console with the direct key's certificate, the day the
    D-U-N-S number arrives (§4, §8).

Generating the signing keys (direct key, Play upload key) is not a human
step: the build machine generates them and writes them straight into the
vault. Only the offline copy (step 5) is.

## 13. Costs

| Item | Kind | Price | Source |
|---|---|---|---|
| Google Play developer account | once | US$25 | [S1] |
| Apple Developer Program | yearly | US$99 (1,029 TRY reported, Aug 2026) | [S20][S23] |
| D-U-N-S number | once | free (paid expedite available; in Turkey via CRIF Türkiye) | [S2][S22][S59][S61] |
| GitHub Actions macOS, public repository | - | free (standard runners) | [S41] |
| APNs relay, review server | monthly | run on existing BRF hardware: no new cost | - |
| French encryption declaration | once | not checked yet | - |

First year: **US$25 + US$99**, the rest free.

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
- S63. https://developer.apple.com/app-store/app-privacy-details/ ("if data is sent to your servers then immediately discarded after servicing the request, you do not need to disclose this")
- S64. https://gitlab.com/fdroid/admin/-/issues/699 (proposal; adoption not confirmed)
- S65. https://gitlab.com/fdroid/admin/-/issues/641 (proposal; no decision shown)
- S66. https://forum.f-droid.org/t/build-infrastructure-for-javascript-based-apps/774
- S67. https://f-droid.org/en/2020/10/14/adding-react-native-app-to-f-droid.html (2020-10-14)
