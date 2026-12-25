# Store forms: answers to give

Drafts for the owner to check and submit. Official pages read again on
2026-12-24, each named where its rule is used. **Every answer describes the
build being submitted**: compare it with that build's manifest and privacy
manifest first. The Google Play part describes the first release after
0.2.0-beta.2, which adds the camera backup and notifications.

## Needed in the build

**The app's own copy of pdf.js's worker.** In 0.2.0-beta.1 and beta.2 a page
that draws a PDF (signing) takes it from `cdn.jsdelivr.net`, so "nothing to a third party" is not
true of them, and Apple 2.5.2 forbids running a downloaded script. The camera
backup's branch put the worker in the package, with a test that drawing a
PDF asks no other address. Submit only a build that has it, to either store.

**The privacy policy inside the app.** Google's
[User Data policy](https://support.google.com/googleplay/android-developer/answer/10144311)
wants the policy's link in Play Console **and** in the app. "Privacy policy" on
the Connect screen (`#privacy` in `index.html`) opens
https://docs.filex.sh/MOBILE-PRIVACY. 0.2.0-beta.2 does not have it. The page
has to be live before a build with the link is released.

**Local network, done.** On Android 17 the system blocks
[every connection to a local address](https://developer.android.com/privacy-and-security/local-network-permission)
of an app that targets API 37, until the person allows `ACCESS_LOCAL_NETWORK`.
The app asks for it right before it connects, after saying why, and only when
the server is on the local network: a server on the internet is never followed
by the question. `scripts/local-network-test.mjs` runs it on an Android 17
emulator. Submit only a build that asks; its declaration is
[below](#permissions).

## Two builds

The same app, package name and signature (decided 2026-12-23):

| | Full | Without the camera backup |
| --- | --- | --- |
| Where | GitHub Releases, F-Droid; Play first | Play, only if Google refuses the photo and video declaration |
| Built with | `gradlew bundleRelease` | the same with `-PcameraBackup=false` |
| Version code | even | the full one's plus 1 |
| Photo and video permissions, `ACCESS_MEDIA_LOCATION` | yes | none in the merged manifest. `scripts/build-android.sh` builds both and checks both APKs and both bundles on every push (`PERMISSIONS=full`, `=without`, each against its whole list of permissions) |
| Declaration | the one below | none |
| Listing | `fastlane/metadata/android` | `node scripts/store/check.mjs --without-camera-backup OUT` makes it: no "BACK UP YOUR PHOTOS", no camera backup screenshot |
| Data safety | **No**; fallback as below | **No**; Photos and videos leaves the fallback list |
| Review note | with the backup step | without it |

1. Submit the full build with the declaration and the video.
2. If Google refuses: read the reason, answer once if it is a misunderstanding.
3. Otherwise upload the other build **on every active track**, so no active
   release asks for the permissions, and change the listing, screenshots and
   review note with it. Play does not take a version code twice: the second
   build needs a higher one than the refused upload.
4. The listing then says nothing about the backup, nor that another version has
   it.

## Google Play

### Data safety

| Question | Answer |
| --- | --- |
| Does your app collect or share any of the required user data types? | **No** (decided) |
| Privacy policy | https://docs.filex.sh/MOBILE-PRIVACY ([text](privacy-page.md)), once it is live |

What this rests on: files, the account's name and its key go only to the server
the person typed in, which we do not run and cannot reach.

**The risk in it.** [Google's page](https://support.google.com/googleplay/android-developer/answer/10787469)
says "collect" means "transmitting data from your app off a user's device",
"irrespective of whether data is transmitted to you or a third-party server",
and does not name self-hosted servers. Similar apps answer both ways
(their Play pages, 2026-12-24): Nextcloud and Jellyfin "No data collected";
Immich declares photos, videos and device IDs, ownCloud also shares. If Google
disagrees, or the owner prefers the letter of the page, answer **Yes** and give
these:

| Data type | Collected | Shared | Ephemeral | Required or optional | Purpose |
| --- | --- | --- | --- | --- | --- |
| Files and docs | Yes | No | No | Optional | App functionality |
| Photos, Videos *(full build: the backup; both builds: uploads a person starts)* | Yes | No | No | Optional | App functionality |
| User IDs (the account's name on the server) | Yes | No | No | Required | App functionality, Account management |
| Device or other IDs (the address the UnifiedPush app gives for this phone) | Yes | No | No | Optional | App functionality |

| Security practice | Answer |
| --- | --- |
| Encrypted in transit? | **No**: a person may choose plain http for a server at home |
| Account creation | The app does not let people create an account |
| Can people ask for their data to be deleted? | No: we hold none. The server's owner deletes accounts and files |

#### The proof behind the answers

| Claim | Where to see it |
| --- | --- |
| No Firebase, Google Play Services, analytics or crash service | `scripts/build-android.sh` lists every library of the release build (`LIBRARY`) and fails on one (`LIBRARIES_EXIT=0`); `android/app/build.gradle`, `package.json` |
| The explorer asks no address but the server's | `tests/explorer-addresses.test.mjs` |
| The server is the one the person types | `src/signin.ts`, `src/main.ts`; no address of ours is in either |
| Keys are in the Android Keystore | `android/app/src/main/java/sh/brf/filex/` (the vault and the sync key), [PRIVACY.md](../../PRIVACY.md) |
| Signing out revokes the key | `src/main.ts`, tested on an emulator (`scripts/device-test.mjs`) |
| Native libraries fit 16 KB memory pages, which Play asks of every upload | `PAGE_SIZE_EXIT=0` in the same script: each library's own segments, in the APKs and the bundles, and its place in the APKs |
| No foreground service | `android/app/src/main/AndroidManifest.xml` removes `FOREGROUND_SERVICE` and WorkManager's service |
| Uploads run as a user-initiated job | `RUN_USER_INITIATED_JOBS` and `UploadJob` in the same manifest |

### Permissions

| Permission | Declaration |
| --- | --- |
| Internet, biometrics, notifications, WorkManager's network state, wake lock and boot | none |
| `RUN_USER_INITIATED_JOBS` | none that [Google's page](https://support.google.com/googleplay/android-developer/answer/13392821) names: its form covers foreground service types, and the app declares none |
| `ACCESS_LOCAL_NETWORK` *(both builds)* | **a declaration of its own**, below. [Google asks it](https://support.google.com/googleplay/android-developer/answer/16909972) of apps that target Android 17, from 25 August 2027; give it earlier when Play Console shows the form |
| `CAMERA` *(both builds)* | none: Play has no declaration form for it. Asked only when the person presses **Scan a code**, or takes pictures in the file view's camera window (an app of the person's own filex server asks for them, a document scanner, say); nothing else in the app uses the camera. `uses-feature` for the camera and its autofocus is `required="false"`, so phones without one are not filtered out |
| `ACCESS_MEDIA_LOCATION` *(full build)* | none; it keeps the place in a backed-up photo |
| `READ_MEDIA_IMAGES`, `READ_MEDIA_VIDEO`, `READ_MEDIA_VISUAL_USER_SELECTED`, `READ_EXTERNAL_STORAGE` up to Android 12L *(full build)* | **Photo and video permissions declaration**, below |

**Local network declaration** *(both builds)*. Why the app needs it:

> filex is the client of a file server that the user runs, very often on a
> computer or a storage box at home or in the office. The user types the
> server's address, and every feature of the app is a connection to it. When
> that address is on the local network, Android 17 blocks the connection
> without this permission, so the app cannot do anything at all.

Why a device picker is not enough:

> The user reaches the server by the address or name its owner gave them, often
> through a reverse proxy, a port of its own or a name that also works from
> outside. The server does not announce itself on the network, so a picker has
> nothing to show. The app also has to reach it again later without the user:
> folder sync, uploads and the camera backup run in the background.

What the app does with it:

> It connects to the one server the user added and to nothing else on the
> network. It does not scan the network or look for devices. The permission is
> asked for only when the server's address is a local one, after the app has
> said why, and never for a server on the internet.

**Photo and video permissions declaration** *(full build only)*. The rule:
[Photo and Video Permissions policy](https://support.google.com/googleplay/android-developer/answer/14115180).
One answer for both:

> filex backs up the camera roll to the user's own file server. Automatic
> backup is a core feature: the user turns it on, picks a folder on the server
> and can limit it to Wi-Fi and charging. From then on the photos already in the
> camera folder and every new one are copied in the background, without the user
> opening the app.

`READ_MEDIA_IMAGES`:

> Reads the photos in the camera folder (DCIM), those already there and new ones
> as they are taken, and copies them to the user's server. The Android photo picker cannot do this: it returns only
> what the user picks at that moment, needs the user on the screen every time,
> and does not tell the app about photos taken later. The permission is asked
> for only when the user turns the backup on, never at install or first start.
> If the user allows only some photos, only those are backed up.

`READ_MEDIA_VIDEO`:

> The same backup for videos in the camera folder. It is asked for only when the
> user adds videos to the backup, which is a separate choice. The photo picker
> falls short for the same reason: new videos have to be found without the user.

Where the data goes, for either:

> Photos and videos go only to the server whose address the user entered. The
> developer does not run that server and receives nothing; no third party does
> either. To upload single files the app uses the share sheet and the system
> picker, which need no permission.

⚠ Google's page names gallery apps as the main example and does not mention
photo backup apps, so a refusal is possible: then the
[other build](#two-builds).

**The demo video**, in case the form or the reviewer asks for one. A phone or
an emulator with Android 14 or later, English, no personal photos, the review
server, about two minutes, no cuts, no music. Upload it unlisted, without ads
or an age limit.

1. The home screen; open filex. The file list of the review server shows.
2. Open an empty folder for the backup, then Menu, "Backup, sync and
   notifications". Show "Camera backup" switched off and the text under it.
3. "Use the open folder".
4. Turn on "Back up the camera roll". The system asks for photos **now**, not
   before: hold for two seconds, then "Allow all".
5. Show "Back up only on Wi-Fi", "Back up only while charging" and the separate
   switch "Videos too".
6. Leave the app with the Home button. Take a photo with the camera app.
7. Do not open filex. The phone starts the backup by itself 10 seconds to 5
   minutes after a new photo; keep recording and speed that part up if it is
   long, saying so on the screen. Then open the server's page in the browser
   and show the new photo in the folder. This is the step the photo picker
   cannot do.
8. Back in filex, turn the backup off.

A second take answers "what if they refuse?": step 4 with "Don't allow", the
backup stays off and the rest of the app works.

### Content rating (IARC)

How it works: [Content ratings](https://support.google.com/googleplay/android-developer/answer/9859655).

Category: **Utility, Productivity, Communication, or Other**.

| Question | Answer |
| --- | --- |
| Violence, fear, sexuality, language, drugs, gambling | No to all |
| Do users interact or exchange content? | **Yes**: people with accounts on the same private server can share files and leave comments |
| Is the content public? | No: only accounts and links the server's owner allows |
| Shares the user's location with others? | No |
| Digital purchases? | No |
| Web browser or search engine? | No: the web view stays on the server's own address |

### The rest of App content

| Form | Answer |
| --- | --- |
| Ads | No ads |
| App access | Restricted: [review access](#review-access) |
| Target audience | 13 and over; not designed for children |
| News, government apps | No |
| Financial features | "My app doesn't provide any financial features" |
| Health | "My app does not have any health features": every app has to answer |
| Advertising ID | No: `com.google.android.gms.permission.AD_ID` is not in the manifest |
| AI-generated content in the pictures | Not declared: the screenshots are the app's own screens, the icon and the feature graphic are drawn by a script. The [form](https://support.google.com/googleplay/android-developer/answer/17262077) asks per picture |
| Account deletion | The app creates no accounts: they are made and deleted on the person's own server. The listing says so. If a web address is asked for: the privacy page, "Your data and your rights" |
| Category and tags | Productivity; file manager, cloud storage |
| Contact | security@brf.sh, https://filex.sh, and the organization's phone from the account |

Where these are: [App content](https://support.google.com/googleplay/android-developer/answer/9859455). Google wants the
review details [always usable, in English, without a second factor](https://support.google.com/googleplay/android-developer/answer/15748846).

## App Store *(all of it when released)*

### App privacy

**Data Not Collected.** Apple's definition is data sent off the device and
readable by the developer or a partner for longer than it takes to service the
request; an address or token that is "not retained" need not be disclosed.

This rests on three facts, each checked before submission:

1. files, account and key go only to the person's own server;
2. the notification relay stores and logs nothing: no device token, no address,
   no message (its tests look for each of them in its log);
3. no SDK in the build collects anything: the `PrivacyInfo.xcprivacy` of every
   target says `NSPrivacyTracking` false and no collected data types.

### Age rating

| Question | Answer |
| --- | --- |
| Parental controls, age assurance | No |
| **Unrestricted web access** | **No**: the web view stays on the server's own address and opens no other site. "Yes" would rate the app 16+ |
| User-generated content | No: content is not broadly distributed, it stays on a private server |
| Messaging and chat | **Yes**: comments on files between accounts of one server |
| Social media, shared location, advertising | No |
| Mature themes, medical, sexuality, violence, chance-based activities | None |

Expected rating: **4+** (messaging alone stays 4+ on Apple's table).

### Export compliance

| Question | Answer |
| --- | --- |
| Does the app use encryption? | Yes (`ITSAppUsesNonExemptEncryption` is `true`) |
| Proprietary or non-standard algorithms? | No |
| Standard algorithms instead of, or in addition to, Apple's? | **Yes**: the explorer encrypts folders in JavaScript (AES, AES-SIV) |
| Available in France? | Yes, with the French declaration attached; France stays off until it is accepted |

Before submitting, compare the algorithms and key storage in the build with the
declaration's list. The notification extension adds Web Push decryption
(RFC 8291: ECDH on P-256, HKDF, AES-128-GCM); if the declaration does not cover
it, update it first.

### Permission texts in the build

Face ID, camera, microphone, photo library and local network: `Info.plist` says why in
English and Turkish. The microphone is asked for when "Take Photo or Video" opens: sound is
recorded only in a video the person takes, and goes only to their own server. A reviewer must meet each one from the feature it names.

### The rest

| Field | Answer |
| --- | --- |
| Category | Productivity; second: Utilities |
| Content rights | No third-party content |
| Copyright | the publishing company's legal name and the year |
| Support / marketing / privacy URL | https://github.com/BRF-Tech/filex-mobile/issues / https://filex.sh / the privacy page |
| Price | Free, no in-app purchases |

## Review access

Server: `https://review.filex.sh`, a writable filex with sample files, one
account, sign-up closed, emptied and refilled every night. The user name and
password go **only** into the stores' private fields. Text for both:

> filex connects to a file server that the user runs. For review we provide one.
>
> 1. On the first screen enter https://review.filex.sh
> 2. Tap "Add the account to this phone". The browser opens the server's
>    sign-in page: use the account given here. No second factor is needed.
> 3. Open "Photos" and tap a picture to preview it.
> 4. Go to the "Uploads" folder. In another app share a photo to filex and
>    upload it there.
> 5. Select a file: Open in, Share, Save offline. Select a folder: Keep on
>    phone.
>
> The server is reset every night at about 02:40 UTC: uploads disappear and the
> phone is signed out. Sign in again if that happens.

When asked about the camera, or beside the steps above:

> The camera reads the QR code that the person's own filex server shows in the
> browser, to connect the phone without typing the address. The live picture is
> examined on the phone by code inside the app (jsQR); no frame of it is saved
> or sent, and no Google or other third-party service is used. The camera is off
> as soon as a code is read or the person leaves the screen. It is optional: the
> server's address can be typed instead. If the administrator of that server
> installed an app that takes pictures, such as a document scanner, the file
> view opens a camera window when the person asks for it; the pictures they take
> and keep go to their own server; that window records no video and no sound. On
> an iPhone the person can also take a photo or video to upload with the
> system's camera. Only then is the microphone used, for the sound of that
> video, which goes only to their own server.

*Full build only:* add "Menu, camera backup: choose a folder and tap Back up now".
Check the names in steps 3 and 4 against the server on the day.

## Screenshots

### Google Play

Made on GitHub Actions by `.github/workflows/store-screens.yml`: the release build
on an emulator, against two example servers with drawn sample files
(`scripts/store`). To make them again, run the workflow by hand, download its
artifact `store-screens`, **look at every picture**, and copy the folders over
`fastlane/metadata/android`. The names in them are examples (`example.com`).

Play shows them in the order of the file names, without captions. The line is
the alternative text for Play Console (at most 140 characters); fastlane does
not upload it.

| File | Alternative text EN | Alternative text TR |
| --- | --- | --- |
| `01_files` | The file list of a filex server, with folders and files | Bir filex sunucusunun klasör ve dosyalarının listesi |
| `02_photos` | A folder of pictures shown as a gallery | Galeri olarak gösterilen bir resim klasörü |
| `03_preview` | A picture open in the preview | Önizlemede açılmış bir resim |
| `04_offline` | A folder and a file kept on the phone for offline use | Çevrimdışı kullanım için telefonda tutulan bir klasör ve bir dosya |
| `05_share` | A photo shared from another app, ready to upload to the open folder | Başka bir uygulamadan paylaşılan, açık klasöre yüklenmeye hazır bir fotoğraf |
| `06_lock` | The app locked, waiting for a fingerprint, face or screen lock | Kilitli uygulama: parmak izi, yüz ya da ekran kilidi bekliyor |
| `07_accounts` | The Connect screen with two saved servers | İki kayıtlı sunucunun göründüğü bağlanma ekranı |
| `08_camera_backup` *(full build only)* | The camera backup's settings, everything backed up | Kamera yedeği ayarları, her şey yedeklenmiş |

A phone has all eight, a tablet 01 to 04 and 08.

| Play wants ([source](https://support.google.com/googleplay/android-developer/answer/9866151)) | We have |
| --- | --- |
| phone: 2 to 8, no alpha, 320 to 3840 px a side; at least 4 of 1080 px to be recommended | 1080 x 1920 |
| 7 and 10 inch tablet: at least 4 each, 1080 to 7680 px, 16:9 or 9:16 | 1080 x 1920 and 1920 x 1080 |
| icon 512 x 512 PNG with alpha, up to 1024 KB; feature graphic 1024 x 500 without alpha | `scripts/store/graphics.py` |

### App Store *(when released)*

An Android frame in the App Store is refused: its set is made on iOS. The same
screens, one set per language.

| Store | Needed |
| --- | --- |
| iPhone | 1 to 10, no alpha: 1206 x 2622 or 1179 x 2556 (required size) and 1320 x 2868 |
| iPad 13 inch | 1 to 10, 2064 x 2752: required, the app runs on iPad |
