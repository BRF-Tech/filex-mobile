#!/bin/sh
# The app's page against released filex servers (scripts/real-server-test.mjs),
# in one container: builds the app, then runs the steps.
#
#   sh scripts/real-server-test.sh [STEPS]
#
#   FILEX_IMAGE      the server (default ghcr.io/brf-tech/filex:slim-v0.75.0)
#   FILEX_OLD_IMAGE  one that cannot connect a phone from a code yet, for
#                    OLD_SERVER (default ghcr.io/brf-tech/filex:slim-v0.74.1)
#   OUT              screenshots and server logs (default build/real-server)
#   NAME, MEMORY     the container's (default filex-real-server, 3g)
set -eu
ROOT=$(cd "$(dirname "$0")/.." && pwd)
OUT=${OUT:-$ROOT/build/real-server}
NAME=${NAME:-filex-real-server}
MEMORY=${MEMORY:-3g}
PLAYWRIGHT=1.66.1
mkdir -p "$OUT/shots" "$OUT/new" "$OUT/old"
take() {
  [ -x "$OUT/$2/filex" ] && return
  docker create --name "$NAME-$2" "$1" >/dev/null
  docker cp "$NAME-$2:/usr/local/bin/filex" "$OUT/$2/filex"
  docker rm "$NAME-$2" >/dev/null
}
take "${FILEX_IMAGE:-ghcr.io/brf-tech/filex:slim-v0.75.0}" new
take "${FILEX_OLD_IMAGE:-ghcr.io/brf-tech/filex:slim-v0.74.1}" old
exec docker run --rm --init --ulimit core=0 --name "$NAME" --add-host filex.test:127.0.0.1 --shm-size 512m \
  --memory "$MEMORY" --memory-swap "$MEMORY" -e ONLY="${1:-}" -e PLAYWRIGHT="$PLAYWRIGHT" -e PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD=1 \
  -v "$ROOT:/src:ro" -v "$OUT:/out" -v "$OUT/new:/new:ro" -v "$OUT/old:/old:ro" "mcr.microsoft.com/playwright:v$PLAYWRIGHT-noble" bash -euc '
  mkdir /app /w
  tar -C /src --exclude=./node_modules --exclude=./build --exclude=./android --exclude=./ios --exclude=./.git --exclude=./.claude -cf - . | tar -C /app -xf -
  cd /app
  npm ci --no-audit --no-fund --ignore-scripts 2>&1 | tail -1
  npm run build > /out/build.log 2>&1 || { tail -20 /out/build.log; exit 1; }
  cp /src/scripts/real-server-test.mjs /w/test.mjs
  cp -r /src/tests/fixtures /w/fixtures
  cd /w
  echo "{\"type\":\"module\"}" > package.json
  npm i --no-audit --no-fund "playwright@$PLAYWRIGHT" 2>&1 | tail -1
  openssl req -x509 -newkey rsa:2048 -nodes -keyout key.pem -out cert.pem -days 2 -subj /CN=localhost -addext subjectAltName=DNS:localhost,DNS:filex.test 2>/dev/null
  timeout 1200 node test.mjs'
