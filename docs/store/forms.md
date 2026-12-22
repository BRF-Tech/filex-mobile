# Store forms: answers to give

Drafts for the owner to check and submit. Official pages read again on
2026-12-23. **Every answer describes the build being submitted**: compare it
with that build's manifest and privacy manifest first. Rows marked
*when released* belong to the camera backup, notifications and iOS, which are
not in a release yet.

## Needed in the build

**The app's own copy of pdf.js's worker.** In 0.2.0-beta.1 and beta.2 a page
that draws a PDF (signing) takes it from `cdn.jsdelivr.net`, so "nothing to a third party" is not
true of them, and Apple 2.5.2 forbids running a downloaded script. The camera
backup's branch puts the worker in the package, with a test that drawing a
PDF asks no other address. Submit only a build that has it, to either store.

## Two builds

The same app, package name and signature (decided 2026-12-23):

| | Full | Without the camera backup |
| --- | --- | --- |
| Where | GitHub Releases, F-Droid; Play first | Play, only if Google refuses the photo and video declaration |
| Photo and video permissions, `ACCESS_MEDIA_LOCATION` | yes | none in the merged manifest: check with `aapt2 dump permissions` |
| Declaration | the one below | none |
| Listing | with "BACK UP YOUR PHOTOS" | without it, and without screenshot 7 |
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
| Does your app collect or share any of the required user data types? | **No** |
| Privacy policy | the page in [privacy-page.md](privacy-page.md), once it is live |

Why: "collect" is data sent off the device to the developer or for them. Files,
the account name and the key go only to the server the person typed in, which we
do not run and cannot reach. The help page does not name self-hosted servers
(unverified); if Play disagrees, the fallback is to declare Files and docs,
Photos and videos (full build), and Name as collected, optional, for app functionality,
encrypted in transit **No** (http is allowed on a home network).

### Permissions

| Permission | Declaration |
| --- | --- |
| Internet, biometrics, notifications, WorkManager's network state, wake lock and boot | none |
| `RUN_USER_INITIATED_JOBS` *(when released)* | none that Google's page names: its form covers foreground service types, and the app declares none |
| `ACCESS_MEDIA_LOCATION` *(when released)* | none; it keeps the place in a backed-up photo |
| `READ_MEDIA_IMAGES`, `READ_MEDIA_VIDEO`, `READ_MEDIA_VISUAL_USER_SELECTED`, `READ_EXTERNAL_STORAGE` up to Android 12L *(when released)* | **Photo and video permissions declaration**, below |

**Photo and video permissions declaration** *(when released; compared with the
camera backup's manifest and PRIVACY.md on 2026-12-23)*. One answer for both:

> filex backs up the camera roll to the user's own file server. Automatic
> backup is a core feature: the user turns it on, picks a folder on the server
> and can limit it to Wi-Fi and charging. From then on new photos are copied in
> the background, without the user opening the app.

`READ_MEDIA_IMAGES`:

> Reads the photos in the camera folder (DCIM) to find new ones and copy them to
> the user's server. The Android photo picker cannot do this: it returns only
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
[other build](#two-builds). Record a short video of turning the
backup on (the switch, the permission question, the folder, a new photo
arriving), in case the reviewer asks.

### Content rating (IARC)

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
| News, government, financial, health | No |
| Advertising ID | Not used |
| Account deletion | The app creates no accounts: they are made and deleted on the person's own server. The listing says so |
| Category and tags | Productivity; file manager, cloud storage |
| Contact | security@brf.sh, https://filex.sh |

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

Face ID, camera and photo library: `Info.plist` says why in English and
Turkish. A reviewer must meet each one from the feature it names.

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

*When released, full build only:* add "Menu, camera backup: choose a folder and tap Back up now".
Check the names in steps 3 and 4 against the server on the day.

## Screenshots

Take them with `scripts/look-android.mjs` on an emulator against the review
server over https, so no screen says "Connection not encrypted" and no real
name or address shows. The ones in `docs/screenshots` are 432 x 960 and show
that line: do not upload them. Android and iOS sets are separate; an Android
frame in the App Store is refused.

| # | Screen | Caption EN | Caption TR |
| --- | --- | --- | --- |
| 1 | File list with folders and pictures, light | Your files, on your server | Dosyalarınız, kendi sunucunuzda |
| 2 | A picture open in the preview | Open without downloading | İndirmeden açın |
| 3 | Sharing from another app into a folder | Send from any app | Her uygulamadan gönderin |
| 4 | Offline files with a kept folder | With you when you are offline | Bağlantı yokken de yanınızda |
| 5 | The lock screen, dark | Locked with your fingerprint or face | Parmak iziniz ya da yüzünüzle kilitli |
| 6 | Connect with two saved accounts | More than one server | Birden fazla sunucu |
| 7 | Camera backup settings *(when released; full build only)* | Back up your photos | Fotoğraflarınızı yedekleyin |
| 8 | A filex notification *(when released)* | Know when something changes | Değişiklikten haberiniz olsun |

| Store | Needed |
| --- | --- |
| Play, phone | 2 to 8, PNG or JPEG without alpha, 320 to 3840 px a side, long side at most 2.3 times the short one. Take 1080 x 2400 |
| Play, 7 and 10 inch tablet | at least 4 each, 1080 to 7680 px, 16:9 or 9:16 |
| Play, graphics | icon 512 x 512 PNG, feature graphic 1024 x 500 without alpha (not drawn yet) |
| App Store, iPhone | 1 to 10, no alpha: 1206 x 2622 or 1179 x 2556 (required size) and 1320 x 2868 |
| App Store, iPad 13 inch | 1 to 10, 2064 x 2752: required, the app runs on iPad |

One set per language: English and Turkish.
