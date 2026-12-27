<img src="public/logo.png" alt="filex logo" width="72">

# filex for Android

Your own [filex](https://github.com/BRF-Tech/filex) server on your phone.
Open your server's web interface in an app of its own, or add the account to
the phone and get what a browser tab cannot do: a lock with fingerprint or
face, files kept offline, "Share to filex" from any app, and "Open in…" for
your files.

> **In 0.2.0-beta.1 and 0.2.0-beta.2 a page that draws a PDF** (signing, for
> one) **contacts a public CDN** (`cdn.jsdelivr.net`, for a piece of pdf.js; the
> file is not sent). 0.2.0-beta.3 and later carry that piece themselves:
> [PRIVACY.md](PRIVACY.md).
>
> **Beta.** This is `0.2.0-beta.4`. It works for daily use against a filex
> server, and it changes between betas. Every beta and every later release is
> signed with the same key, so updates install over each other without losing
> your accounts. iOS follows after the Android beta.

<p>
<img src="docs/screenshots/connect-light.png" alt="Connect screen" width="200">
<img src="docs/screenshots/files-light.png" alt="A selected file and its actions" width="200">
<img src="docs/screenshots/menu-light.png" alt="The app menu" width="200">
<img src="docs/screenshots/accounts-dark.png" alt="A saved account, dark theme" width="200">
<img src="docs/screenshots/lock-dark.png" alt="A locked account, dark theme" width="200">
</p>

<sub>Shot against a local test server over plain http, which is why each
account says "Connection not encrypted". The app follows the phone's light or
dark theme.</sub>

## What you need

- A **filex server, version 0.54.0 or later**. The app checks the version
  when it connects and says so when the server is older.
- **Android 8.0** or later. No Google Play Services needed.

## Features

- **Scan and you are in.** Your filex shows a code in the browser (Settings,
  Devices, Connect a phone); *Scan a code* reads it, shows which server and
  account it is about, and you choose the phone's number in the browser. Nothing
  is typed, and no key is in the code: it is a ticket for one phone and two
  minutes. The camera's picture never leaves the phone and no Google service reads it. The
  server needs a filex that shows the code; otherwise type the address:
- **Two more ways in.** *Open server interface* shows your server's own site, with
  its own sign-in (OIDC, passkeys, two-factor), in a separate session that ends
  when you close it. *Add the account to this phone* signs in once through the
  system browser and keeps the account on the phone.
- **Saved accounts**, more than one server or user, listed first when the app
  opens. The account's key lives in the Android Keystore, never in web storage.
- **Lock** an account with fingerprint, face or the screen lock. It asks again
  after five minutes away.
- **Offline files**: keep a copy of a file on the phone and open it without a
  connection.
- **Folders kept on the phone**: a server folder synced both ways in the
  background, also while the account is locked, and shown in the Files app
  (an account behind the lock only while it is open in the app). Many
  deletions made on the phone at once wait for you before they reach the
  server. Notifications show a long sync and say when a folder needs you.
- **The whole server in the Files app**: attach any file of yours from any app
  without keeping it on the phone first, and save back to it. It is listed as
  you browse and fetched when you open it. On iPhone you turn it on in the
  app's settings and then in Files; an account behind the lock is shown on
  Android only while it is open in the app, and on iPhone not at all.
- **Camera backup**: the photos in the phone's camera folder, those already
  there and every new one (and videos, if you want), go to a folder on your
  server by themselves, on Wi-Fi by default, also while the account is
  locked. Nothing is deleted there and no file is replaced. A photo already in
  the folder is recognised by its SHA-256; on an older server whose file list
  carries none, a file with the same name and size counts as the same photo and
  is not sent again.
- **Share to filex** from any app, then pick the folder and upload. The upload,
  or one started with *Upload in the background*, goes on with the app closed.
  So does the file view's own **Upload**. On an iPhone you choose from the photo
  library, the camera or the Files app.
- **Notifications** from your server with the app closed, without Google:
  through a [UnifiedPush](https://unifiedpush.org/) app you choose, encrypted
  for your phone. Needs a filex server that offers it.
- **Only on Wi-Fi**: one switch for folder sync, uploads and the backup.
- **Open in…**, **Share…** and **Download** (the system's save dialog) for a
  selected file.
- **Sign out** removes the account from the phone and revokes its key on the
  server, on servers that offer it. What is only on this phone stays for the
  same account, and the Connect screen names it and can delete it.
- The file view is filex's own explorer, the same one as on the web and in the
  desktop app, light and dark.
- **Your language**: the app speaks your account's language, else the phone's,
  else the server's default. English and Turkish are built in; any other comes
  from the language pack your administrator installed, for the file view, the
  app's own screens and its notifications alike, and stays when you are
  offline. What a pack has not translated is shown in English. What you agree
  to (connecting, signing out, deleting, the lock, a connection without
  encryption) a server never words: the app has it in English, Turkish, German,
  Spanish and French, and in English for any other language. The few names
  Android itself shows, like the one in the share sheet, follow the phone.

## Install

### With Obtainium (updates included)

[<img src="https://raw.githubusercontent.com/ImranR98/Obtainium/main/assets/graphics/badge_obtainium.png" alt="Get it on Obtainium" height="54">](https://apps.obtainium.imranr.dev/redirect?r=obtainium://add/https://github.com/BRF-Tech/filex-mobile)

1. Install [Obtainium](https://obtainium.imranr.dev/).
2. Tap the badge above on your phone, or in Obtainium choose **Add app** and
   enter `https://github.com/BRF-Tech/filex-mobile`.
3. Obtainium installs the latest release and tells you when a new one is out.

### The APK directly

1. Download `filex-<version>.apk` from the
   [latest release](https://github.com/BRF-Tech/filex-mobile/releases/latest).
2. Check it if you like: its SHA-256 is in the `.apk.sha256` file next to it
   and in the release notes.
3. Open it on the phone and allow your browser or file manager to install it.

### Signing certificate

Every APK is signed with the same key. Its certificate:

- Subject: `CN=filex, O=BRF Tech, C=TR`
- SHA-256:
  `E4:37:1F:8E:E3:D3:C2:B6:87:0C:59:E3:99:C2:94:4B:3D:C2:3C:0A:F4:45:15:E6:D8:1A:6E:87:33:EB:53:07`

Check a downloaded APK with `apksigner verify --print-certs filex-<version>.apk`
(from the Android SDK's build tools).

## http and https

A bare address (`files.example.com`) goes over **https**. On the phone itself
or a private network (`localhost`, `10.x`, `172.16-31.x`, `192.168.x`, a
`.local` name) the app falls back to plain http when https does not answer; a
public name only ever goes over https. An address typed with `http://` is used
as typed. An account reached over http says **Connection not encrypted** under
the address, in the account list, in the top bar and on the lock screen: your
password and files cross the network in the clear there, so use it only on a
network you trust. A server behind a private certificate authority works over
https once that authority is installed on the phone.

## Privacy

The app sends nothing to BRF Tech or anyone else. What it sends goes to the
filex server you connect to, and nowhere else: no analytics, no crash reports,
no Firebase, no Google Play Services, no advertising ID. Details:
[PRIVACY.md](PRIVACY.md).

## Using it

1. Enter your server's address. Choose **Open server interface** to use the
   site itself, or **Add the account to this phone** (tick the lock box for
   fingerprint, face or the screen lock). The second signs you in through the
   system browser and comes back on its own; if it does not, type the code the
   browser shows.
2. The menu (⋮) in the top bar has **Upload in the background**,
   **Offline files**, **Backup, sync and notifications**, **Switch or add
   account** and **Sign out**.
3. Select one file: the bar under the list has **Open in…**, **Share…** and
   **Save offline**. Select one folder: **Keep on phone**. Kept folders are
   listed under **Offline files** with their state, **Sync now** and
   **Remove**, and appear in the Files app.
4. To upload from another app, share the file to **filex**, open the folder
   and tap **Upload here**.
5. **Back** closes what is open, then goes up a folder, then leaves the app.
6. When the server ends this phone's sign-in (you disconnected it in the
   browser, or changed your password and signed your devices out), the app says
   **Signed out**. Offline files, kept folders and waiting uploads stay. Sign
   in again with the same account and they go on; so does the file view, with
   a text you had not saved, unless the app was closed meanwhile.

## Feedback and contributing

Bug reports and ideas are welcome in
[issues](https://github.com/BRF-Tech/filex-mobile/issues). For a security
problem, please do not open an issue: see [SECURITY.md](SECURITY.md).
Pull requests are welcome too; for anything larger than a fix, open an issue
first so we can agree on the shape. [CONTRIBUTING.md](CONTRIBUTING.md) has
the checks a change goes through. Questions about filex itself go to
[filex's discussions](https://github.com/BRF-Tech/filex/discussions).

## Development

The app is a [Capacitor](https://capacitorjs.com/) shell around the published
filex explorer (`@brftech/filex` on npm), with native code for what a web view
cannot do. [docs/PLAN.md](docs/PLAN.md) has the architecture, the phases and
the store plan; [docs/FRAMEWORK.md](docs/FRAMEWORK.md) explains the choice of
Capacitor; [docs/store](docs/store/README.md) has the release channels.

### Layout

| Path | Role |
|---|---|
| `src/main.ts` | The shell: connect screen, sign-in wait, signed-out and lock screens, then the explorer full screen |
| `src/qr-connect.ts`, `src/qr-scan.ts` | Connecting from a code the browser shows, and the camera that reads it (getUserMedia and jsQR, on both platforms) |
| `src/signin.ts` | Browser sign-in (PKCE + `filex://auth` deep link or a typed code), the desktop app's flow |
| `src/server-url.ts` | Server addresses, sub-path aware (a port of the desktop's `server-url.ts`) |
| `src/server-version.ts` | The minimum filex server version and the check against `/api/files/capabilities` |
| `src/account.ts` | The account; its token goes only to the native keystore |
| `src/share.ts` | Files shared from other apps, handed to the explorer's own upload |
| `src/host-upload.ts` | The explorer's own Upload, handed to the phone's picker and the background uploads |
| `src/save.ts` | The explorer's Download: the system's save dialog behind `showSaveFilePicker`, and the server's download links |
| `src/settings.ts` | The settings sheet: camera backup, notifications, only on Wi-Fi |
| `src/notification.ts` | Where a tapped notification leads |
| `src/revoke.ts` | Sign out: revokes the phone's key on the server when the server can |
| `src/key-check.ts` | Whether the server ended the phone's key while the file view was open: asked after a failed request and when the app is back in front |
| `src/offline.ts` | Open in another app, share, offline copies, kept folders |
| `src/theme.ts` | Light and dark, from the phone's setting, for the shell and the system bars |
| `src/native.ts` | The one native bridge (`FilexNative`) |
| `scripts/copy-explorer.mjs` | Copies the published explorer into `public/explorer/`, byte for byte |
| `scripts/build-android.sh` | The whole Android build and check, in order (below) |
| `scripts/PageSize.java` | Whether the native libraries in an APK or a bundle load with 16 KB memory pages |
| `scripts/build-android-container.sh` | The same in two throwaway containers with memory and CPU limits |
| `scripts/smoke-android.mjs` | Smoke run on an emulator or a phone over adb: install, sign in, list, upload a shared file |
| `scripts/device-test.mjs` | The device tests on an emulator with a throwaway server: the upgrade from the previous release, kept folders, the Files app, the lock, notifications (below) |
| `scripts/release-gate.mjs` | Refuses a signed build of a commit that is not on `main` with its five checks passed, or while the privacy page the app opens is not on the web |
| `scripts/ci/` | The CI runner's part: the SDK, the APKs the device tests install, the throwaway server |
| `.github/workflows/android.yml` | `android-checks`, `android-device-tests`, `android-oldest-server`, `android-17-local-network`, `android-language` and `android-screens`, on every push and pull request |
| `android/app/src/androidTest/` | The instrumented device tests (`sh.brf.filex.device`) and the stand-in browser they sign in with |
| `scripts/look-android.mjs` | Screenshots of every screen of the shell on an emulator, for review |
| `scripts/make-icons.py` | Draws the launcher, themed, legacy and iOS icons and the iOS start screen from the filex mark, `src/mark.svg`, which the app's own screens show too; `--check` compares them; needs Pillow and fontTools |
| `scripts/real-server-test.sh`, `scripts/real-server-test.mjs` | The app's page in Chromium against released filex servers and their own web page, in one container: connecting from a code, a password change that signs the phone out, a server or a proxy in trouble, a language pack; the native side is a stand-in |
| `scripts/local-network-test.mjs` | Android 17's local network permission on an emulator: when it is asked, a refusal, taking it away and giving it back |
| `scripts/language-test.mjs` | The app's language on an emulator, with language packs on the server: the account's, the phone's, the server's default, without a network, on the lock and right to left |
| `scripts/i18n-source.mjs` | Every text of the app a language pack can translate, for filex's catalogue |
| `src/strings.ts`, `src/locale.ts` | The app's own texts in English and Turkish, and which language it speaks |
| `src/pack-texts.ts`, `src/own-words.ts`, `src/own-texts.ts` | What the app takes from a server's language pack, the texts it never takes, and those in German, Spanish and French |
| `android/app/src/main/java/sh/brf/filex/FilexNativePlugin.java` | Share target, Keystore token store and lock, save dialog, open in / share, kept folders |
| `android/app/src/main/java/sh/brf/filex/sync/` | Kept folders: each folder's own server key, the background sync (WorkManager), the Files app provider, the deletion hold, notifications |
| `android/app/src/main/java/sh/brf/filex/transfer/` | Uploads a person starts, going on with the app closed: a user-initiated data transfer job on Android 14 and later with an ordinary job behind it, WorkManager below |
| `android/app/src/main/java/sh/brf/filex/backup/` | The camera backup: MediaStore, its folder's own key, WorkManager |
| `android/app/src/main/java/sh/brf/filex/push/` | Notifications through UnifiedPush |
| `android/core/` | Kotlin modules from [filex-android](https://github.com/mgarmash/filex-android): `model`, `api` (the server's REST client), `sync` (the two-way sync engine), `data` (accounts, pins and sync state in Room). MIT, their own [LICENSE](android/core/LICENSE) and [NOTICE](android/core/NOTICE) |
| `ios/App/` | The iOS project: the app with its Keychain token store and native plugin (`App/`), and its extensions |
| `.github/workflows/ios.yml` | The iOS simulator tests and an unsigned device build; `ios-again.yml` starts a job again that GitHub had no Mac for |

### Build

Node 24 (Capacitor 9's CLI), JDK 21 and the Android SDK (API 37) for Android;
macOS with Xcode 27 for iOS.

```bash
npm install
npm run build                 # copy the explorer, build the shell
npx cap sync                  # web assets + plugins into android/ and ios/
cd android && ./gradlew assembleDebug    # app/build/outputs/apk/debug/app-debug.apk
```

Everything the `android-checks` check runs, in order (npm ci, typecheck, Node
tests, web build, `cap sync android`, then Gradle's unit tests of the app and
of `android/core`, lint, debug APK, the device tests' APK, release APK and
release bundle), with each
step's exit code and time, the unit-test and lint counts, and the APKs' and
the bundle's sizes and SHA-256:

```bash
scripts/build-android.sh                 # node and gradle phases on this machine
scripts/build-android-container.sh \
  --android-image <image with JDK 21 and the Android SDK> \
  --cache ~/.cache/filex-mobile --out ./build-out \
  --bundletool bundletool-all.jar    # or in containers; the jar checks the bundle
```

The release APK and bundle are unsigned unless signing is asked for:
`FILEX_SIGNING=direct` (or `upload`) and the variables
`android/app/build.gradle` reads (`FILEX_DIRECT_KEYSTORE_FILE`,
`_KEYSTORE_PASSWORD`, `_KEY_ALIAS`, `_KEY_PASSWORD`). No script creates a
release key. `scripts/build-android-container.sh --signing` signs only a
commit that passed the release gate (below).

### Versions

`package.json`'s `version` is the app's version, and the only place it is
written. Android's `versionName` is that string; `versionCode` is computed from
it: `(((major × 100 + minor) × 100 + patch) × 1000 + stage) × 2`, where `stage` is
`100 + N` for `-alpha.N`, `200 + N` for `-beta.N`, `300 + N` for `-rc.N` and
`999` for the release (`0.2.0-beta.3` → `400406`, `0.2.0` → `401998`). Other
forms fail the build. To release, change the version with
`npm version <version> --no-git-tag-version`, commit, and tag `v<version>`
([PLAN.md → Versions](docs/PLAN.md#9-versions-and-the-filex-release-process)).

Google Play may refuse the photo permissions the camera backup needs. The same
source then builds without it: `-PcameraBackup=false` leaves those permissions
out of the manifest and the backup out of the settings, and nothing else.
`scripts/build-android.sh` builds both and checks both manifests; the second
one's files are named `without-camera-backup`. Its `versionCode` is one above
the full build's of the same version, so it can follow that one when Play
refuses it, and is below the next version's. The APKs on GitHub always have
the backup.

### Smoke run

On an emulator or a USB-connected phone, with a throwaway filex server the
phone reaches (here over `adb reverse`); nothing is typed on the computer:

```bash
adb -s <serial> reverse tcp:5212 tcp:5212
node scripts/smoke-android.mjs --serial <serial> --apk app-release.apk --fresh \
  --server http://localhost:5212 --email <email> --password-file <file> \
  --expect Docs,Photos --out ./smoke-out
```

It prints `NAME=pass|fail SECS=…` per step (INSTALL, LAUNCH, SIGN_IN, LIST,
SHARE_UPLOAD) and `RESULT=pass` or `RESULT=fail`. Without `--fresh` it starts
from whatever the app opens; it refuses to sign in to an address and email the
device already has saved, as that would replace the account and its lock. A
locked account stops it at LAUNCH: unlock it by hand first. With `--out` it
saves a screenshot per step.

### Checks, device tests and the release gate

Every push and pull request runs two checks on GitHub Actions
([.github/workflows/android.yml](.github/workflows/android.yml)); `main`
accepts only commits that passed both:

- **`android-checks`**: `scripts/build-android.sh all` (above).
- **`android-device-tests`**: an Android 16 emulator and a throwaway filex
  server in Docker (`ghcr.io/brf-tech/filex:latest`), driven by
  `scripts/device-test.mjs` with nobody at the screen. The app's sign-in page
  opens in a stand-in browser from the test APK (the emulator's other browsers
  are turned off for the run); the server's half of the
  sign-in goes over its API, and the code comes back as the `filex://auth`
  link the real page sends.

| What is measured | Where |
|---|---|
| The previous release (built from its tag) with two accounts, one behind the app's lock, updated in place: both accounts still saved, the locked one still asks for the PIN, the other opens without it | `UPGRADE` step |
| This release's own sign-in opens the browser on the first tap and adds a third account | `SIGNIN` step |
| The app's process killed while the person is in the browser: the code that comes back starts the app and still ends the sign-in | `SIGNIN_KILLED` step |
| The tests' own footing: Android's lock screen comes up in the middle of a step, and the step enters the PIN and goes on | `LOCK_SCREEN` step |
| "Keep on phone" asks for notifications, and the folder is listed in Offline files with its last sync | `KEEP` step |
| The file list, and a file shared from another app uploaded | `LIST`, `SHARE` steps |
| 1 GB shared to the app; its process killed in the middle of the upload: the upload goes on in a new process and the server has the same bytes | `KILLED` step |
| The same 1 GB back on the phone with the explorer's Download and Android's save dialog, byte for byte | `DOWNLOAD` step |
| A PDF opened from the list is drawn by the explorer's own viewer (Android's WebView has none), and the page and its workers ask nothing of any address but the server's; "Open in…" hands the same bytes to another app | `PDF` step |
| A 3D model packed with Draco and a Lottie animation, opened from the list, ask nothing of any address but the server's | `PREVIEWS` step |
| Notifications in the release build (shrunk by R8): turned on in the settings, the app's process killed, a message encrypted by the test itself shows as a notification, a tap opens its file, turning it off tells the server | `PUSH` step |
| "Scan a code": the camera refused, a code that is not filex's, then one held before a stand-in camera connects an account once its number is chosen in the browser, also when the answer with the key is lost on the way; the heading is the code's address, not the name the server gives itself; a used, an expired and an older server's code, a server that sends the phone elsewhere, and the person's no, are each said; a code from the phone's own camera app is asked about before that server hears of it. The server's half is a stand-in (`scripts/lib/device-qr-server.mjs`) in front of the published one | `QR` step; reading a code from pictures: `tests/qr-connect.test.mjs` |
| The build without the camera backup: over the full one its settings no longer have it, and the package asks for no photo permission | `NO_BACKUP` step |
| A kept folder is a root of the Files app; the system file picker opens its files | `DocumentsProviderTest` |
| The whole server in the Files app: a folder nobody kept is listed, its files open and are saved, also through the system file picker; changed on both sides, both versions stay; a locked account shows nothing and leaves no fetched copy; turned off, only kept folders are shown; what an app did not finish never replaces the file; a refused save holds up no other; leave given before the update does not grow, and signing out takes it back; a viewer is offered no changes | `ServerFilesTest`, `SaveHandOverTest` |
| Two-way sync with the server: new, renamed and deleted files in the Files app reach the server, the server's changes reach the phone | `TwoWaySyncTest` |
| Two notification channels; a long sync shows its progress, without the folder's name on the lock screen | `NotificationsTest` |
| 25 deletions, or half a folder from 5 files, wait for the person; "bring back" restores, "delete there too" deletes; fewer go through | `DeleteGuardTest` |
| Each folder's own server key; removing the folder, or signing out, revokes it on the server; signed out with a changed file that is only here, it waits, and goes to the server only when the same person signs in | `FolderKeyTest`, `UploadTest` |
| Photos in the camera roll, and each new one, reach the server unchanged, also while the account is locked; a file of the same name stays; the backup's key cannot delete; saving the same folder again replaces a key the server ended; waiting for the charger and for a network that is not metered | `BackupTest` |
| Background uploads: a key of their own that goes when they are through, nothing overwritten, one lost file does not hold up the others, a place that holds no files is refused; a file whose key the server ended stays, is told of, and goes up with a new key once the account is open | `UploadTest` |
| Signing out while the server is still answering: a key made meanwhile for a folder, the camera backup or an upload is not kept and is ended on the server, also after signing in again; one account's slow sign-out holds up no other. The camera backup turned off while the server is away: the app says that its key is still valid there, and ends it once the server is back | `KeyRaceTest` |
| Notifications with a stand-in UnifiedPush app and server: the subscription, a message encrypted for the phone, one that is not is dropped, a locked account's says nothing of what, sign-out ends it, also while the server is still answering | `PushTest` |
| A locked account's folders leave the Files app when it is locked, when another account is opened, after five minutes in the background and after a restart, and keep syncing meanwhile | `LockTest`, `LockAfterRestartTest` |

Four more jobs run beside them:

- **`android-17-local-network`**: on an Android 17 emulator, the local network
  permission (`src/local-network.ts`, `LocalNetwork.kt`). Without it the app
  does not reach a server at home; it is asked after the app has said why, and
  never for an internet address; a refusal or a permission taken away says what
  to do and opens the settings; the camera backup and uploads stop, say so
  once and go on when it is back, or when the server is reached from another
  network.
- **`android-language`**: the app against a server with language packs: the
  file view, the app's own screens and its notifications speak the account's
  language, also without a network and on the lock; two accounts each keep their
  own, and no pack words the questions.
- **`android-oldest-server`**: the same tests against filex 0.54.0, the oldest
  server the app accepts. A release needs it too.
- **`android-screens`**: pictures of the app's own screens, light in English
  and dark in Turkish, kept as an artifact for two weeks. It is there to be
  looked at, not a gate.

It prints one line per step and per test class and `RESULT=pass` or
`RESULT=fail`; a skipped test counts as a failure. On a failure the run keeps
the screen, its UI tree, the device log and the server log as an artifact for
a week. To run it on your own emulator (API 36, with KVM):

```bash
sh scripts/ci/test-server.sh ./dt-server          # Docker; the admin password goes to ./dt-server/admin-password
sh scripts/ci/build-apks.sh ./dt-apks             # this commit and the previous release, with a throwaway key
node scripts/device-test.mjs --serial emulator-5554 \
  --server http://10.0.2.2:5212 --host-server http://127.0.0.1:5212 \
  --admin-email admin@example.org --admin-password-file ./dt-server/admin-password \
  --old-apk ./dt-apks/old-release.apk --apk ./dt-apks/new-release.apk \
  --debug-apk ./dt-apks/debug.apk --test-apk ./dt-apks/device-tests.apk --out ./dt-out
```

`--only DeleteGuardTest,LockTest` (step or class names) runs a part of it.

**The release gate.** Releases are signed on our build machine, never on
CI, and only from a commit that `scripts/release-gate.mjs` passes: it is on
`main`, and its latest `android-checks`, `android-device-tests`,
`android-oldest-server`, `android-17-local-network` and `android-language`
runs on GitHub concluded `success`, and the
privacy page the app opens is on the web. `scripts/build-android-container.sh --signing`
runs it first and builds nothing when it fails; there is no override. A copy
made with `git archive` carries its commit in `scripts/source-commit`.

## Acknowledgements

Thanks to Max Garmash ([@mgarmash](https://github.com/mgarmash)) for
[filex-android](https://github.com/mgarmash/filex-android) (MIT). Its native
Android pieces (sync engine, DocumentsProvider, background transfers,
UnifiedPush) are coming into this app in phase 2, see
[#1](https://github.com/BRF-Tech/filex-mobile/issues/1). The first ones, the
API client, the sync engine and their storage, are in
[`android/core`](android/core/NOTICE) with its copyright notice; the Files
app provider and the sync scheduling are adapted from it in
`android/app/src/main/java/sh/brf/filex/sync`.

## License

MIT, like filex: see [LICENSE](LICENSE).
