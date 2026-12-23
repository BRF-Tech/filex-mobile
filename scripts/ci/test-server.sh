#!/bin/sh
# A throwaway filex server for the device tests, in Docker on the CI runner:
# the published image, a local storage with a few files, an administrator
# whose password is made for this run (masked in the log, never printed).
#
#   scripts/ci/test-server.sh DIR
#
# DIR receives admin-password and the storage's files. The server listens on
# 127.0.0.1:5212, which an emulator on this machine reaches as 10.0.2.2:5212.
# FILEX_IMAGE overrides the image (default ghcr.io/brf-tech/filex:latest).
set -eu
DIR=${1:?usage: scripts/ci/test-server.sh DIR}
IMAGE=${FILEX_IMAGE:-ghcr.io/brf-tech/filex:latest}
mkdir -p "$DIR/files/Docs" "$DIR/files/Photos"
DIR=$(cd "$DIR" && pwd)
printf 'filex device tests\n' > "$DIR/files/readme.txt"
printf 'notes\n' > "$DIR/files/Docs/notes.txt"
printf 'not a photo\n' > "$DIR/files/Photos/photo.txt"
node "$(dirname "$0")/make-pdf.mjs" "$DIR/files/page.pdf"
chmod -R a+rwX "$DIR/files"

PASS=$(openssl rand -hex 20)
[ -z "${GITHUB_ACTIONS:-}" ] || echo "::add-mask::$PASS"
(
  umask 077
  printf '%s' "$PASS" > "$DIR/admin-password"
  cat > "$DIR/server.env" <<ENV
FILEX_ADMIN_EMAIL=admin@example.org
FILEX_ADMIN_PASSWORD=$PASS
FILEX_PUBLIC_URL=http://10.0.2.2:5212
FILEX_DEFAULT_STORAGE_DRIVER=local
FILEX_DEFAULT_STORAGE_PATH=/srv/files
FILEX_DEFAULT_STORAGE_NAME=Files
FILEX_DEFAULT_STORAGE_RBAC_ENABLED=false
ENV
)

docker pull --quiet "$IMAGE" >/dev/null
docker run -d --name filex-device-tests -p 127.0.0.1:5212:5212 --env-file "$DIR/server.env" \
  -v "$DIR/files:/srv/files" "$IMAGE" >/dev/null
echo "IMAGE=$(docker image inspect --format '{{index .RepoDigests 0}}' "$IMAGE")"
i=0
until curl -fsS http://127.0.0.1:5212/healthz >/dev/null 2>&1; do
  i=$((i + 1))
  if [ "$i" -ge 60 ]; then
    docker logs filex-device-tests 2>&1 | tail -50
    echo "the server did not come up in 120s" >&2
    exit 1
  fi
  sleep 2
done
echo "SERVER=http://127.0.0.1:5212 up after $((i * 2))s"
