<img src="public/logo.png" alt="filex logo" width="72">

# filex for Android and iOS

**Status: beta in preparation** (`0.2.0-beta.1`). Not in any store yet. The
first Android beta goes to testers through a closed link; the open beta
follows on GitHub Releases, for [Obtainium](https://obtainium.imranr.dev/).
Android comes first; iOS work starts after the Android open beta
([PLAN.md → Phases and dates](docs/PLAN.md#4-phases-and-dates)).

The [filex](https://github.com/BRF-Tech/filex) file manager on a phone, built
around your server's own web interface in an isolated view. The bundled
`<filex-explorer>` is a fallback for device integration and unavailable sites.
The two sessions are independent. It answers
[Discussion #119](https://github.com/BRF-Tech/filex/discussions/119).

| | Android | iOS |
|---|---|---|
| Browse, preview, upload, share links (the explorer) | ✅ PoC | project generated, not compiled |
| Sign in through your server's own page (OIDC, passkeys, MFA) | ✅ PoC | written |
| Token in the Keystore / Keychain, never in web storage | ✅ PoC | written, not compiled |
| "Share to filex" from any app | ✅ PoC | needs a Share Extension target |
| Download (the system's save dialog), open in another app, share a file | ✅ | not yet |
| Lock with fingerprint, face or the screen lock (asks again after 5 minutes away) | ✅ | not yet |
| Sign out revokes the phone's key on the server (servers that offer it) | ✅ | not yet |
| Camera-roll backup in the background | planned | planned |
| filex in the phone's Files app | planned | planned |
| Uploads that continue in the background | planned | planned |
| Push notifications (no Firebase) | planned (UnifiedPush) | planned (APNs, encrypted end to end, through a relay that keeps nothing) |

**What the app sends, and to whom:** only to the filex server you sign in to.
No analytics, no crash reports to us, no Firebase or Google Play Services
([PLAN.md → Privacy rule](docs/PLAN.md#privacy-rule)).

- [docs/PLAN.md](docs/PLAN.md) - architecture, phases and dates, Google Play
  and App Store plan, the iOS build environment, versions and rollback, the
  owner's decisions and the human steps.
- [docs/FRAMEWORK.md](docs/FRAMEWORK.md) - why Capacitor, against Tauri 2,
  React Native / Expo, Flutter, Kotlin Multiplatform, .NET MAUI and others.

## Layout

| Path | Role |
|---|---|
| `src/main.ts` | The shell: connect screen, sign-in wait, signed-out screen, then the explorer full screen |
| `src/signin.ts` | Browser sign-in (PKCE + `filex://auth` deep link or a typed code) - the desktop app's flow |
| `src/server-url.ts` | Server addresses, sub-path aware (a port of the desktop's `server-url.ts`) |
| `src/server-version.ts` | The minimum filex server version and the check against `/api/files/capabilities` |
| `src/account.ts` | The account; its token goes only to the native keystore |
| `src/share.ts` | Files shared from other apps, handed to the explorer's own upload |
| `src/save.ts` | The explorer's Download: the system's save dialog behind `showSaveFilePicker`, and the server's download links |
| `src/revoke.ts` | Sign out: revokes the phone's key on the server when the server can |
| `src/offline.ts` | Open in another app, share, offline copies |
| `src/native.ts` | The one native bridge (`FilexNative`) |
| `scripts/copy-explorer.mjs` | Copies the published explorer into `public/explorer/`, byte for byte |
| `scripts/build-android.sh` | The whole Android build and check, in order (below) |
| `scripts/build-android-container.sh` | The same in two throwaway containers with memory and CPU limits |
| `scripts/smoke-android.mjs` | Smoke run on an emulator or a phone over adb: install, sign in, list, upload a shared file |
| `scripts/make-icons.py` | Makes the launcher, themed, legacy and iOS icons and the Connect screen mark from the filex icon (`desktop/build/icon.png` in the filex repository); needs Pillow |
| `android/app/src/main/java/sh/brf/filex/FilexNativePlugin.java` | Share target, Keystore token store and lock, save dialog, open in / share |
| `ios/App/App/CapacitorView.swift` | Keychain token store, plugin registration (not compiled yet) |

## Build

Node 24 (Capacitor 9's CLI), JDK 21 and the Android SDK (API 37) for Android;
macOS with Xcode 27 for iOS.

```bash
npm install
npm run build                 # copy the explorer, build the shell
npx cap sync                  # web assets + plugins into android/ and ios/
cd android && ./gradlew assembleDebug    # app/build/outputs/apk/debug/app-debug.apk
```

On iOS: `npx cap open ios`, then build in Xcode.

Everything the Android release gate runs, in order (npm ci, typecheck, Node
tests, web build, `cap sync android`, then Gradle's unit tests, lint, debug
APK, release APK and release bundle (AAB, for Google Play)), with each step's
exit code and time, the unit-test and lint counts, and the APKs' and the
bundle's sizes and SHA-256:

```bash
scripts/build-android.sh                 # node and gradle phases on this machine
scripts/build-android-container.sh \
  --android-image <image with JDK 21 and the Android SDK> \
  --cache ~/.cache/filex-mobile --out ./build-out \
  --bundletool bundletool-all.jar    # or in containers; the jar checks the bundle
```

The release APK and bundle are unsigned unless signing is asked for: `FILEX_SIGNING=direct`
(or `upload`) and the variables `android/app/build.gradle` reads
(`FILEX_DIRECT_KEYSTORE_FILE`, `_KEYSTORE_PASSWORD`, `_KEY_ALIAS`,
`_KEY_PASSWORD`). No script creates a key.

## Versions

`package.json`'s `version` is the app's version, and the only place it is
written. Android's `versionName` is that string; `versionCode` is computed from
it: `((major × 100 + minor) × 100 + patch) × 1000 + stage`, where `stage` is
`100 + N` for `-alpha.N`, `200 + N` for `-beta.N`, `300 + N` for `-rc.N` and
`999` for the release (`0.2.0-beta.1` → `200201`, `0.2.0` → `200999`). Other
forms fail the build. To release, change the version with
`npm version <version> --no-git-tag-version`, commit, and tag `v<version>`
([PLAN.md → Versions](docs/PLAN.md#9-versions-and-the-filex-release-process)).

The app needs a filex server of **0.54.0 or later** and says so on connect
when the server is older.

Every release APK is signed with the same key; its certificate's SHA-256 is
`E4:37:1F:8E:E3:D3:C2:B6:87:0C:59:E3:99:C2:94:4B:3D:C2:3C:0A:F4:45:15:E6:D8:1A:6E:87:33:EB:53:07`
([docs/store → Signing certificate](docs/store/README.md#signing-certificate)).

## Smoke run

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
from whatever the app opens (Connect, or the saved account's file view, from
whose menu it goes to Connect); it refuses to sign in to an address and email
the device already has saved, as that would replace the account and its lock.
A locked account stops it at LAUNCH: unlock it by hand first. On a phone it types one character at a time (a phone's keyboard drops
characters from a longer string), reads the sign-in fields back before it
sends them, skips the explorer's first-run tour and answers "no" when the
phone's autofill service offers to keep the test sign-in. With `--out` it
saves a screenshot per step from LAUNCH on, once the app is in front.

## Try it

1. Install the debug APK and open it.
2. Enter the server address and choose **Open server interface**. Sign
   in directly on the site. Close and reopen for a fresh server version; finish
   transfers first. Closing does not revoke sessions on the server.
3. For offline files, device sharing or an incompatible site, choose **Add
   the account to this phone** (tick the lock box for fingerprint, face or
   the screen lock). The sign-in happens in the system browser (use the
   displayed code if automatic return fails); the account then opens in the
   bundled explorer. Saved accounts are listed at the top of Connect.
4. The next start opens the account used last, behind its lock when it has
   one. The menu (⋮) in the top bar has **Offline files**, **Switch or add
   account** and **Sign out**.
5. With the account open, share a photo to **filex**, select the folder and
   tap **Upload here**. Web sessions never receive shared files.
6. Select one file: the bar under the list has **Open in…**, **Share…** and
   **Save offline**; the explorer's own **Download** opens the system's save
   dialog. **Back** closes what is open, then goes up a folder, then leaves
   the app. **Sign out** revokes the phone's key on servers that offer it
   (filex 0.70 and later); on older ones it says to remove the key under API
   keys on the server.

Addresses: a bare address goes over https. On this phone or a private
network (`localhost`, `127.x`, `10.x`, `172.16-31.x`, `192.168.x`, a `.local`
name) the app then tries plain http, and accepts a typed `http://`; a public
name only ever goes over https. On Android plain http reaches only a server on
the phone itself for now: the system allows cleartext only to `localhost` and
`127.0.0.1`, and the app's own `https://localhost` page treats a private
address over http as mixed content. A server on the local network needs https,
with its CA installed on the phone when it is a private one.

The PoC was built with and measured against a filex **0.66.0** server; the
backup explorer is now 0.68.2. How servers between 0.54.0 and 0.66.0 behave
with it is not measured yet
([PLAN.md → Which explorer the app runs](docs/PLAN.md#which-explorer-the-app-runs)).

## License

MIT, like filex: see [LICENSE](LICENSE).
