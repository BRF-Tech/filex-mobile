#!/bin/bash
# Builds the iOS app on a Mac: GitHub's runner or anybody's MacBook.
#
#   scripts/ios/build.sh            check, simulator build with every test, unsigned device archive
#   scripts/ios/build.sh check      only say what this Mac lacks
#   scripts/ios/build.sh sim        simulator build
#   scripts/ios/build.sh test       simulator build, unit and screen tests, screenshots
#   scripts/ios/build.sh archive    device archive without a signature
#   scripts/ios/build.sh ipa        signed .ipa; for a machine that may hold the identity (docs/PLAN.md §7)
#   scripts/ios/build.sh project    describe the Xcode project again (scripts/ios/project.rb), --check only compares
#   scripts/ios/build.sh clean      show what this script left behind; clean --yes removes it
#
# It installs nothing on the Mac and writes only under build/ios and
# node_modules of this checkout. The one thing outside is the simulator it
# makes for the tests, which it deletes when they end.
#
#   DEVELOPER_DIR    another Xcode, e.g. /Applications/Xcode-27.app/Contents/Developer
#   FILEX_IOS_DEVICE simulator model (default: "iPhone 17")
#   FILEX_BINARY     a filex server to test with instead of the published one
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/../.." && pwd)
OUT="$ROOT/build/ios"
SIM_NAME="filex tests"
PROJECT="$ROOT/ios/App/App.xcodeproj"
# The server the tests run against; both architectures of one release.
FILEX_VERSION=0.74.1
FILEX_SHA_arm64=070fcaeb69e3bce8b4ee94a46d881eb87b17a87021da79efac82f339bdc7d21b
FILEX_SHA_amd64=145df0b86561933046fa5593d808ffc28f220158691855b2ffed26fd1f4ce0ce
SERVER_PID=''
SIM_ID=''
PUSH_PID=''
QR_PID=''

say() { printf '\n== %s\n' "$*"; }

# Everything missing at once, so that a borrowed Mac is prepared in one go.
check() {
  local missing=() need=${1:-25}
  [ "$(uname -s)" = Darwin ] || { echo 'iOS builds need macOS.' >&2; exit 1; }
  local xcode free node
  xcode=$(xcodebuild -version 2>/dev/null | awk 'NR==1 {print $2}') || xcode=''
  if [ -z "$xcode" ]; then missing+=("Xcode 26.4 or later (the whole app, not only the command line tools), opened once so that it finishes installing")
  elif [ "$(printf '%s\n26.4\n' "$xcode" | sort -V | head -1)" != 26.4 ]; then missing+=("Xcode 26.4 or later; this is $xcode ($(xcode-select -p))")
  else
    xcrun simctl list runtimes 2>/dev/null | grep -q '^iOS ' || missing+=('an iOS simulator: Xcode > Settings > Components > iOS')
  fi
  node=$(node -p 'process.versions.node.split(".")[0]' 2>/dev/null) || node=0
  [ "$node" -ge 22 ] || missing+=('Node.js 22 or later (nodejs.org; the .tar.gz works from any folder in PATH)')
  free=$(df -g "$ROOT" | awk 'NR==2 {print $4}')
  [ "$free" -ge "$need" ] || missing+=("$need GB free disk; there are $free GB")
  echo "macOS $(sw_vers -productVersion), Xcode ${xcode:-none}, Node $node, Ruby $(ruby -e 'print RUBY_VERSION' 2>/dev/null || echo none), $free GB free"
  if [ ${#missing[@]} -gt 0 ]; then
    echo 'This Mac still needs:' >&2
    printf '  - %s\n' "${missing[@]}" >&2
    exit 1
  fi
}

web() {
  say 'the page and Capacitor'
  export npm_config_cache="$OUT/npm" npm_config_update_notifier=false
  cd "$ROOT"
  [ -d node_modules/@capacitor/ios ] && [ -z "${CI:-}" ] && cmp -s package-lock.json "$OUT/installed-lock.json" || {
    npm ci --no-audit --no-fund
    mkdir -p "$OUT"
    cp package-lock.json "$OUT/installed-lock.json"
  }
  npm run build
  npx cap sync ios
}

# xcodebuild with every cache inside this checkout; the whole log is kept.
build() {
  local log=$1
  shift
  mkdir -p "$OUT/logs"
  if ! xcodebuild -project "$PROJECT" -scheme App -derivedDataPath "$OUT/derived" -clonedSourcePackagesDirPath "$OUT/packages" \
    -packageCachePath "$OUT/package-cache" -skipPackagePluginValidation -skipMacroValidation "$@" 2>&1 | tee "$OUT/logs/$log.log" | { grep --line-buffered -E "${LIVE:-^$ nothing}" || true; }; then
    grep -E '(error|fatal):|error -|failed|\*\*' "$OUT/logs/$log.log" | sort -u | head -80 >&2 || true
    echo "xcodebuild failed; the whole log: $OUT/logs/$log.log" >&2
    return 1
  fi
  { grep -E 'warning:' "$OUT/logs/$log.log" | grep "$ROOT/ios/App/" | sort -u | sed "s|$ROOT/||" || true; } | head -40
}

# Signed "to run locally": a simulator honours the App Group only with entitlements in the signature.
SIM_SIGNING=(CODE_SIGN_IDENTITY=- CODE_SIGNING_REQUIRED=NO CODE_SIGNING_ALLOWED=YES)

simulator_build() {
  say 'simulator build'
  build simulator -configuration Debug -IDEBuildingContinueBuildingAfterErrors=YES -destination 'generic/platform=iOS Simulator' "ARCHS=$(uname -m)" "${SIM_SIGNING[@]}" build-for-testing
}

# Sends each push message a test leaves in build/ios/push, for as long as the tests may take.
pusher() {
  local turn message
  for turn in $(seq 1 3600); do
    for message in "$OUT"/push/*.json; do
      [ -e "$message" ] || continue
      xcrun simctl push "$SIM_ID" sh.brf.filex "$message"
      rm -f "$message"
    done
    sleep 1
  done
}

finish() {
  [ -z "$PUSH_PID" ] || kill "$PUSH_PID" 2>/dev/null || true
  [ -z "$QR_PID" ] || kill "$QR_PID" 2>/dev/null || true
  [ -z "$SERVER_PID" ] || kill "$SERVER_PID" 2>/dev/null || true
  [ -z "$SIM_ID" ] || { xcrun simctl shutdown "$SIM_ID" 2>/dev/null; xcrun simctl delete "$SIM_ID" 2>/dev/null; } || true
}

# A filex server of this run's own, on this Mac's loopback only.
server() {
  local dir="$OUT/server" arch want binary pass i=0
  arch=$(uname -m | sed 's/x86_64/amd64/')
  mkdir -p "$dir"
  binary=${FILEX_BINARY:-$dir/filex-$FILEX_VERSION}
  if [ ! -x "$binary" ]; then
    want=FILEX_SHA_$arch
    curl -fsSL -o "$binary.part" "https://github.com/BRF-Tech/filex/releases/download/v$FILEX_VERSION/filex-darwin-$arch"
    [ "$(shasum -a 256 "$binary.part" | cut -d' ' -f1)" = "${!want}" ] || { echo 'the filex server does not match its checksum' >&2; exit 1; }
    chmod +x "$binary.part"
    mv "$binary.part" "$binary"
  fi
  rm -rf "$OUT/server-data"
  mkdir -p "$OUT/server-data/files/Docs" "$OUT/server-data/files/Photos" "$OUT/server-data/data"
  printf 'filex device tests\n' > "$OUT/server-data/files/readme.txt"
  printf 'notes\n' > "$OUT/server-data/files/Docs/notes.txt"
  printf 'not a photo\n' > "$OUT/server-data/files/Photos/photo.txt"
  pass=$(openssl rand -hex 20)
  [ -z "${GITHUB_ACTIONS:-}" ] || echo "::add-mask::$pass"
  # The tests read these through xcodebuild (TEST_RUNNER_ is taken off).
  export TEST_RUNNER_FILEX_SERVER=http://127.0.0.1:5212 TEST_RUNNER_FILEX_EMAIL=admin@example.org TEST_RUNNER_FILEX_PASSWORD="$pass" \
    TEST_RUNNER_FILEX_FILES="$OUT/server-data/files" TEST_RUNNER_FILEX_PUSH="$OUT/push"
  if curl -fsS http://127.0.0.1:5212/healthz >/dev/null 2>&1; then echo 'something already listens on 127.0.0.1:5212' >&2; exit 1; fi
  (
    cd "$OUT/server-data"
    export FILEX_ADMIN_EMAIL=admin@example.org FILEX_ADMIN_PASSWORD="$pass" FILEX_PUBLIC_URL=http://127.0.0.1:5212 \
      FILEX_LISTEN=127.0.0.1:5212 FILEX_DATA_DIR="$OUT/server-data/data" FILEX_DEFAULT_STORAGE_DRIVER=local \
      FILEX_DEFAULT_STORAGE_PATH="$OUT/server-data/files" FILEX_DEFAULT_STORAGE_NAME=Files FILEX_DEFAULT_STORAGE_RBAC_ENABLED=false
    exec "$binary" serve
  ) > "$OUT/logs/server.log" 2>&1 &
  SERVER_PID=$!
  until curl -fsS http://127.0.0.1:5212/healthz >/dev/null 2>&1; do
    i=$((i + 1))
    [ "$i" -lt 60 ] && kill -0 "$SERVER_PID" 2>/dev/null || { tail -30 "$OUT/logs/server.log" >&2; echo 'the filex server did not come up' >&2; exit 1; }
    sleep 1
  done
  echo "filex $("$binary" version 2>/dev/null | head -1) on 127.0.0.1:5212"
  # In front of it, the codes that connect a phone (until the published server has them).
  export TEST_RUNNER_FILEX_QR=http://127.0.0.1:5214
  FILEX_EMAIL=admin@example.org FILEX_PASSWORD="$pass" node "$ROOT/scripts/lib/device-qr-server.mjs" \
    --upstream http://127.0.0.1:5212 --port 5214 > "$OUT/logs/device-qr.log" 2>&1 &
  QR_PID=$!
}

run_tests() {
  local name=$1
  shift
  LIVE='^Test (Case|Suite).*(started|passed|failed|skipped)|error: |Executed [0-9]+ tests' \
    build "$name" -configuration Debug -destination "platform=iOS Simulator,id=$SIM_ID" -resultBundlePath "$OUT/$name.xcresult" \
    -parallel-testing-enabled NO -test-timeouts-enabled YES -default-test-execution-time-allowance 600 "${SIM_SIGNING[@]}" "$@" test-without-building
}

# After a failure: whether the app, an extension or iOS's file service crashed or was ended, and what iOS says of the install.
crashes() {
  local dir="$OUT/logs/crashes" reports=~/Library/Logs/DiagnosticReports
  mkdir -p "$dir"
  find "$reports" "$HOME/Library/Developer/CoreSimulator/Devices/$SIM_ID/data/Library/Logs/CrashReporter" -type f \
    \( -name 'App*' -o -name 'Files*' -o -name 'fileproviderd*' -o -name 'PhotoBackup*' -o -name 'Notify*' -o -name 'Share*' \) \
    -newer "$OUT/server-data" -exec cp {} "$dir/" \; 2>/dev/null || true
  echo "crash reports: $(find "$dir" -type f | wc -l | tr -d ' ')"
  xcrun simctl spawn "$SIM_ID" log show --last 30m --style compact --info --predicate \
    'process IN {"lsd", "installd", "installcoordinationd", "pkd", "runningboardd", "ReportCrash", "SpringBoard", "launchd_sim"} AND eventMessage CONTAINS "sh.brf.filex"' \
    2>/dev/null | tail -20000 > "$OUT/logs/installs.log" || true
}

simulator_test() {
  local code=0 model=${FILEX_IOS_DEVICE:-iPhone 17} old
  trap finish EXIT
  say 'a filex server and a simulator for the tests'
  server
  # Left by a run that was cut short.
  for old in $(xcrun simctl list devices | grep -F "$SIM_NAME (" | grep -oE '[0-9A-F-]{36}'); do xcrun simctl delete "$old"; done
  SIM_ID=$(xcrun simctl create "$SIM_NAME" "$model")
  xcrun simctl bootstatus "$SIM_ID" -b | tail -1
  rm -rf "$OUT/push"
  mkdir -p "$OUT/push"
  pusher > "$OUT/logs/push.log" 2>&1 &
  PUSH_PID=$!
  rm -rf "$OUT"/*.xcresult "$OUT/screenshots"
  local photos=FilexTests/ServerTests/testBacksUpTheCameraRoll update=FilexTests/UpdateTests
  say 'tests without a screen'
  run_tests unit -only-testing:FilexTests "-skip-testing:$photos" "-skip-testing:$update" || code=$?
  say 'tests on the screen'
  # Again what failed, twice at most: a shared Mac now and then takes minutes over
  # one tap, and minutes to know a newly installed extension.
  run_tests screen -only-testing:FilexUITests -retry-tests-on-failure -test-iterations 3 || code=$?
  run_tests photos "-only-testing:$photos" || code=$?
  # Each run installs the app again, as an update does: over the place the last
  # screen test turned on. A process iOS does not tell of that place is ended
  # and started again (UpdateTests.ready); no other failure is tried again.
  local again=(-retry-tests-on-failure -test-iterations 6 -test-repetition-relaunch-enabled YES)
  run_tests before "-only-testing:$update/testBefore" "${again[@]}" || code=$?
  run_tests after "-only-testing:$update/testAfter" "${again[@]}" || code=$?
  # What the extensions said, as they have no screen.
  xcrun simctl spawn "$SIM_ID" log show --last 90m --style compact --predicate \
    'subsystem == "sh.brf.filex" OR (subsystem CONTAINS "FileProvider" AND (messageType >= 16 OR eventMessage CONTAINS "sh.brf.filex"))' \
    2>/dev/null | tail -20000 > "$OUT/logs/extensions.log" || true
  [ "$code" = 0 ] || crashes
  xcrun xcresulttool export attachments --path "$OUT/screen.xcresult" --output-path "$OUT/screenshots" >/dev/null || true
  return "$code"
}

archive() {
  say 'device archive, unsigned'
  rm -rf "$OUT/filex.xcarchive"
  build archive -configuration Release -IDEBuildingContinueBuildingAfterErrors=YES -destination 'generic/platform=iOS' -archivePath "$OUT/filex.xcarchive" \
    CODE_SIGNING_ALLOWED=NO CODE_SIGNING_REQUIRED=NO CODE_SIGN_IDENTITY= archive
  local app="$OUT/filex.xcarchive/Products/Applications/App.app"
  find "$app" -name '*.appex' -maxdepth 2 | sed "s|$app/||"
  /usr/libexec/PlistBuddy -c 'Print CFBundleShortVersionString' -c 'Print CFBundleVersion' "$app/Info.plist"
  du -sh "$app"
}

# The identity comes from the environment and is used from memory of this
# process and one key file; a borrowed Mac never sees it.
ipa() {
  : "${APPLE_TEAM_ID:?the ten characters of the Apple team}" "${ASC_KEY_PATH:?path of the App Store Connect .p8 key}" \
    "${ASC_KEY_ID:?id of that key}" "${ASC_ISSUER_ID:?issuer of that key}"
  local auth=(-allowProvisioningUpdates -authenticationKeyPath "$ASC_KEY_PATH" -authenticationKeyID "$ASC_KEY_ID"
    -authenticationKeyIssuerID "$ASC_ISSUER_ID")
  say 'signed .ipa'
  rm -rf "$OUT/filex-signed.xcarchive" "$OUT/ipa"
  build signed -configuration Release -destination 'generic/platform=iOS' -archivePath "$OUT/filex-signed.xcarchive" \
    "${auth[@]}" "DEVELOPMENT_TEAM=$APPLE_TEAM_ID" archive
  cat > "$OUT/export.plist" <<PLIST
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
<key>method</key><string>app-store-connect</string>
<key>destination</key><string>export</string>
<key>signingStyle</key><string>automatic</string>
<key>teamID</key><string>$APPLE_TEAM_ID</string>
<key>manageAppVersionAndBuildNumber</key><false/>
</dict></plist>
PLIST
  xcodebuild -exportArchive -archivePath "$OUT/filex-signed.xcarchive" -exportPath "$OUT/ipa" \
    -exportOptionsPlist "$OUT/export.plist" "${auth[@]}" > "$OUT/logs/export.log" 2>&1 || { grep -E 'error' "$OUT/logs/export.log" >&2; return 1; }
  ls -l "$OUT/ipa"
}

project() {
  export GEM_HOME="$OUT/gems"
  gem list -i '^xcodeproj$' -v 1.28.1 >/dev/null || gem install xcodeproj -v 1.28.1 --no-document
  ruby "$ROOT/scripts/ios/project.rb" "$@"
}

clean() {
  local left=("$OUT" "$ROOT/node_modules" "$ROOT/dist" "$ROOT/ios/App/App/public")
  du -sh "${left[@]}" 2>/dev/null || true
  xcrun simctl list devices | grep -F "$SIM_NAME (" || true
  [ "${1:-}" = --yes ] || { echo 'scripts/ios/build.sh clean --yes removes these.'; return; }
  local old
  for old in $(xcrun simctl list devices | grep -F "$SIM_NAME (" | grep -oE '[0-9A-F-]{36}'); do xcrun simctl delete "$old"; done
  rm -rf "${left[@]:?}"
}

command=${1:-all}
[ $# -eq 0 ] || shift
case $command in
  check) check ;;
  sim) check 12; web; simulator_build ;;
  test) check 20; web; simulator_build; simulator_test ;;
  archive) check 12; web; archive ;;
  ipa) check 12; web; ipa ;;
  all) check; web; simulator_build; simulator_test; archive ;;
  project) project "$@" ;;
  clean) clean "$@" ;;
  *) sed -n '2,/^set /p' "$0" | sed '$d;s/^# \{0,1\}//'; exit 2 ;;
esac
