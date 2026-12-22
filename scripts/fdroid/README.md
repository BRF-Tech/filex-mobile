# F-Droid

Preparation only: **nothing has been sent to F-Droid.** Policy pages and the
merge request template read on 2026-12-23.

- `build-explorer.mjs` builds the explorer from
  [filex's source](https://github.com/BRF-Tech/filex) and compares it with the
  npm package. For F-Droid it takes the place of the npm package's files, and
  the normal `npm run build` goes on from there. The `fdroid-explorer` workflow runs it for every pinned version.
- `sh.brf.filex.yml` is the draft for fdroiddata's `metadata/`. The version,
  the commit, the Node version and its checksum are placeholders.

## Earliest date

F-Droid's template asks that an app be "actively maintained for at least 6 month
in public". This repository has been public since 2026-12-12, so the request can
go in from about **2027-06-12**, unless F-Droid is asked for an exception.

## AI-written code: what F-Droid asks today

- The [inclusion policy](https://f-droid.org/docs/Inclusion_Policy/),
  fdroiddata's CONTRIBUTING and the merge request template say nothing about it.
- [admin#699](https://gitlab.com/fdroid/admin/-/issues/699), an interim policy
  for contributions, is an open proposal. Its text encourages contributors to
  say that AI helped, "but do not require them to do so".
- [admin#641](https://gitlab.com/fdroid/admin/-/issues/641), an anti-feature for
  apps that *use* AI, is open too. This app uses none.

Read all of them again on the day of the request.

**Decided on 2026-12-23**, the sentence for the merge request:

> AI tools helped in developing this app. Its design and every decision in it
> were made by the project's owner and its community.

## Before the request

- [ ] The 6 months above.
- [ ] A release whose PDF preview fetches nothing from a CDN
  ([forms.md](../../docs/store/forms.md#needed-in-the-build)).
- [ ] filex's source as a git submodule at `third_party/filex`, moved with every
  change of the `@brftech/filex` pin (F-Droid prefers submodules to srclibs;
  `build-explorer.mjs` refuses a source that is not the pinned version).
- [ ] The Android listing moved from `docs/store/listing/android` to
  `fastlane/metadata/android`, with the icon and screenshots under `images/`
  and a changelog per version code: F-Droid reads it only from there. Change
  the path in `tests/store-listing.test.mjs` too.
- [ ] Automatic updates. The version code is computed in `build.gradle`, which
  F-Droid's update check cannot read: write it as a number in a file next to
  the version, and set `UpdateCheckMode: Tags` with `UpdateCheckData`.
- [ ] Reproducible build. With it F-Droid ships our signature, and people can
  move between F-Droid and GitHub; F-Droid says it cannot be turned on later.
  Build a release twice, on two machines, and compare with
  `apksigcopier compare`. Then add `Binaries` (the release's APK URL) and
  `AllowedAPKSigningKeys` (the certificate in
  [docs/store/README.md](../../docs/store/README.md#signing-certificate)).
  Not measured yet.
- [ ] `fdroid readmeta`, `fdroid lint sh.brf.filex` and
  `fdroid build -l sh.brf.filex` pass. The draft passed the first two with
  its placeholders (2026-12-23); `fdroid build` was not run.
- [ ] npm packages with prebuilt tools (esbuild, rollup) come in through
  `npm ci` and pnpm. They are build tools, not part of the APK; expect the
  question.
