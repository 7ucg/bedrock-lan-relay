#!/bin/sh
# Baut NetherNetProxy (MIT, FlowLabsWorks) fuer Android und legt es als libnnproxy.so in die App.
# Aufruf: native/build.sh   (braucht git und Go 1.25+)
set -eu
HERE="$(cd "$(dirname "$0")" && pwd)"
REPO=https://github.com/FlowLabsWorks/NetherNetProxy.git
COMMIT=2dd77a2c34402c264b5da4b495ce7adc0a32b390   # gelesen und geprueft (siehe native/README.md)
OUT="$HERE/../app/src/main/jniLibs/arm64-v8a"
TMP="$(mktemp -d)"; trap 'rm -rf "$TMP"' EXIT
git clone -q "$REPO" "$TMP/src"
git -C "$TMP/src" checkout -q "$COMMIT"
[ "$(git -C "$TMP/src" rev-parse HEAD)" = "$COMMIT" ] || { echo "Commit stimmt nicht mit dem Pin ueberein" >&2; exit 1; }
cp "$HERE/dns_override.go" "$TMP/src/cmd/nethernet-proxy/"
git -C "$TMP/src" apply "$HERE/local-ips.patch" "$HERE/bridge-transfer.patch"
mkdir -p "$OUT"
( cd "$TMP/src" && CGO_ENABLED=0 GOOS=android GOARCH=arm64 go build -trimpath -ldflags="-s -w" -o "$OUT/libnnproxy.so" ./cmd/nethernet-proxy )
ls -l "$OUT/libnnproxy.so"
