#!/bin/bash
# microg.sh: the built-in microG (Tahap 7 fix5). Downloads the pinned
# official microG release APKs into target/microg/ and verifies their
# SHA-256, so a build never silently bundles a different file. The
# APKs themselves are not committed to this repository; they are
# fetched from the microG project's own GitHub release at build time
# and put into own.zip by tools/dist*.sh, whence the program unpacks
# them into image/system/app/ on first start. microG is free software
# under Apache-2.0 (see NOTICE); no proprietary Google Play services
# code is included anywhere.
set -e
cd "$(dirname "$0")/.."
V=v0.3.19.252432
mkdir -p target/microg
# file:sha256, from the official release artifacts
for x in \
  com.google.android.gms-252432038.apk:9538d04e2a9dec0d4bc6bf1fdc6f10fa1d538633b5c2bef828f4225ab3fe2390 \
  com.android.vending-85222538.apk:8d4cd000ea32321e6a26f5aa81781d38f9a245420a46061122564b7d284fc82e
do
  f=${x%%:*}; want=${x##*:}; out=target/microg/$f
  if [ ! -f "$out" ] || ! echo "$want  $out" | sha256sum -c - > /dev/null 2>&1; then
    echo "microG $V: downloading $f"
    curl -L --fail --retry 2 -o "$out.part" "https://github.com/microg/GmsCore/releases/download/$V/$f"
    echo "$want  $out.part" | sha256sum -c -
    mv "$out.part" "$out"
  fi
  echo "microG built-in: $out $(stat -c%s "$out") bytes sha256 verified"
done
