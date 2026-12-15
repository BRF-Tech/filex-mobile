<img src="public/logo.png" alt="filex logo" width="72">

# filex for Android and iOS

**Status: proof of concept.** Not in any store and no release yet. Android
comes first; iOS work starts when the Android beta goes out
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
| Camera-roll backup in the background | planned | planned |
| filex in the phone's Files app | planned | planned |
| Uploads that continue in the background | planned | planned |
| Fingerprint / face unlock | planned | planned |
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
| `src/account.ts` | The account; its token goes only to the native keystore |
| `src/share.ts` | Files shared from other apps, handed to the explorer's own upload |
| `src/native.ts` | The one native bridge (`FilexNative`) |
| `scripts/copy-explorer.mjs` | Copies the published explorer into `public/explorer/`, byte for byte |
| `android/app/src/main/java/sh/brf/filex/FilexNativePlugin.java` | Share target + Keystore token store |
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

## Try it

1. Install the debug APK and open it.
2. Enter the HTTPS server address and choose **Open server interface**. Sign
   in directly on the site. Close and reopen for a fresh server version; finish
   transfers first. Closing does not revoke sessions on the server.
3. For offline files, device sharing or an incompatible site, expand **Backup
   explorer**. Select a saved account or pair separately via the system browser
   (use the displayed code if automatic return fails). Loopback development
   via `http://localhost` is backup-only.
4. With the backup explorer open, share a photo to **filex**, select the
   folder and tap **Upload here**. Web sessions never receive shared files.

Original PoC: Built with and measured against a filex **0.66.0** server. How an older or
newer server behaves with the bundled explorer is not measured yet
([PLAN.md → Which explorer the app runs](docs/PLAN.md#which-explorer-the-app-runs)).

## License

MIT, like filex: see [LICENSE](LICENSE).
