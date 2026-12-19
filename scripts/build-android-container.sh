#!/usr/bin/env bash
# Runs scripts/build-android.sh in two throwaway containers with memory and
# CPU limits: the Node phase in a Node 24 image, the Gradle phase in an image
# with JDK 21 and the Android SDK. The npm cache, the Gradle home and a copy
# of the SDK persist under --cache, so later runs download nothing.
#
#   scripts/build-android-container.sh --android-image IMAGE --cache DIR --out DIR [options]
#
#   --node-image IMAGE   Node image (default node:24-alpine)
#   --sdk-path PATH      where the Android image keeps its SDK (default /opt/android-sdk);
#                        copied once into DIR/android-sdk, then mounted at PATH
#   --memory SIZE        per container, swap included (default 5g)
#   --cpus N             per container (default 4)
#   --lock FILE          hold this lock file (flock) for the whole run
#   --lock-wait SECONDS  give up waiting for the lock after this long (default 1800)
#   --signing CHANNEL    direct or upload: sign the release APK. Only for a
#                        commit that passed the release gate (scripts/release-gate.mjs:
#                        on main, its GitHub checks android-checks and
#                        android-device-tests green); otherwise nothing is built
#   --signing-env FILE   docker --env-file with the FILEX_<CHANNEL>_* variables
#                        (so no password is on a command line)
#   --keys DIR           mounted read-only at /keys; FILEX_<CHANNEL>_KEYSTORE_FILE points there
#   --bundletool JAR     bundletool's all-in-one jar: the release bundle (AAB) is
#                        checked with `bundletool validate`
#
# It builds the checkout it sits in and writes node_modules and build outputs
# into it: run it on a disposable copy, e.g. one extracted from `git archive`
# (which writes the commit into scripts/source-commit, for the release gate;
# a git checkout must be clean, its HEAD is the commit).
# Containers run with --rm on the default network; the exit code is
# non-zero when a phase failed.
set -euo pipefail

NODE_IMAGE=node:24-alpine
ANDROID_IMAGE=
SDK_PATH=/opt/android-sdk
CACHE=
OUT=
MEMORY=5g
CPUS=4
LOCK=
LOCK_WAIT=1800
SIGNING=
SIGNING_ENV=
KEYS=
BUNDLETOOL=

usage() { sed -n '2,31p' "$0" >&2; exit 2; }
while [ $# -gt 0 ]; do
  case "$1" in
    --node-image) NODE_IMAGE=$2; shift 2 ;;
    --android-image) ANDROID_IMAGE=$2; shift 2 ;;
    --sdk-path) SDK_PATH=$2; shift 2 ;;
    --cache) CACHE=$2; shift 2 ;;
    --out) OUT=$2; shift 2 ;;
    --memory) MEMORY=$2; shift 2 ;;
    --cpus) CPUS=$2; shift 2 ;;
    --lock) LOCK=$2; shift 2 ;;
    --lock-wait) LOCK_WAIT=$2; shift 2 ;;
    --signing) SIGNING=$2; shift 2 ;;
    --signing-env) SIGNING_ENV=$2; shift 2 ;;
    --keys) KEYS=$2; shift 2 ;;
    --bundletool) BUNDLETOOL=$2; shift 2 ;;
    *) usage ;;
  esac
done
[ -n "$ANDROID_IMAGE" ] && [ -n "$CACHE" ] && [ -n "$OUT" ] || usage
case "$SIGNING" in
  '') ;;
  direct|upload) [ -f "$SIGNING_ENV" ] && [ -d "$KEYS" ] || { echo "--signing needs --signing-env FILE and --keys DIR" >&2; exit 2; } ;;
  *) echo "--signing must be direct or upload" >&2; exit 2 ;;
esac

if [ -n "$BUNDLETOOL" ]; then
  [ -f "$BUNDLETOOL" ] || { echo "--bundletool: no such file" >&2; exit 2; }
  BUNDLETOOL=$(cd "$(dirname "$BUNDLETOOL")" && pwd)/$(basename "$BUNDLETOOL")
fi

ROOT=$(cd "$(dirname "$0")/.." && pwd)
RUN=$(date -u +%Y%m%dT%H%M%SZ)-$$
mkdir -p "$CACHE/npm-cache" "$CACHE/gradle-home" "$CACHE/android-sdk" "$OUT"
CACHE=$(cd "$CACHE" && pwd)
OUT=$(cd "$OUT" && pwd)

LIMITS=(--rm --memory "$MEMORY" --memory-swap "$MEMORY" --cpus "$CPUS" --cpu-shares 256)

# The release gate, before anything is built or the lock is taken.
if [ -n "$SIGNING" ]; then
  if [ "$(git -C "$ROOT" rev-parse --show-toplevel 2>/dev/null)" = "$ROOT" ]; then
    [ -z "$(git -C "$ROOT" status --porcelain)" ] || { echo "RELEASE_GATE=fail reason=\"the checkout has uncommitted changes\""; exit 3; }
    COMMIT=$(git -C "$ROOT" rev-parse HEAD)
  else
    COMMIT=$(tr -d '[:space:]' < "$ROOT/scripts/source-commit")
  fi
  echo "== release gate for $COMMIT"
  docker run "${LIMITS[@]}" --name "filex-mobile-gate-$RUN" -v "$ROOT/scripts:/gate:ro" "$NODE_IMAGE" \
    node /gate/release-gate.mjs "$COMMIT" || { echo "== the release gate refused the commit: nothing was built or signed"; exit 3; }
fi

if [ -n "$LOCK" ]; then
  exec 9>>"$LOCK"
  echo "== waiting for $LOCK (at most ${LOCK_WAIT}s)"
  flock -w "$LOCK_WAIT" 9 || { echo "LOCK_TIMEOUT"; exit 75; }
fi
echo "== start $(date -u +%FT%TZ) run=$RUN"

if [ ! -d "$CACHE/android-sdk/platform-tools" ]; then
  echo "== copying the image's SDK into $CACHE/android-sdk"
  docker run "${LIMITS[@]}" --name "filex-mobile-sdk-$RUN" -v "$CACHE/android-sdk:/sdk" \
    "$ANDROID_IMAGE" cp -a "$SDK_PATH/." /sdk/
fi

set +e
echo "== node phase $(date -u +%FT%TZ)"
docker run "${LIMITS[@]}" --name "filex-mobile-node-$RUN" -e CI=1 -e npm_config_cache=/npm \
  -v "$ROOT:/work" -v "$CACHE/npm-cache:/npm" -w /work "$NODE_IMAGE" sh scripts/build-android.sh node
NODE_RC=$?
echo "NODE_PHASE_EXIT=$NODE_RC"

GRADLE_RC=0
if [ -f "$ROOT/android/app/src/main/assets/capacitor.config.json" ]; then
  SIGN=()
  if [ -n "$SIGNING" ]; then
    SIGN=(-e "FILEX_SIGNING=$SIGNING" --env-file "$SIGNING_ENV" -v "$KEYS:/keys:ro")
  fi
  if [ -n "$BUNDLETOOL" ]; then
    SIGN+=(-e BUNDLETOOL=/tools/bundletool.jar -v "$BUNDLETOOL:/tools/bundletool.jar:ro")
  fi
  echo "== gradle phase $(date -u +%FT%TZ)"
  docker run "${LIMITS[@]}" --name "filex-mobile-gradle-$RUN" ${SIGN[@]+"${SIGN[@]}"} \
    -e OUT=/out -e GRADLE_USER_HOME=/gradle -e ANDROID_HOME="$SDK_PATH" \
    -e "GRADLE_ARGS=-Dorg.gradle.workers.max=$CPUS" \
    -v "$ROOT:/work" -v "$CACHE/gradle-home:/gradle" -v "$CACHE/android-sdk:$SDK_PATH" -v "$OUT:/out" \
    -w /work "$ANDROID_IMAGE" sh scripts/build-android.sh gradle
  GRADLE_RC=$?
else
  echo "== no cap sync output: gradle phase skipped"
  GRADLE_RC=1
fi
echo "GRADLE_PHASE_EXIT=$GRADLE_RC"
echo "== end $(date -u +%FT%TZ)"
[ "$NODE_RC" -eq 0 ] && [ "$GRADLE_RC" -eq 0 ]
