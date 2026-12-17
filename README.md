<img src="public/logo.png" alt="filex logo" width="72">

# filex for Android

Your own [filex](https://github.com/BRF-Tech/filex) server on your phone.
Open your server's web interface in an app of its own, or add the account to
the phone and get what a browser tab cannot do: a lock with fingerprint or
face, files kept offline, "Share to filex" from any app, and "Open in…" for
your files.

> **Beta.** This is `0.2.0-beta.1`, the first public build. It works for
> daily use against a filex server, and it changes between betas. Every beta
> and every later release is signed with the same key, so updates install over
> each other without losing your accounts. iOS follows after the Android beta.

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

- **Two ways in.** *Open server interface* shows your server's own site, with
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
- **Share to filex** from any app, then pick the folder and upload.
- **Open in…**, **Share…** and **Download** (the system's save dialog) for a
  selected file.
- **Sign out** removes the account from the phone and revokes its key on the
  server, on servers that offer it.
- The file view is filex's own explorer, the same one as on the web and in the
  desktop app, light and dark.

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
2. The menu (⋮) in the top bar has **Offline files**, **Switch or add
   account** and **Sign out**.
3. Select one file: the bar under the list has **Open in…**, **Share…** and
   **Save offline**. Select one folder: **Keep on phone**. Kept folders are
   listed under **Offline files** with their state, **Sync now** and
   **Remove**, and appear in the Files app.
4. To upload from another app, share the file to **filex**, open the folder
   and tap **Upload here**.
5. **Back** closes what is open, then goes up a folder, then leaves the app.

## Feedback and contributing

Bug reports and ideas are welcome in
[issues](https://github.com/BRF-Tech/filex-mobile/issues). For a security
problem, please do not open an issue: see [SECURITY.md](SECURITY.md).
Pull requests are welcome too; for anything larger than a fix, open an issue
first so we can agree on the shape. Questions about filex itself go to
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
| `src/signin.ts` | Browser sign-in (PKCE + `filex://auth` deep link or a typed code), the desktop app's flow |
| `src/server-url.ts` | Server addresses, sub-path aware (a port of the desktop's `server-url.ts`) |
| `src/server-version.ts` | The minimum filex server version and the check against `/api/files/capabilities` |
| `src/account.ts` | The account; its token goes only to the native keystore |
| `src/share.ts` | Files shared from other apps, handed to the explorer's own upload |
| `src/save.ts` | The explorer's Download: the system's save dialog behind `showSaveFilePicker`, and the server's download links |
| `src/revoke.ts` | Sign out: revokes the phone's key on the server when the server can |
| `src/offline.ts` | Open in another app, share, offline copies, kept folders |
| `src/theme.ts` | Light and dark, from the phone's setting, for the shell and the system bars |
| `src/native.ts` | The one native bridge (`FilexNative`) |
| `scripts/copy-explorer.mjs` | Copies the published explorer into `public/explorer/`, byte for byte |
| `scripts/build-android.sh` | The whole Android build and check, in order (below) |
| `scripts/build-android-container.sh` | The same in two throwaway containers with memory and CPU limits |
| `scripts/smoke-android.mjs` | Smoke run on an emulator or a phone over adb: install, sign in, list, upload a shared file |
| `scripts/look-android.mjs` | Screenshots of every screen of the shell on an emulator, for review |
| `scripts/make-icons.py` | Makes the launcher, themed, legacy and iOS icons and the Connect screen mark from the filex icon (`desktop/build/icon.png` in the filex repository); needs Pillow |
| `android/app/src/main/java/sh/brf/filex/FilexNativePlugin.java` | Share target, Keystore token store and lock, save dialog, open in / share, kept folders |
| `android/app/src/main/java/sh/brf/filex/sync/` | Kept folders: each folder's own server key, the background sync (WorkManager), the Files app provider, the deletion hold, notifications |
| `android/core/` | Kotlin modules from [filex-android](https://github.com/mgarmash/filex-android): `model`, `api` (the server's REST client), `sync` (the two-way sync engine), `data` (accounts, pins and sync state in Room). MIT, their own [LICENSE](android/core/LICENSE) and [NOTICE](android/core/NOTICE) |
| `ios/App/App/` | The iOS project: Keychain token store and the native plugin (not compiled yet) |

### Build

Node 24 (Capacitor 9's CLI), JDK 21 and the Android SDK (API 37) for Android;
macOS with Xcode 27 for iOS.

```bash
npm install
npm run build                 # copy the explorer, build the shell
npx cap sync                  # web assets + plugins into android/ and ios/
cd android && ./gradlew assembleDebug    # app/build/outputs/apk/debug/app-debug.apk
```

Everything the Android release gate runs, in order (npm ci, typecheck, Node
tests, web build, `cap sync android`, then Gradle's unit tests of the app and
of `android/core`, lint, debug APK, release APK and release bundle), with each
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
`_KEYSTORE_PASSWORD`, `_KEY_ALIAS`, `_KEY_PASSWORD`). No script creates a key.

### Versions

`package.json`'s `version` is the app's version, and the only place it is
written. Android's `versionName` is that string; `versionCode` is computed from
it: `((major × 100 + minor) × 100 + patch) × 1000 + stage`, where `stage` is
`100 + N` for `-alpha.N`, `200 + N` for `-beta.N`, `300 + N` for `-rc.N` and
`999` for the release (`0.2.0-beta.1` → `200201`, `0.2.0` → `200999`). Other
forms fail the build. To release, change the version with
`npm version <version> --no-git-tag-version`, commit, and tag `v<version>`
([PLAN.md → Versions](docs/PLAN.md#9-versions-and-the-filex-release-process)).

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
