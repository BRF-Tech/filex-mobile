#!/bin/sh
# The CI runner's Android SDK, ready for the build: its licences accepted, so
# the Android Gradle plugin downloads what android/variables.gradle asks for
# (the API 37 platform, the build tools) on the first build.
set -eu
SDK=${ANDROID_HOME:-${ANDROID_SDK_ROOT:?no Android SDK: set ANDROID_HOME}}
MANAGER=$SDK/cmdline-tools/latest/bin/sdkmanager
[ -x "$MANAGER" ] || MANAGER=$(command -v sdkmanager)
yes | "$MANAGER" --licenses >/dev/null 2>&1 || true
"$MANAGER" --list_installed 2>/dev/null | grep -E '^ *(platforms|build-tools|platform-tools)' || true
echo "ANDROID_HOME=$SDK"
INIT=${GRADLE_USER_HOME:-$HOME/.gradle}/init.d
mkdir -p "$INIT"
cp "$(dirname "$0")/maven-mirror.gradle" "$INIT/"
