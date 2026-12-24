#!/bin/sh
# Two throwaway filex servers for the store screenshots, in Docker on the CI
# runner: one in English, one in Turkish, behind https with a certificate of a
# CA made for this run (the app trusts a CA the phone's owner installed, and
# screens.mjs installs this one on the emulator).
#
#   scripts/store/server.sh DIR
#
# DIR receives admin-password, ca.pem and one storage per language. Names, all
# reserved for examples (RFC 2606):
#   en  files.example.com, home.example.com       api http://127.0.0.1:5221
#   tr  dosyalar.example.com, ev.example.com      api http://127.0.0.1:5222
# The names point at 10.0.2.2, this machine as an emulator sees it: the
# emulator asks this machine's resolver, which reads /etc/hosts.
# FILEX_IMAGE overrides the image (default ghcr.io/brf-tech/filex:latest).
set -eu
DIR=${1:?usage: scripts/store/server.sh DIR}
IMAGE=${FILEX_IMAGE:-ghcr.io/brf-tech/filex:latest}
NAMES='files.example.com home.example.com dosyalar.example.com ev.example.com'
mkdir -p "$DIR/en" "$DIR/tr" "$DIR/tls"
DIR=$(cd "$DIR" && pwd)
chmod a+rwX "$DIR/en" "$DIR/tr"

(
  umask 077
  openssl rand -hex 20 | tr -d '\n' > "$DIR/admin-password"
)
[ -z "${GITHUB_ACTIONS:-}" ] || echo "::add-mask::$(cat "$DIR/admin-password")"

openssl req -x509 -newkey rsa:2048 -nodes -days 3 -subj '/CN=filex screenshots CA' \
  -addext 'basicConstraints=critical,CA:TRUE' -addext 'keyUsage=critical,keyCertSign' \
  -keyout "$DIR/tls/ca.key" -out "$DIR/ca.pem" 2>/dev/null
openssl req -newkey rsa:2048 -nodes -subj '/CN=files.example.com' -keyout "$DIR/tls/site.key" -out "$DIR/tls/site.csr" 2>/dev/null
san=
for n in $NAMES; do san="$san${san:+,}DNS:$n"; done
printf 'subjectAltName=%s\nextendedKeyUsage=serverAuth\n' "$san" > "$DIR/tls/site.ext"
openssl x509 -req -in "$DIR/tls/site.csr" -CA "$DIR/ca.pem" -CAkey "$DIR/tls/ca.key" -CAcreateserial -days 3 \
  -extfile "$DIR/tls/site.ext" -out "$DIR/tls/site.pem" 2>/dev/null
chmod a+r "$DIR/tls/site.key"

docker network create filex-store >/dev/null
docker pull --quiet "$IMAGE" >/dev/null
echo "IMAGE=$(docker image inspect --format '{{index .RepoDigests 0}}' "$IMAGE")"

# start LANG PORT EMAIL ADDRESS STORAGE
start() {
  (
    umask 077
    cat > "$DIR/$1.env" <<ENV
FILEX_ADMIN_EMAIL=$3
FILEX_ADMIN_PASSWORD=$(cat "$DIR/admin-password")
FILEX_PUBLIC_URL=https://$4
FILEX_DEFAULT_STORAGE_DRIVER=local
FILEX_DEFAULT_STORAGE_PATH=/srv/files
FILEX_DEFAULT_STORAGE_NAME=$5
FILEX_DEFAULT_STORAGE_RBAC_ENABLED=false
ENV
  )
  docker run -d --name "filex-store-$1" --network filex-store -p "127.0.0.1:$2:5212" --env-file "$DIR/$1.env" \
    -v "$DIR/$1:/srv/files" "$IMAGE" >/dev/null
}
start en 5221 alex@example.com files.example.com Files
start tr 5222 deniz@example.com dosyalar.example.com Dosyalar

cat > "$DIR/tls/Caddyfile" <<'CADDY'
{
  admin off
  auto_https off
}
https://files.example.com, https://home.example.com {
  tls /tls/site.pem /tls/site.key
  reverse_proxy filex-store-en:5212
}
https://dosyalar.example.com, https://ev.example.com {
  tls /tls/site.pem /tls/site.key
  reverse_proxy filex-store-tr:5212
}
CADDY
docker run -d --name filex-store-tls --network filex-store -p 127.0.0.1:443:443 \
  -v "$DIR/tls:/tls:ro" caddy:2 caddy run --config /tls/Caddyfile --adapter caddyfile >/dev/null

for n in $NAMES; do echo "10.0.2.2 $n"; done | sudo tee -a /etc/hosts >/dev/null

for check in en:5221:files.example.com tr:5222:dosyalar.example.com; do
  port=${check#*:}
  name=${port#*:}
  port=${port%%:*}
  i=0
  until curl -fsS "http://127.0.0.1:$port/healthz" >/dev/null 2>&1 \
    && curl -fsS --cacert "$DIR/ca.pem" --resolve "$name:443:127.0.0.1" "https://$name/healthz" >/dev/null 2>&1; do
    i=$((i + 1))
    if [ "$i" -ge 60 ]; then
      docker logs filex-store-tls 2>&1 | tail -20
      docker logs "filex-store-${check%%:*}" 2>&1 | tail -30
      echo "$name did not come up in 120s" >&2
      exit 1
    fi
    sleep 2
  done
  echo "SERVER=https://$name up"
done
