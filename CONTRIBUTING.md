# Contributing to filex for Android

Thank you for helping. Bug reports and ideas go to
[issues](https://github.com/BRF-Tech/filex-mobile/issues); a security problem
goes to [SECURITY.md](SECURITY.md), not to an issue. For anything larger than
a fix, open an issue first so we can agree on the shape.

## Before you open a pull request

```bash
npm ci
npm run typecheck
npm test                      # the Node tests (tests/*.test.mjs)
scripts/build-android.sh      # everything android-checks runs (Node 24, JDK 21, Android SDK API 37)
```

The [README's Development section](README.md#development) has the layout,
the build and the versioning rule.

## The checks

Every push and pull request runs two checks on GitHub Actions
([.github/workflows/android.yml](.github/workflows/android.yml)), and `main`
accepts only commits that passed both:

- **`android-checks`**: Node tests, typecheck, web build, the JVM unit tests
  of the app and of `android/core`, lint, and the debug, device-test and
  release builds.
- **`android-device-tests`**: the app on an Android emulator against a
  throwaway filex server, with nobody at the screen: the upgrade from the
  previous release with its accounts and lock, kept folders, the Files app,
  two-way sync, the deletion hold, the folder keys, the lock and the
  notifications. The README lists what each part measures and how to run it
  on your own emulator.

For a pull request from a fork, a maintainer approves the run before it
starts; the workflow has no secrets and only reads the repository.

A change to a behaviour comes with a test of it: a JVM unit test where the
logic allows it (`android/app/src/test`, `android/core/*/src/test`), a device
test (`android/app/src/androidTest/java/sh/brf/filex/device`) where only a
device shows it.

## Releases

A release is one commit on `main` that changes `package.json`'s version, and
its tag `v<version>`. It is signed on our build machine, never on CI, and the
signing build first runs `scripts/release-gate.mjs`: the commit must be on
`main`, and its latest `android-checks`, `android-device-tests`,
`android-oldest-server` (the same tests against the oldest server the app
accepts), `android-17-local-network` and `android-language` runs must have passed, and the privacy page the app and the stores
name (https://docs.filex.sh/MOBILE-PRIVACY) must answer. When they do not, nothing is built or signed, and there is no
override: the fix is another commit.

## License

Contributions are under the repository's [MIT license](LICENSE). The modules
in `android/core` keep their own [LICENSE](android/core/LICENSE) and
[NOTICE](android/core/NOTICE).
