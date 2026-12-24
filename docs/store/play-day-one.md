# Google Play: the day the account opens

One page, in order. Every answer is here or behind its link. Google's pages were
read on 2026-12-24. **O** is the owner's step, **A** an agent's.

## Before that day

- [ ] **O** [Organization account](https://support.google.com/googleplay/android-developer/answer/13628312):
  the D-U-N-S number, US$25, identity documents, website, the organization's
  phone, a contact e-mail and phone, and a developer e-mail and phone that
  Google shows in public. The legal name and address of the payments profile
  match the D&B record letter by letter.
- [ ] **A** The [privacy page](privacy-page.md) is live at
  https://docs.filex.sh/MOBILE-PRIVACY.
- [ ] **A** A release newer than 0.2.0-beta.2: it carries its own PDF worker, the
  privacy link, the camera backup, notifications and Android 17's
  [local network permission](forms.md#needed-in-the-build), all of which the
  listing and the forms describe.
- [ ] **A** https://review.filex.sh answers, its account signs in with its
  password alone, and the sample folders named in
  [Review access](forms.md#review-access) are there.
- [ ] **A** `node scripts/store/check.mjs` ends with `RESULT=pass`.

## 1. Create the app (O)

[All apps, Create app](https://support.google.com/googleplay/android-developer/answer/9859152):

| Field | Answer |
| --- | --- |
| App name | filex: your own file server |
| Package name, if asked | `sh.brf.filex` |
| Default language | English (United States), en-US |
| App or game | App |
| Free or paid | Free |
| Declarations | Developer Program Policies, US export laws: read and accept |

## 2. Signing and upload access

1. **O** Release, Setup, App signing: "Use a different key", and the encrypted copy
   of the direct key ([README](README.md#signing-certificate)). Do this
   **before** the first upload: Google otherwise makes a key of its own.
2. **A** The upload key's certificate goes in the same place.
3. **O** Create a service account, invite it to this app only with "Release to testing
   tracks" and "Manage store presence". Its JSON key goes straight into the vault.
4. **O** Register `sh.brf.filex` with the direct key's certificate for Android developer
   verification.

## 3. App content (O, answers ready)

| Form | Answer |
| --- | --- |
| Privacy policy | https://docs.filex.sh/MOBILE-PRIVACY |
| Ads | No |
| App access | Restricted; name `filex review server`, the user name and password from the vault, the text in [Review access](forms.md#review-access) |
| Content rating | category "Utility, Productivity, Communication, or Other", [answers](forms.md#content-rating-iarc) |
| Target audience | 13-15, 16-17, 18 and over; does not appeal to children |
| Data safety | "No" to collecting or sharing; if Google disagrees, [the second set](forms.md#data-safety) |
| Account creation and deletion | the app does not let people create accounts |
| Advertising ID | No |
| News, government | No |
| Financial features | none |
| Health | no health features |
| Photo and video permissions *(full build)* | [the two texts](forms.md#permissions), and the demo video if asked |
| Local network permission | when the form is there (from 25 August 2027 at the latest): [the three texts](forms.md#permissions) |
| Foreground services | not asked: the app declares none |

The photo and video form appears after the first upload of the full build.

## 4. Store settings (O)

| Field | Answer |
| --- | --- |
| Category | Productivity |
| Tags | file manager, cloud storage |
| E-mail, website | security@brf.sh, https://filex.sh |
| Phone | the organization's |
| External marketing | on |
| Countries | all |

## 5. The listing (A)

With [fastlane](https://docs.fastlane.tools/actions/supply/) on the build machine and the
service account's key in a file outside the repository. First a dry run, then
the same without `--validate_only`:

```sh
node scripts/store/check.mjs
fastlane supply --package_name sh.brf.filex --json_key "$PLAY_KEY" \
  --metadata_path fastlane/metadata/android --track internal \
  --skip_upload_apk true --skip_upload_aab true --skip_upload_changelogs true \
  --validate_only true
```

Without fastlane, each file's name is the field's name in Play Console. The
[alternative texts](forms.md#google-play-1) are typed in by hand.

## 6. The builds (A)

1. Build and sign both bundles from the released commit, with `FILEX_SIGNING=upload`.
2. Upload the **full** one, the release notes with it:

   ```sh
   fastlane supply --package_name sh.brf.filex --json_key "$PLAY_KEY" \
     --metadata_path fastlane/metadata/android --track internal --aab "$FULL_AAB" \
     --release_status draft --skip_upload_metadata true --skip_upload_images true \
     --skip_upload_screenshots true
   ```

3. **O** starts the internal test. Install it from Play on a phone; compare its
   certificate with the direct key's.
4. **O** Closed test, then production as a staged rollout. The rule of 12 testers for
   14 days is for [personal accounts](https://support.google.com/googleplay/android-developer/answer/14151465).

## 7. If Google refuses the photo permission

Follow [Two builds](forms.md#two-builds). The second listing:

```sh
node scripts/store/check.mjs --without-camera-backup "$OUT"
```

Then steps 5 and 6 with `--metadata_path "$OUT"` and the bundle without the
camera backup, on **every** track that has a release. Its version code has to
be higher than the refused one's.
