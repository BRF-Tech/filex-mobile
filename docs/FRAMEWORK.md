# Choosing the mobile framework

*Researched 2026-12-09. Every fact carries its source and date at the bottom;
"accessed" means the page carries no date of its own and was read on
2026-12-09. Star counts were read the same day.*

## Verdict

**Capacitor 9**, with the native pieces written as local Swift and Kotlin
plugins and app extensions in the committed `ios/` and `android/` projects.

1. **It runs the explorer as it is.** filex has one interface, the
   `<filex-explorer>` web component from `@brftech/filex`, which the web app,
   the desktop app and every embed already run. Capacitor puts that exact
   bundle in the system WebView. Flutter, React Native, Kotlin/Compose
   Multiplatform, NativeScript-Vue and Lynx would each need the interface
   written a second time, which is the one thing filex's "one interface on
   every surface" rule forbids.
2. **No framework writes the hard parts for us.** The iOS File Provider
   extension, the PhotoKit background upload extension, the Android
   DocumentsProvider and UnifiedPush have no maintained plugin anywhere.
   That code is Swift and Kotlin whichever framework is chosen; the
   framework only decides where it lives. Capacitor treats the native
   projects as source that is committed and edited [6], so extension
   targets live in `ios/` with no generator to fight.
3. **The rest has current plugins.** Share target, background upload,
   biometrics and photo-library plugins were all republished for Capacitor 9
   on 2026-12-01 [23].
4. **The shell is small.** The PoC's own code is about 1,300 lines of
   TypeScript, Java, Swift, CSS and HTML, comments included, around the
   unchanged explorer.
5. **The house already runs it.** One of our own internal apps is a
   Capacitor app with a native plugin and a signed APK, in use since
   2026-09-11.

Capacitor 9.0.0 shipped on 2026-11-30, 9.1.1 on 2026-12-07 (npm). It needs
Node 24, builds against Android API 37 (minSdk 26, AGP 9.4.1) and iOS 16+
with Xcode 27; Swift Package Manager is the default (CocoaPods trunk went
read-only on 2026-12-02) [5]. iOS 16 as the floor matches the replicated
File Provider extension, which needs iOS 16 [18].

## The comparison

"Own" = native code we write. ★ = GitHub stars on 2026-12-09.

| | Vue UI | Camera-roll backup | Share target | Files app | Background upload | Biometrics | Push without FCM | Guideline 4.2 risk | One-person upkeep | License | Community |
|---|---|---|---|---|---|---|---|---|---|---|---|
| **Capacitor 9** | as is | own (+ capgo photo-library to list) | plugin + Xcode target | own | iOS plugin, Android own | plugin | own (wrap the connector) | medium; low with the native features | low-medium | MIT | 17.3k★, 9.1.1 on 2026-12-07 |
| **Tauri 2** | as is | own | community plugin, one release | own | own | official plugin | own | as Capacitor | high (`gen/` regenerated, Rust) | MIT/Apache-2.0 | 113.7k★ (mostly desktop), 2.13.0 on 2026-11-28 |
| **React Native / Expo** | only inside a WebView, else rewrite | libraries + own | expo-share-intent 9.0.0 | iOS via expo-apple-targets, Android own | unverified | unverified | expo-unified-push 0.6.0 (Android) | low | medium-high | MIT | RN 127k★, Expo 54.1k★, SDK 58 on 2026-10-15 |
| **Flutter** | rewrite in Dart | photo_manager + background_downloader | receive_sharing_intent + Xcode target | own | background_downloader (URLSession / WorkManager) | unverified | unifiedpush 6.2.1 | low | medium | BSD-3 | 181.7k★, 3.50 on 2026-11-11 |
| **Kotlin / Compose Multiplatform** | rewrite | own | own | own | own | own | connector, native | low | high | Apache-2.0 | 19.5k★, iOS stable since 1.8.0 (May 2025) |
| **.NET MAUI 11** | HybridWebView can host it | own (C#) | own | own | own | unverified | own (bind the AAR) | medium | high | MIT | 23.3k★, .NET 11 STS 2026-11-10 |
| **NativeScript-Vue** | Vue syntax, no DOM: rewrite | own | unverified | own | own | unverified | own | low-medium | high | MIT | 25.7k★, NativeScript 9 |

Not suitable at all:

- **Hotwire Native** (iOS 1.3.0, 2026-07-07) is built for server-rendered
  Turbo pages, not a single-page app [55].
- **Ionic Portals**: new sales stopped in February 2025 [7].
- **Lynx / Vue Lynx** renders native elements, not a DOM: a rewrite [56].
- **Trusted Web Activity / PWABuilder**: TWA is Android-only and has no
  native code to give us the Files app or background backup; on iOS a
  PWABuilder package is a WKWebView wrapper with nothing over Capacitor.

### Why not Tauri 2

It is the one serious alternative and could one day replace Electron too.
On mobile today it has no official push, share-target or background plugin
[36]; the only share-target plugin had one release (2025-12-24) [38] and has
you edit `src-tauri/gen/apple`, a directory Tauri's own 2.5.0 notes fix a bug
in by deleting and regenerating it [37]. Extension targets would sit in a
directory the toolchain considers disposable, and Rust becomes a third
language in a one-person project.

### Why not Flutter

The strongest ecosystem for exactly these features (Immich and Ente are
Flutter), but the interface would be written again in Dart, and every
improvement to the explorer would have to be made twice.

## Capacitor plugins we will use or study

Dates from deps.dev [53].

| Need | Plugin | Latest | Verdict |
|---|---|---|---|
| Receive shares | `@capgo/capacitor-share-target` | 9.0.0, 2026-12-01; 20★; MPL-2.0 / MIT on different pages | Study. The PoC's own 150-line Android code does the Android half; iOS needs a Share Extension target and an App Group either way. |
| Background upload | `@capgo/capacitor-uploader` | 9.0.0, 2026-12-01; 30★; MPL-2.0 | iOS half is a background URLSession, usable. Android half is `net.gotev:uploadservice` (a service with a notification), which cannot start from the background on Android 12+ [25]: fine for uploads a person starts, not for automatic backup. |
| Biometrics + keychain | `@capgo/capacitor-native-biometric` | 9.0.0, 2026-12-01; 87★ | Candidate for the lock. The PoC already keeps the token in the Keystore / Keychain itself. |
| Photo library listing | `@capgo/capacitor-photo-library` | 9.0.0, 2026-12-01; 12★ | Candidate for the backup's listing on both platforms (`@capacitor-community/media` lists on iOS only). |
| Sign-in browser | `@capacitor/browser` | 9.0.2 | Used in the PoC. On iOS it is SFSafariViewController; ASWebAuthenticationSession (which captures `filex://` itself) is a small local plugin to write. Later: Android opens the Custom Tab itself too (`FilexNativePlugin.openAuth`), because 9.0.2 starts its own activity before it sets the listener that activity reads and can open nothing. |
| Push | `@capacitor/push-notifications` | - | iOS APNs token only. Android uses FCM, which we do not ship: wrap `org.unifiedpush.android:connector` 3.3.6 (2026-11-19) ourselves. |
| File Provider, DocumentsProvider, PhotoKit upload extension | none | - | Written by us. |

`@capacitor/background-runner` (4.1.0) runs a JS sandbox for about 30
seconds without file or photo APIs: not usable for backup.

## Platform facts that shape the native work

- **iOS camera-roll backup.** iOS 26.1 added a PhotoKit background upload
  extension (`PHBackgroundResourceUploadExtension`), already deprecated in
  iOS 27 for `PHBackgroundResourceUploadJobExtension` [15]. The system
  schedules the uploads itself, which is what lets a third-party app back up
  like iCloud Photos does. ⚠ It speaks the IETF resumable-upload draft
  (`OPTIONS` answered with `Upload-Limit`, a `104` informational response),
  which filex's staged upload protocol does not: **the server needs that
  door before iOS background backup can exist.** The auth header is fixed
  when a job is created. Forum reports (not confirmed by Apple) say the
  extension is not scheduled while iCloud Photos is on [16].
- **iOS "Back up now".** `BGContinuedProcessingTask` (iOS 26) starts in the
  foreground, shows progress the person can cancel and keeps running after
  the app is left [17].
- **Android.** With target API 35+, a `dataSync` foreground service gets 6
  hours per 24 hours and cannot start at boot [11][12]. User-initiated data
  transfer jobs (API 34+) must be scheduled while the app is visible [13]. So:
  periodic WorkManager work for automatic backup, a user-initiated job for
  uploads a person starts. Google Play's foreground-service declaration also
  refuses a video showing fully automatic backup under `dataSync` (see
  PLAN.md).

## Guideline 4.2 and WebView apps

App Store Review Guideline 4.2 [8]: *"Your app should include features,
content, and UI that elevate it beyond a repackaged website. If your app is
not particularly useful, unique, or 'app-like,' it doesn't belong on the App
Store."* 4.2.2: *"Other than catalogs, apps shouldn't primarily be marketing
materials, advertisements, web clippings, content aggregators, or a
collection of links."*

What happens to WebView apps is uneven. A Capacitor app with location, the
share sheet and the clipboard was rejected again in January 2026, the
reviewer saying such features "alone are not robust enough" [19]; another
app listing seven native features got the same 4.2.2 template twice (June
2026) [20]. The framework is not what decides it: the same risk applies to
Tauri and MAUI, and is lower for Flutter, React Native and KMP only because
those are not WebViews.

How filex answers it:

- The features are **system integration a website cannot have**: a Share
  Extension, a location in the Files app, camera-roll backup in the
  background, Face ID / Touch ID lock and push. Nextcloud and ownCloud ship
  the same set natively and are on the App Store.
- **The packaged explorer is now the backup.** The server site opens separately
  without the bridge. This does not guarantee store eligibility under 2.5.2
  or 4.2 (PLAN.md →
  "Which explorer the app runs").
- **The first App Store submission waits for the native features.** A shell
  with share target and Keychain alone is a TestFlight build, not an App
  Store one.
- App Review notes name each native feature with steps to try it, and give a
  demo server and account (guideline 2.1).

## Reference apps

- **Immich** (Flutter, 121.1k★): background backup (WorkManager on Android,
  background transfer on iOS, per third-party docs [58]); requests to adopt
  the iOS 26.1 upload extension were closed without a change [57]. On
  F-Droid [59].
- **Nextcloud** (native Kotlin / Swift): Instant Upload and a Files-app File
  Provider; F-Droid 35.1.0 (2026-11-23) [59][60].
- **ownCloud** (native): File Provider documented by the vendor [61]; on
  F-Droid.
- **Seafile** (native): iOS File Provider per a forum post [62]; Seadroid on
  F-Droid.
- **Ente Photos** (Flutter): background uploads; on F-Droid (flagged
  NonFreeNet).

## Not verified

- That `cap sync` leaves added extension targets alone (it follows from the
  "source artifacts" stance; to be confirmed on the first Mac build).
- Expo and MAUI library details; whether nativescript-vue 3 is final;
  Immich's exact iOS mechanism; Seafile's File Provider; the capgo
  share-target license.

## Sources

Accessed 2026-12-09 unless a date is given.

1. https://ionic.io/blog/announcing-capacitor-8 (2025-12-08)
2. https://capacitorjs.com/docs/updating/8-0
3. https://ionic.io/blog/capacitor-8-5-released (2026-07-31)
4. https://github.com/ionic-team/capacitor/releases
5. https://capacitorjs.com/docs/updating/9-0 ; https://capacitorjs.com/docs/ios/custom-code
6. https://github.com/ionic-team/capacitor
7. https://ionic.io/blog/?p=6282 (2025-02-11)
8. https://developer.apple.com/app-store/review/guidelines/
9. https://developer.apple.com/news/upcoming-requirements/?id=04282026a
10. https://developer.android.com/google/play/requirements/target-sdk
11. https://developer.android.com/about/versions/15/behavior-changes-15
12. https://developer.android.com/develop/background-work/services/fgs/service-types
13. https://developer.android.com/develop/background-work/background-tasks/uidt
14. https://developer.android.com/about/versions/16/behavior-changes-all
15. https://developer.apple.com/documentation/photokit/uploading-asset-resources-in-the-background
16. https://developer.apple.com/forums/thread/822256 ; https://origin-devforums.apple.com/forums/thread/819034
17. https://developer.apple.com/documentation/backgroundtasks/bgcontinuedprocessingtask
18. https://developer.apple.com/documentation/fileprovider/replicated-file-provider-extension
19. https://developer.apple.com/forums/thread/812889 (2026-01)
20. https://developer.apple.com/forums/thread/835821 (2026-06)
21. https://developer.apple.com/forums/thread/806726 (2025-11)
22. https://forum.ionicframework.com/t/apple-4-2-minimum-functionality/189688
23. https://github.com/Cap-go/capacitor-share-target ; https://github.com/Cap-go/capacitor-uploader ; https://github.com/Cap-go/capacitor-native-biometric ; https://github.com/Cap-go/capacitor-photo-library
24. https://github.com/Cap-go/capacitor-uploader/blob/main/android/build.gradle
25. https://github.com/gotev/android-upload-service
26. https://github.com/capacitor-community/media
27. https://github.com/aparajita/capacitor-biometric-auth ; https://github.com/aparajita/capacitor-secure-storage
28. https://github.com/carsten-klaffke/send-intent
29. https://capacitorjs.com/docs/apis/browser
30. https://capawesome.io/plugins/oauth/
31. https://capacitorjs.com/docs/apis/push-notifications
32. https://capacitorjs.com/docs/apis/background-runner
33. https://unifiedpush.org/developers/implementations/
34. https://github.com/tauri-apps/tauri/releases
35. https://github.com/tauri-apps/tauri
36. https://v2.tauri.app/plugin/
37. https://v2.tauri.app/release/tauri-cli/v2.5.0/
38. https://docs.rs/crate/tauri-plugin-mobile-sharetarget/latest
39. https://expo.dev/changelog/sdk-58 (2026-10-15)
40. https://reactnative.dev/blog/2025/10/08/react-native-0.82
41. https://docs.expo.dev/workflow/continuous-native-generation
42. https://github.com/EvanBacon/expo-apple-targets ; https://github.com/achorein/expo-share-intent ; https://www.npmjs.com/package/expo-unified-push
43. https://docs.flutter.dev/release/whats-new (3.50, 2026-11-11)
44. https://github.com/flutter/flutter
45. https://docs.flutter.dev/platform-integration/ios/app-extensions
46. https://pub.dev/packages/background_downloader
47. https://pub.dev/packages/unifiedpush ; https://pub.dev/packages/receive_sharing_intent ; https://pub.dev/packages/photo_manager
48. https://github.com/JetBrains/compose-multiplatform
49. https://blog.jetbrains.com/kotlin/2025/05/compose-multiplatform-1-8-0-released-compose-multiplatform-for-ios-is-stable-and-production-ready/ ; https://blog.jetbrains.com/kotlin/2026/05/compose-multiplatform-1-11-0
50. https://learn.microsoft.com/en-us/dotnet/maui/whats-new/dotnet-11 ; https://infoq.com/news/2026/11/dotnet-11-release
51. https://learn.microsoft.com/en-us/dotnet/maui/user-interface/controls/hybridwebview (2026-07-16)
52. https://blog.nativescript.org/nativescript-9-announcement/ ; https://github.com/NativeScript/NativeScript
53. https://api.deps.dev/v3/systems/npm/packages/
54. https://f-droid.org/docs/Inclusion_Policy/
55. https://native.hotwired.dev/
56. https://vue.lynxjs.org/guide/introduction
57. https://github.com/immich-app/immich/discussions/23358 (2025-10-29) ; https://github.com/immich-app/immich/discussions/23583 (2025-11-04)
58. https://deepwiki.com/immich-app/immich/4.5-mobile-backup (third party)
59. https://f-droid.org/en/packages/app.alextran.immich/ ; https://f-droid.org/en/packages/com.nextcloud.client/ ; https://f-droid.org/en/packages/com.owncloud.android/ ; https://f-droid.org/en/packages/com.seafile.seadroid2/ ; https://f-droid.org/en/packages/io.ente.photos.fdroid/
60. https://github.com/nextcloud/ios
61. https://doc.owncloud.com/ios-app/files_integration.html
62. https://forum.seafile.com/t/ios-files-app-integration-problem/24176
