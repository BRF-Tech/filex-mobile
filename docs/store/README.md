# filex: beta channels and store preparation

A checklist. Official pages checked on 2026-12-14, the channels outside Google
Play on 2026-12-16. A box is work to do; it is not proof of an account, an
approval or a working build. The whole plan, with dates and sources, is
[PLAN.md](../PLAN.md).

| File | What it is |
| --- | --- |
| [play-day-one.md](play-day-one.md) | **Google Play, the day the account opens**: one page, in order |
| [fastlane/metadata/android](../../fastlane/metadata/android) | the Play listing: texts, icon, feature graphic, screenshots, English and Turkish. `node scripts/store/check.mjs` holds it to Play's limits |
| [listing/ios](listing/ios) | the App Store texts, English and Turkish; `npm test` checks their lengths |
| [forms.md](forms.md) | answers to the stores' forms, the two Android builds, the review note, the screenshots |
| [privacy-page.md](privacy-page.md) | the mobile privacy page for docs.filex.sh, a draft |
| [copy.md](copy.md) | release notes and TestFlight texts |
| [../../scripts/fdroid](../../scripts/fdroid) | the F-Droid preparation |

## When the D-U-N-S number arrives

Both stores. For Google Play follow [play-day-one.md](play-day-one.md); this list
shows how the two fit together.

**The owner** (accounts, identity, payment and agreements; no agent can do these):

1. [ ] Compare the D&B record with the trade registry: legal name and address,
   letter by letter. Correct the record first if they differ.
2. [ ] **Google Play Console**, organization account: US$25, the D-U-N-S number,
   identity documents, phone, website ownership. The payments profile carries
   the same name and address.
3. [ ] **Apple Developer Program**, organization: US$99 a year, an Apple Account
   with two-factor authentication. Take Apple's verification call. Accept the
   agreements.
4. [ ] Play Console: create `sh.brf.filex`, create the service account for
   uploads. Android Developer Console: complete the developer verification.
5. [ ] App Store Connect: create an API key (`.p8`, downloaded once). Developer
   account: create an **APNs** key, Sandbox & Production, for `sh.brf.filex`
   (`.p8`, downloaded once). Every key goes straight into the vault: not into a
   chat, a repository or anyone else's Mac.
6. [ ] Check and submit the forms from [forms.md](forms.md), with the photo and
   video declaration for the full build. The review account comes from the
   vault. If Google refuses the declaration, say whether to answer or to switch
   to the build without the camera backup.
7. [ ] Look at every screenshot and approve the texts.
8. [ ] Say "release" for each store.

**An agent** (each step can start when the owner's step in brackets is done):

1. [ ] Today, without any account: release a build that carries its
   own PDF worker ([why](forms.md#needed-in-the-build)); publish the privacy page; confirm
   `https://review.filex.sh` answers and its account signs in.
2. [ ] [2] Generate the Play upload key on our build machine, straight into the
   vault. Make the encrypted copy of the direct key for Play App Signing.
3. [ ] [4] Build both signed AABs, with and without the camera backup, from a
   commit that passed the release gate. Upload the **full** one to internal
   testing, install it from Play and check the certificate against the one
   below. Keep the other ready: if Google refuses the photo and video
   declaration, follow [Two builds](forms.md#two-builds).
4. [ ] [4] Register `sh.brf.filex` with the direct key's certificate in the
   Android Developer Console.
5. [ ] [5] Turn on the notification relay with the APNs key and measure that its
   logs hold no token, address or message. A real notification on a locked
   iPhone through TestFlight.
6. [ ] [5] Register the app and extension identifiers and the app group, sign on
   GitHub's macOS runner (never on a borrowed Mac), upload to TestFlight:
   internal group first, then the external one after Apple's beta review.
7. [ ] Upload the Play listing ([command](play-day-one.md)). Take the App Store
   screenshots ([list](forms.md#screenshots)) and fill in its listing.
8. [ ] [8] Release, then check both listings from a phone that is not ours.

## Decided on 2026-12-16

1. **Scope and dates.** An early beta with phase 1's content, so that the store
   work starts the day the D-U-N-S number arrives. About **2026-12-24**: the APK
   to testers through a closed link. About **2027-01-13**: the open beta.
   Camera-roll backup, DocumentsProvider and UnifiedPush come in later betas.
   The day the D-U-N-S number arrives: Play internal testing and the package's
   registration in the Android Developer Console.
2. **Open beta channel:** GitHub Releases + Obtainium. `BRF-Tech/filex-mobile`
   is made public on the beta day, after a gitleaks run over its whole history
   and a scan for internal names. Huawei AppGallery is optional; F-Droid comes
   in phase 3 (before 1.0).
3. **Signing:** one **direct key** (RSA 4096) signs every channel. When the app
   moves to Play, Play App Signing gets a copy of that key and Play gets a
   separate upload key, so nobody reinstalls when switching channel
   ([PLAN.md → Google Play](../PLAN.md#5-google-play)).
4. **Publisher:** BRF Tech. The privacy policy is a mobile page under
   docs.filex.sh.

## Signing certificate

Every APK outside Play, and later Play's copies too, carries the direct key's
certificate. Check a downloaded APK with
`apksigner verify --print-certs filex-<version>.apk`, or pin the fingerprint in
Obtainium:

- Subject: `CN=filex, O=BRF Tech, C=TR` (RSA 4096, valid until 2059-10-23)
- SHA-256: `E4:37:1F:8E:E3:D3:C2:B6:87:0C:59:E3:99:C2:94:4B:3D:C2:3C:0A:F4:45:15:E6:D8:1A:6E:87:33:EB:53:07`
- The same digest without colons, as `apksigner` prints it:
  `e4371f8ee3d3c2b6870c59e399c2944b3dc23c0af44515e6d81a6e8733eb5307`

## 1. Organization and D-U-N-S

- [ ] Fix the publishing legal entity and the person who signs for it. Compare
  the full legal name, registered address, postal address, phone and the
  organization's domain with the trade registry. Do not mix up the brand name
  and the legal name.
- [ ] The authorized person first checks for an existing nine-digit D-U-N-S
  record. Both stores use the same correct record for the same entity. On a
  mismatch, correct the D&B record rather than requesting a new number, and
  check again after it syncs. If there is none, plan the free application. No
  documents, numbers or personal details go into this repository.
- [ ] Timing: [Google](https://support.google.com/googleplay/android-developer/answer/13628312?hl=en)
  allows up to 30 days on the direct D&B route.
  [Apple](https://developer.apple.com/support/D-U-N-S/) gives up to 5 business
  days for changes on its own route plus 2 business days for the transfer to
  Apple. They are different routes, and neither includes membership or app
  review.
- [ ] **Play, organization:** does the payments profile match D&B's legal name
  and address? Are the organization's and the authorized person's identity
  documents, the website and its ownership verification, the organization's
  phone, a verifiable private contact and the public developer e-mail and
  phone, the fee and, where it applies, the trader declaration ready? The
  authorized person checks the legal details that will be public before
  release.
- [ ] **Apple, organization:** under the
  [membership terms](https://developer.apple.com/programs/enroll/) a legal
  entity, not a branch or a brand; an Account Holder who can bind the
  organization; an Apple Account with two-factor authentication in the
  person's legal name; an organization e-mail and a working public website.
  Name who confirms authority, accepts the agreements and pays the yearly fee.

## 2. Technical conditions that stop distribution

**Current design:** a compatible HTTPS server's `/drive/` site comes first, in
a separate view with no bridge. The person signs in directly on the site. The
bundled Vue explorer is only the backup: device sharing, offline files and a
separate account paired in the system browser live there
([technical limits](../PLAN.md#which-explorer-the-app-runs)). This design is
not a store approval.

| Official rule | Decision for this beta |
| --- | --- |
| [Google Play, Device and Network Abuse](https://support.google.com/googleplay/android-developer/answer/16559646?hl=en): no self-updating from outside Play and no downloading executable code such as DEX, JAR or .so. Interpreted JavaScript in a WebView that reaches Android APIs only indirectly is an exception; dynamic code is still subject to the policies. Loading untrusted content or unverified URLs into a WebView with a JavaScript interface attached is an example of a violation. | The name Vue is neither a reason to refuse nor a permission. The HTTPS server a person enters is not a trusted code source that may reach the native bridge. No plugins, updates or `/embed/filex.js` are run from the server. |
| [Apple 2.2, 2.5.2 and 4.2](https://developer.apple.com/app-store/review/guidelines/#software-requirements): TestFlight follows the guidelines too. Code that adds or changes features may not be downloaded; a simple website wrapper is not enough. | Declare the changing site plainly; do not distribute before the 2.5.2 and 4.2 assessment is complete. Show review the real device features in the package. Removing the bridge alone does not settle 2.5.2. |
| [Apple 4.7 to 4.7.5](https://developer.apple.com/app-store/review/guidelines/#mini-apps-mini-games-streaming-games-chatbots-plug-ins-and-game-emulators): conditional permission for certain software that is not embedded. Under 4.7.2 native APIs or technologies may not be opened to it without Apple's prior permission. | The package's own code calling its own native plugin is different from offering APIs to downloaded software. 4.7 is not a general permission for remote updates. If this model is ever considered, content moderation, payments, explicit consent for every data or permission share, an index and universal links, and age checks are assessed first. |

- [ ] In both candidate packages, check the scripts loaded at start, on the
  sign-in return, in previews and by server plugins. Verify that remote code
  does not reach the bridge, that the web view uses a separate data store and
  receives no app identity, and that no remote code runs in the bundled
  bridge. Stop distribution on any doubt.
- [ ] For each platform record the version and build, device, OS, server
  compatibility and results. Try sign-in, folder navigation, a sample upload,
  device sharing, sign-out and a lost connection. Remove a feature that does
  not work from the text; if the core flow is broken, do not open the test.
- [ ] For review, prepare an always reachable server separate from production,
  with sample files and write access, and limited demo access that does not
  expire. No personal MFA, private network or human step may be needed. The
  details go only into the stores' private review fields; a public test uses
  separate access.
- [ ] Map the data flows of the account, the server, file transfers, local
  storage, SDKs and diagnostics. Compare the privacy policy, the in-app link,
  the permission reasons, Play Data safety and Apple App Privacy with the real
  package. Do not pick "no data collected" just because the app connects to
  the person's own server.

## 3. Channels outside Google Play

What a phone without Google Play, or a person who does not want it, can use
before the D-U-N-S number arrives and after.

- [ ] **Closed link (about 2026-12-24).** The direct-signed release APK and its
  SHA-256 shared with named testers through an expiring filex share link. No
  account anywhere is needed. Testers keep the same installation up to 1.0,
  because every later APK carries the same certificate.
- [x] **GitHub Releases + Obtainium (open beta, from 0.2.0-beta.1).** No
  inclusion process: people add the repository's releases page to
  [Obtainium](https://obtainium.imranr.dev/), which polls it. It needs the
  repository public. Before the switch:
  - [x] gitleaks over the whole history, zero findings;
  - [x] a scan for internal names (hosts, internal services, people) over the
    whole history, zero findings. A history rewritten and force-pushed is not
    enough on GitHub: the old commits stay readable by SHA, so a repository
    with such a history is recreated, not rewritten;
  - [x] the release `v<version>` carries `filex-<version>.apk`, signed with the
    direct key, and `filex-<version>.apk.sha256`; the SHA-256 is in the notes
    too. Until the first stable release a beta is the latest release, not
    marked pre-release: there is nothing stable to protect yet, and Obtainium
    and `releases/latest` then find it with their defaults. From 1.0 on, betas
    are marked pre-release (Obtainium installs them only when "Include
    prereleases" is on);
  - [x] the certificate fingerprint above in the release notes.
- [ ] **Android developer verification.** From 2027 installs from outside Play
  on certified phones need the package registered to a verified developer.
  Register `sh.brf.filex` with the direct key's certificate in the Android
  Developer Console the day the D-U-N-S number arrives.
- [ ] **Huawei AppGallery (optional).** For Huawei phones without Google Play;
  the same APK. Its developer account needs identity verification as an
  individual or an enterprise, and the account type cannot be changed later:
  open it as BRF Tech. It does not hold up any other channel.
- [ ] **F-Droid (phase 3, before 1.0).** Builds from source with a fully free
  toolchain; the explorer bundle may have to be built from filex's source
  ([PLAN.md → Outside Google Play](../PLAN.md#8-outside-google-play)).

Not channels for this app:

- **IzzyOnDroid**: its inclusion policy is "strongly opposed to apps which are
  fully or in part created by generative AI tools"; AI tools helped in
  developing this app.
- **Samsung Galaxy Store**: free apps need commercial seller status too, and
  its business verification is in practice a D-U-N-S number, so it helps
  nothing before the number arrives.
- **Amazon Appstore**: gone from Android phones since 2025-08-20 (Fire devices
  only).

## 4. Google Play: internal and closed testing

The open beta is on GitHub Releases; Play's open testing track is not used.

- [ ] Check the organization's verification and which tracks it may use. The
  [12 testers for 14 days](https://support.google.com/googleplay/android-developer/answer/14151465?hl=en)
  rule applies to **personal** accounts opened after 2023-11-13 moving from
  closed testing to production access. Do not apply it to an organization
  account.
- [ ] Permanent package id, increasing `versionCode`
  ([README → Versions](../../README.md#versions)), a current target API and a
  signed AAB. **Play App Signing with a copy of the direct key** ("Use a
  different key", Play Console's encrypted export), not a key Google
  generates; a separate **upload key** for uploads.
- [ ] **Internal testing** (up to 100 testers, available within minutes) as
  soon as the app exists in Play Console.
- [ ] App content: app access, ads, content rating, target audience, the
  permission declarations that apply, and
  [Data safety + the privacy policy URL](https://support.google.com/googleplay/android-developer/answer/10787469?hl=en)
  (the mobile page under docs.filex.sh). The last two are needed even when no
  data is collected.
- [ ] **Closed testing** before production: e-mail lists or a Google Group,
  a feedback address and release notes. For the public listing: icon, feature
  graphic, real screenshots, support, description, countries and price.

## 5. TestFlight: external beta

- [ ] Check the bundle id, an increasing build number, distribution signing,
  the share extension and its entitlements if present, privacy manifests, the
  export and encryption questions, and the result on a physical device. A
  `TestFlight Internal Only` build is not eligible for an external group.
- [ ] [Internal group first, then an external one](https://developer.apple.com/help/app-store-connect/test-a-beta-version/invite-external-testers/).
  Are the Beta App Description, Feedback Email, review contact, demo access,
  notes and the build's What to Test ready?
- [ ] After the authorized person's approval, the first external build goes
  through TestFlight App Review. Later builds may be reviewed as well; send
  significant changes for review again. After approval check e-mail or public
  link invitations, the group limit and how testers are notified.
- [ ] At most 10,000 external testers per app;
  [each build lasts at most 90 days](https://developer.apple.com/help/app-store-connect/test-a-beta-version/testflight-overview/).
  Name who renews them. Closing the link on a problem does not stop existing
  installs; end the build early if needed. Beta approval is not an App Store
  release.
