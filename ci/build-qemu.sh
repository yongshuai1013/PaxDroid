#!/bin/bash
# Build qemu-arm (QEMU 8.2.4 + SENSES patches) as a fully static
# musl aarch64 binary, inside an Alpine 3.20 aarch64 chroot.
# Runs on an arm64 Linux host with sudo (GitHub ubuntu-24.04-arm).
# Written for PaxDroid CI; the approach (Alpine chroot for static
# glib+musl, pinned inputs with sha256) follows the SENSES build.
set -euo pipefail

VER=8.2.4
QEMU_SHA256=ecf5537feab92641b99d7482f551f2195d3a5bd34acef9d52bfbff353a607397
ALPINE_ROOTFS=alpine-minirootfs-3.20.10-aarch64.tar.gz
ALPINE_SHA256=61ac877fdbcee6914731bc22a4ed5668ea3470f201f97a7078931c48b71bbeec
ALPINE_BASE=https://dl-cdn.alpinelinux.org/alpine/v3.20/releases/aarch64

PROJ="$(cd "$(dirname "$0")/.." && pwd)"
WORK="${WORK:-$PROJ/.build}"
ALP="$WORK/alpine"
OUT="$PROJ/out"
mkdir -p "$WORK" "$OUT"

echo "host: $(uname -m) $(uname -sr)"
[ "$(uname -m)" = aarch64 ] || { echo "need aarch64 host"; exit 1; }

if [ ! -d "$ALP" ]; then
  curl -fsSL "$ALPINE_BASE/$ALPINE_ROOTFS" -o "$WORK/alp.tar.gz"
  echo "$ALPINE_SHA256  $WORK/alp.tar.gz" | sha256sum -c -
  mkdir -p "$ALP"
  sudo tar xzf "$WORK/alp.tar.gz" -C "$ALP"
fi
sudo cp -f /etc/resolv.conf "$ALP/etc/resolv.conf"
mountpoint -q "$ALP/proc" || sudo mount -t proc proc "$ALP/proc"
mountpoint -q "$ALP/dev"  || sudo mount --bind /dev "$ALP/dev"

sudo rm -rf "$ALP/root/patches" "$ALP/root/src" "$ALP/root/out"
sudo mkdir -p "$ALP/root/patches" "$ALP/root/src" "$ALP/root/out"
sudo cp -f "$PROJ"/qemu/patches/*.patch "$ALP/root/patches/"
sudo cp -f "$PROJ"/qemu/src/* "$ALP/root/src/"
sudo ls "$ALP/root/patches" | wc -l

cat > "$WORK/inner-build.sh" <<'INNER'
#!/bin/sh
set -eu
VER=8.2.4
QEMU_SHA256=ecf5537feab92641b99d7482f551f2195d3a5bd34acef9d52bfbff353a607397
apk update -q
apk add -q build-base meson samurai pkgconf python3 py3-pip \
    py3-setuptools py3-distlib bison flex linux-headers \
    glib-dev glib-static zlib-static curl tar xz file
cd /root
[ -f "q-$VER.tar.xz" ] || curl -fsSL \
  "https://download.qemu.org/qemu-$VER.tar.xz" -o "q-$VER.tar.xz"
echo "$QEMU_SHA256  q-$VER.tar.xz" | sha256sum -c -
rm -rf "qemu-$VER"
tar xf "q-$VER.tar.xz"
cd "qemu-$VER"
for p in /root/patches/*.patch; do
  patch -p1 -N < "$p" >/dev/null || { echo "patch failed: $p"; exit 1; }
done
echo "patches applied: $(ls /root/patches/*.patch | wc -l)"
cp -f /root/src/* linux-user/
mkdir -p build-static && cd build-static
../configure --static --target-list=arm-linux-user \
  --disable-system --disable-tools --disable-docs \
  --disable-guest-agent --disable-werror \
  --without-default-features --extra-cflags=-O3 \
  --extra-ldflags=-Wl,-z,max-page-size=16384 --enable-lto
ninja qemu-arm
mkdir -p /root/out
cp -f qemu-arm /root/out/qemu-arm-dbg
cp -f qemu-arm /root/out/qemu-arm
strip /root/out/qemu-arm
ls -l /root/out/qemu-arm
file /root/out/qemu-arm
{
  echo "BUILD-MANIFEST for PaxDroid qemu-arm (libqemu.so)"
  echo "qemu version:   $VER"
  echo "qemu tarball:   qemu-$VER.tar.xz sha256 $QEMU_SHA256"
  echo "alpine rootfs:  alpine-minirootfs-3.20.10-aarch64.tar.gz"
  echo "configure:      --static --target-list=arm-linux-user"
  echo "                --without-default-features -O3 --enable-lto"
  echo "== apk info -v (build chroot)"
  apk info -v | sort
  echo "== patches: $(ls /root/patches/*.patch | wc -l), sha256"
  (cd /root/patches && sha256sum *.patch)
  echo "== src files, sha256"
  (cd /root/src && sha256sum *)
  echo "== result, sha256"
  (cd /root/out && sha256sum qemu-arm qemu-arm-dbg)
} > /root/out/BUILD-MANIFEST.txt
INNER
sudo cp "$WORK/inner-build.sh" "$ALP/root/build.sh"
sudo chroot "$ALP" /bin/sh /root/build.sh

sudo cp -f "$ALP/root/out/qemu-arm" "$OUT/qemu-arm"
sudo cp -f "$ALP/root/out/BUILD-MANIFEST.txt" "$OUT/BUILD-MANIFEST.txt"
sudo chmod 755 "$OUT/qemu-arm"
ls -l "$OUT/qemu-arm"
"$OUT/qemu-arm" --version | head -1
echo "qemu build done"
