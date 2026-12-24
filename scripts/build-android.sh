#!/bin/sh
# Builds and checks the Android app from the checkout this script is in.
#
#   scripts/build-android.sh [node|gradle|all]       (default: all)
#
#   node    npm ci, typecheck, Node tests, web build, cap sync android    (Node 24)
#   gradle  JVM unit tests (the app and android/core), lint, debug APK,   (JDK 21 and
#           the device tests' APK, release APK and release bundle         the Android SDK with
#           (AAB, for Play), and the two again without the camera         API 37; ANDROID_HOME
#           backup, for a Play that refuses the photo permissions         points at it)
#
# The manifests of all four are checked against the whole list of permissions:
# the photo permissions are in the full build and in no other. The libraries in the release build are listed, and one of
# Google Play Services, Firebase or an analytics or crash service fails the run.
#
# BUNDLETOOL, when set, is bundletool's all-in-one jar: the bundle is then
# checked with `bundletool validate`.
#
# The release APK and bundle are signed only when FILEX_SIGNING is "direct" or "upload"
# and the variables android/app/build.gradle reads are in the environment:
# FILEX_<CHANNEL>_KEYSTORE_FILE, _KEYSTORE_PASSWORD, _KEY_ALIAS and
# _KEY_PASSWORD. Without them it is unsigned. This script never creates a key.
#
# OUT, when set, is a directory that receives the APKs, the bundle and the test and lint
# reports. GRADLE_ARGS is passed to every Gradle call. Every step prints
# NAME_EXIT=<code> SECS=<seconds>, the last line is RESULT=pass or
# RESULT=fail, and the exit code is non-zero when any step failed.
#
# scripts/build-android-container.sh runs the two phases in containers with
# memory and CPU limits.
set -u
ROOT=$(cd "$(dirname "$0")/.." && pwd)
PHASE=${1:-all}
FAILED=0

step() {
  name=$1
  shift
  t0=$(date +%s)
  "$@"
  rc=$?
  echo "${name}_EXIT=$rc SECS=$(( $(date +%s) - t0 ))"
  [ "$rc" -eq 0 ] || FAILED=1
  return "$rc"
}

phase_node() {
  cd "$ROOT" || exit 2
  echo "== node $(node --version), npm $(npm --version)"
  step NPM_CI npm ci --no-audit --no-fund --loglevel=error || return 1
  # Capacitor's CLI asks about usage data on its first run otherwise.
  npx --no-install cap telemetry off >/dev/null 2>&1
  step TYPECHECK npm run typecheck
  step NODE_TEST npm test
  step WEB_BUILD npm run build || return 1
  step CAP_SYNC npx --no-install cap sync android
}

report() {
  sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}
  bt=$(ls -d "$sdk"/build-tools/* 2>/dev/null | sort -V | tail -1)
  echo "== outputs"
  for apk in app/build/outputs/apk/*/*.apk; do
    [ -f "$apk" ] || continue
    echo "APK $apk bytes=$(wc -c < "$apk") sha256=$(sha256sum "$apk" | cut -d' ' -f1)"
    [ -n "$bt" ] && "$bt/aapt2" dump badging "$apk" 2>/dev/null | grep -E "^(package|sdkVersion|targetSdkVersion|uses-permission):"
  done
  for apk in app/build/outputs/apk/release/*.apk app/build/outputs/apk/without-camera-backup/*.apk; do
    [ -f "$apk" ] && [ -n "$bt" ] || continue
    case "$apk" in *unsigned*) continue ;; esac
    "$bt/apksigner" verify --verbose --print-certs "$apk" 2>&1 | grep -E "^(Verified|Verifies|Signer|Number of signers|WARNING|DOES NOT|ERROR)"
  done
  for aab in app/build/outputs/bundle/*/*.aab; do
    [ -f "$aab" ] || continue
    echo "AAB $aab bytes=$(wc -c < "$aab") sha256=$(sha256sum "$aab" | cut -d' ' -f1)"
  done
  echo "== unit tests"
  # The app's and android/core's: data is an Android library
  # (testDebugUnitTest), model, api and sync plain JVM modules (test).
  suites='<testsuite name="[^"]*" tests="[0-9]*" skipped="[0-9]*" failures="[0-9]*" errors="[0-9]*"'
  for m in $UNIT_MODULES; do
    grep -ho "$suites" "$(unit_dir "$m")"/*.xml 2>/dev/null \
      | awk -F'"' -v m="$m" '{t += $4; s += $6; f += $8; e += $10}
                             END {printf "UNIT_TESTS_MODULE %s tests=%d skipped=%d failures=%d errors=%d\n", m, t, s, f, e}'
  done
  for m in $UNIT_MODULES; do cat "$(unit_dir "$m")"/*.xml 2>/dev/null; done \
    | grep -o "$suites" \
    | awk -F'"' '$8 + $10 > 0 {print $2, "tests=" $4, "failures=" $8, "errors=" $10}
                 {t += $4; s += $6; f += $8; e += $10}
                 END {printf "UNIT_TESTS=%d SKIPPED=%d FAILURES=%d ERRORS=%d\n", t, s, f, e}'
  echo "== lint"
  for lx in app/build/reports/lint-results-debug.xml core/data/build/reports/lint-results-debug.xml; do
    [ -f "$lx" ] || continue
    echo "LINT ${lx%%/build/*} ERRORS=$(grep -cE 'severity="(Error|Fatal)"' "$lx") WARNINGS=$(grep -c 'severity="Warning"' "$lx")"
    grep -o ' id="[A-Za-z0-9_]*"' "$lx" | sort | uniq -c | sort -rn
  done
  lx=app/build/reports/lint-results-debug.xml
  if [ -f "$lx" ]; then
    echo "LINT_ERRORS=$(grep -cE 'severity="(Error|Fatal)"' "$lx") LINT_WARNINGS=$(grep -c 'severity="Warning"' "$lx")"
  fi
  if [ -n "${OUT:-}" ]; then
    mkdir -p "$OUT/apk" "$OUT/aab" "$OUT/reports"
    cp app/build/outputs/apk/*/*.apk "$OUT/apk/" 2>/dev/null
    cp app/build/outputs/bundle/*/*.aab "$OUT/aab/" 2>/dev/null
    cp app/build/reports/lint-results-debug.* "$OUT/reports/" 2>/dev/null
    for m in $UNIT_MODULES; do
      cp -r "$(unit_dir "$m")" "$OUT/reports/unit-$(echo "$m" | tr / -)" 2>/dev/null
    done
    mkdir -p "$OUT/reports/core-data"
    cp core/data/build/reports/lint-results-debug.* "$OUT/reports/core-data/" 2>/dev/null
  fi
  return 0
}

# Modules whose unit tests the gate runs and counts, and where Gradle puts the results.
UNIT_MODULES='app core/data core/model core/api core/sync'
unit_dir() {
  case "$1" in
    app|core/data) echo "$1/build/test-results/testDebugUnitTest" ;;
    *) echo "$1/build/test-results/test" ;;
  esac
}

# Every permission in the merged manifest, the libraries' included: one that
# comes in with an update (an advertising ID, the location) fails the run
# until it is named here, in PRIVACY.md and in docs/store/forms.md.
PERMISSIONS='android.permission.ACCESS_LOCAL_NETWORK
android.permission.ACCESS_NETWORK_STATE
android.permission.CAMERA
android.permission.INTERNET
android.permission.POST_NOTIFICATIONS
android.permission.RECEIVE_BOOT_COMPLETED
android.permission.RUN_USER_INITIATED_JOBS
android.permission.USE_BIOMETRIC
android.permission.WAKE_LOCK
sh.brf.filex.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION'
BACKUP_PERMISSIONS='android.permission.ACCESS_MEDIA_LOCATION
android.permission.READ_EXTERNAL_STORAGE
android.permission.READ_MEDIA_IMAGES
android.permission.READ_MEDIA_VIDEO
android.permission.READ_MEDIA_VISUAL_USER_SELECTED'

# permissions full|without FILE...: each file asks for exactly the list above, with the backup's or without.
permissions() {
  build=$1
  shift
  want=$PERMISSIONS
  [ "$build" = without ] || want="$want
$BACKUP_PERMISSIONS"
  want=$(echo "$want" | sort)
  aapt2=$(ls -d "${ANDROID_HOME:-$ANDROID_SDK_ROOT}"/build-tools/* | sort -V | tail -1)/aapt2
  for file in "$@"; do
    [ -f "$file" ] || { echo "no $file"; return 1; }
    read_from=$file
    tmp=
    case "$file" in
      # A bundle's manifest and resources, laid out as the APK aapt2 reads.
      *.aab)
        tmp=$(mktemp -d) || return 1
        (cd "$tmp" && jar xf "$ROOT/android/$file" base/manifest/AndroidManifest.xml base/resources.pb \
          && mv base/manifest/AndroidManifest.xml base/resources.pb . && jar cfM manifest.apk AndroidManifest.xml resources.pb) || return 1
        read_from=$tmp/manifest.apk ;;
    esac
    names=$("$aapt2" dump permissions "$read_from")
    read_code=$?
    [ -z "$tmp" ] || rm -rf "$tmp"
    [ "$read_code" -eq 0 ] || return 1
    has=$(echo "$names" | sed -nE "s/^uses-permission[^:]*: name='([^']+)'.*/\1/p" | sort -u)
    if [ "$has" != "$want" ]; then
      echo "$file: not the permissions of the $build build"
      echo "$has" | grep -vxF "$want" | sed 's/^/  not expected: /'
      echo "$want" | grep -vxF "$has" | sed 's/^/  missing: /'
      return 1
    fi
    echo "PERMISSIONS=$build $file"
  done
}

# Every library in the release build, one line each: the proof behind "no Firebase, no
# Google Play Services, no analytics" in docs/store/forms.md.
libraries() {
  list=$($gradle -q :app:dependencies --configuration releaseRuntimeClasspath) || return 1
  names=$(echo "$list" | grep -oE '[A-Za-z0-9_.-]+:[A-Za-z0-9_.-]+:[^ ]+( -> [^ ]+)?' \
    | sed -E 's/^([^:]+:[^:]+):.* -> (.*:)?([^:]+)$/\1:\3/' | sort -u)
  echo "$names" | grep -q '^androidx\.webkit:' || { echo "the list of libraries was not read"; return 1; }
  echo "$names" | sed 's/^/LIBRARY /'
  bad=$(echo "$names" | grep -iE 'com\.google\.(firebase|android\.gms|android\.play)|analytics|crashlytics|sentry|bugsnag|appsflyer|com\.facebook')
  [ -z "$bad" ] || { echo "not allowed in the app: $bad"; return 1; }
}

# Google Play wants native libraries that load with 16 KB memory pages: their
# segments aligned for them (PageSize.java), and in an APK their place too.
page_size() {
  java "$ROOT/scripts/PageSize.java" "$@" || { echo "a library does not load with 16 KB pages"; return 1; }
  bt=$(ls -d "${ANDROID_HOME:-$ANDROID_SDK_ROOT}"/build-tools/* | sort -V | tail -1)
  for apk in "$@"; do
    case "$apk" in *.aab) continue ;; esac
    "$bt/zipalign" -c -P 16 4 "$apk" || { echo "$apk: not aligned to 16 KB"; return 1; }
  done
}

# The release build's outputs, out of the way of the next one's and named for what they are.
keep_without_backup() {
  for dir in apk bundle; do
    mkdir -p "app/build/outputs/$dir/without-camera-backup" || return 1
    rm -f "app/build/outputs/$dir/without-camera-backup"/app-*
    for file in "app/build/outputs/$dir/release"/app-release*.a?[bk]; do
      name=$(basename "$file")
      mv "$file" "app/build/outputs/$dir/without-camera-backup/app-without-camera-backup${name#app}" || return 1
    done
  done
}

phase_gradle() {
  cd "$ROOT/android" || exit 2
  echo "== $(java -version 2>&1 | head -1)"
  if command -v sdkmanager >/dev/null 2>&1; then
    yes | sdkmanager --licenses >/dev/null 2>&1
  fi
  gradle="sh ./gradlew --console=plain --warning-mode=summary ${GRADLE_ARGS:-}"
  step UNIT_TEST $gradle testDebugUnitTest :core:model:test :core:api:test :core:sync:test
  step LINT $gradle lintDebug
  step ASSEMBLE_DEBUG $gradle assembleDebug
  # The device tests (src/androidTest): compiled here, run on an emulator by
  # .github/workflows/android.yml (scripts/device-test.mjs).
  step ASSEMBLE_DEVICE_TESTS $gradle assembleDebugAndroidTest
  signing=
  [ -z "${FILEX_SIGNING:-}" ] || signing="-PfilexSigning=$FILEX_SIGNING"
  step RELEASE_WITHOUT_CAMERA_BACKUP $gradle assembleRelease bundleRelease -PcameraBackup=false $signing \
    && step KEEP_WITHOUT_CAMERA_BACKUP keep_without_backup
  if [ -n "${FILEX_SIGNING:-}" ]; then
    step ASSEMBLE_RELEASE_SIGNED $gradle assembleRelease "-PfilexSigning=$FILEX_SIGNING"
    step BUNDLE_RELEASE_SIGNED $gradle bundleRelease "-PfilexSigning=$FILEX_SIGNING"
  else
    step ASSEMBLE_RELEASE_UNSIGNED $gradle assembleRelease
    step BUNDLE_RELEASE_UNSIGNED $gradle bundleRelease
  fi
  step PERMISSIONS_FULL permissions full app/build/outputs/apk/release/*.apk app/build/outputs/bundle/release/*.aab
  step PERMISSIONS_WITHOUT permissions without \
    app/build/outputs/apk/without-camera-backup/*.apk app/build/outputs/bundle/without-camera-backup/*.aab
  step LIBRARIES libraries
  step PAGE_SIZE page_size app/build/outputs/apk/release/*.apk app/build/outputs/apk/without-camera-backup/*.apk \
    app/build/outputs/bundle/release/*.aab app/build/outputs/bundle/without-camera-backup/*.aab
  if [ -n "${BUNDLETOOL:-}" ]; then
    for aab in app/build/outputs/bundle/*/*.aab; do
      [ -f "$aab" ] || continue
      step BUNDLE_VALIDATE java -jar "$BUNDLETOOL" validate "--bundle=$aab"
    done
  fi
  $gradle --stop >/dev/null 2>&1
  report
}

case "$PHASE" in
  node) phase_node ;;
  gradle) phase_gradle ;;
  all) phase_node && phase_gradle ;;
  *) echo "usage: $0 [node|gradle|all]" >&2; exit 2 ;;
esac
if [ "$FAILED" -eq 0 ]; then echo "RESULT=pass"; else echo "RESULT=fail"; fi
exit "$FAILED"
