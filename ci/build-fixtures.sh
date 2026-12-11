#!/bin/bash
# Build ARM32 static test fixtures (busybox + hello) from source with
# the distro armhf cross gcc, static. Runs on x86_64 Linux.
# These are test fixtures for stage 0, not a guest system image.
set -euo pipefail
PROJ="$(cd "$(dirname "$0")/.." && pwd)"
WORK="${WORK:-$PROJ/.build-fixtures}"
OUT="$PROJ/out"
mkdir -p "$WORK" "$OUT"
cd "$WORK"

# musl.cc is unreachable from GitHub runners (connect timeout,
# run 48694020398); use the distro armhf cross gcc and link static.
# glibc static is fine for these fixtures (uname/ls/echo/hello).
if ! command -v arm-linux-gnueabihf-gcc >/dev/null; then
  sudo apt-get update -q
  sudo apt-get install -y -q gcc-arm-linux-gnueabihf
fi
CROSS=arm-linux-gnueabihf-
${CROSS}gcc --version | head -1

BB=busybox-1.36.1
BB_SHA256=b8cc24c9574d809e7279c3be349795c5d5ceb6fdf19ca709f80cde50e47de314
if [ ! -d "$BB" ]; then
  curl -fsSL "https://busybox.net/downloads/$BB.tar.bz2" -o "$BB.tar.bz2"
  echo "$BB_SHA256  $BB.tar.bz2" | sha256sum -c -
  tar xjf "$BB.tar.bz2"
fi
cd "$BB"
make defconfig >/dev/null
sed -i 's/^# CONFIG_STATIC is not set/CONFIG_STATIC=y/' .config
sed -i 's/^CONFIG_FEATURE_SUID=y/# CONFIG_FEATURE_SUID is not set/' .config
# tc applet needs kernel headers newer than musl cross ships; drop it.
sed -i 's/^CONFIG_TC=y/# CONFIG_TC is not set/' .config
make -j"$(nproc)" CROSS_COMPILE="$CROSS" >/dev/null
cp -f busybox "$OUT/busybox-arm"
cd "$WORK"
${CROSS}gcc -static -O2 -o "$OUT/hello-arm" "$PROJ/fixtures/hello.c"
file "$OUT/busybox-arm" "$OUT/hello-arm"
ls -l "$OUT/busybox-arm" "$OUT/hello-arm"
sha256sum "$OUT/busybox-arm" "$OUT/hello-arm"
