#!/bin/sh
# Builds what the device tests install, on the CI runner: this commit's
# release APK, debug APK and device tests, and the previous release's APK
# from its tag. Both releases are signed with a key made for this run only;
# the real release key never leaves the build machine.
#
#   scripts/ci/build-apks.sh OUT
#
# With WITHOUT_BACKUP set, also without-backup.apk: this commit's release
# without the camera backup. With WITHOUT_OLD set, no old-release.apk: the
# store screenshots do not need it.
#
# OUT receives new-release.apk, old-release.apk, debug.apk and
# device-tests.apk. OLD_TAG names the previous release (default: the newest
# v* tag behind this commit). Needs Node 24, JDK 21, the Android SDK with
# API 37 (ANDROID_HOME) and openssl.
set -eu
ROOT=$(cd "$(dirname "$0")/../.." && pwd)
OUT=${1:?usage: scripts/ci/build-apks.sh OUT}
mkdir -p "$OUT"
OUT=$(cd "$OUT" && pwd)
WORK=${RUNNER_TEMP:-${TMPDIR:-/tmp}}/filex-apks-$$
mkdir -p "$WORK"

[ -n "${WITHOUT_OLD:-}" ] || OLD_TAG=${OLD_TAG:-$(git -C "$ROOT" -c versionsort.suffix=- tag --list 'v*' --merged HEAD --no-contains HEAD --sort=-v:refname | head -1)}
[ -n "${WITHOUT_OLD:-}" ] || [ -n "$OLD_TAG" ] || { echo "no earlier release tag to upgrade from" >&2; exit 1; }
echo "OLD_TAG=${OLD_TAG:-none} NEW=$(git -C "$ROOT" rev-parse HEAD)"

# A throwaway key: random password, masked in the log, gone with the runner.
PASS=$(openssl rand -hex 24)
[ -z "${GITHUB_ACTIONS:-}" ] || echo "::add-mask::$PASS"
keytool -genkeypair -keystore "$WORK/ci.p12" -storetype PKCS12 -storepass "$PASS" -keypass "$PASS" \
  -alias ci -keyalg RSA -keysize 2048 -validity 3 -dname "CN=filex CI throwaway" >/dev/null 2>&1
export FILEX_DIRECT_KEYSTORE_FILE="$WORK/ci.p12" FILEX_DIRECT_KEYSTORE_PASSWORD="$PASS" \
  FILEX_DIRECT_KEY_ALIAS=ci FILEX_DIRECT_KEY_PASSWORD="$PASS"

web() {
  (cd "$1" && npm ci --no-audit --no-fund --loglevel=error \
    && { npx --no-install cap telemetry off >/dev/null 2>&1 || true; } \
    && npm run build && npx --no-install cap sync android)
}
gradle() {
  dir=$1
  shift
  (cd "$dir/android" && sh ./gradlew --console=plain --warning-mode=summary "$@" -PfilexSigning=direct && sh ./gradlew --stop >/dev/null 2>&1)
}

echo "== this commit"
web "$ROOT"
gradle "$ROOT" assembleRelease assembleDebug assembleDebugAndroidTest
cp "$ROOT/android/app/build/outputs/apk/release/app-release.apk" "$OUT/new-release.apk"
if [ -n "${WITHOUT_BACKUP:-}" ]; then
  gradle "$ROOT" assembleRelease -PcameraBackup=false
  cp "$ROOT/android/app/build/outputs/apk/release/app-release.apk" "$OUT/without-backup.apk"
fi
cp "$ROOT/android/app/build/outputs/apk/debug/app-debug.apk" "$OUT/debug.apk"
cp "$ROOT/android/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk" "$OUT/device-tests.apk"

if [ -z "${WITHOUT_OLD:-}" ]; then
  echo "== $OLD_TAG"
  git -C "$ROOT" worktree add --detach "$WORK/old" "$OLD_TAG" >/dev/null
  web "$WORK/old"
  gradle "$WORK/old" assembleRelease
  cp "$WORK/old/android/app/build/outputs/apk/release/app-release.apk" "$OUT/old-release.apk"
fi

for apk in "$OUT"/*.apk; do
  echo "APK $(basename "$apk") bytes=$(wc -c < "$apk") sha256=$(sha256sum "$apk" | cut -d' ' -f1)"
done
