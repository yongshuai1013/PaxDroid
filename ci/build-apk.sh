#!/bin/bash
# Package the stage-2 APK without Gradle:
# javac -> d8 -> aapt2 link -> add dex/lib/assets -> zipalign ->
# apksigner with the fixed project key (CI secrets; see README).
# Expects out/qemu-arm, out/binderd, out/busybox-arm, out/hello-arm.
set -euo pipefail
PROJ="$(cd "$(dirname "$0")/.." && pwd)"
OUT="$PROJ/out"
WORK="${WORK:-$PROJ/.build-apk}"
mkdir -p "$WORK" "$OUT"
for f in qemu-arm binderd launcher n64probe busybox-arm hello-arm; do
  [ -f "$OUT/$f" ] || { echo "missing $OUT/$f"; exit 1; }
done

SDK="${ANDROID_HOME:-$ANDROID_SDK_ROOT}"
BT="$(ls -d "$SDK"/build-tools/*/ | sort -V | tail -1)"
PLATFORM="$(ls -d "$SDK"/platforms/android-*/ | sort -V | tail -1)"
echo "build-tools: $BT platform: $PLATFORM"

rm -rf "$WORK/classes" "$WORK/dex" "$WORK/stage"
mkdir -p "$WORK/classes" "$WORK/dex" "$WORK/stage/assets" \
         "$WORK/stage/lib/arm64-v8a"
javac -source 8 -target 8 -bootclasspath "${PLATFORM}android.jar" \
  -d "$WORK/classes" \
  $(find "$PROJ/app/src/main/java" -name '*.java')
"$BT/d8" --lib "${PLATFORM}android.jar" --output "$WORK/dex" \
  $(find "$WORK/classes" -name '*.class')
cp "$WORK/dex/classes.dex" "$WORK/stage/classes.dex"
# Guest helper dex (runs in guest via app_process, GB dalvik
# needs dex 035: d8 --min-api 9).
mkdir -p "$WORK/guest-classes" "$WORK/guest-dex"
javac -source 8 -target 8 -bootclasspath "${PLATFORM}android.jar" \
  -d "$WORK/guest-classes" \
  $(find "$PROJ/guest-helper" -name '*.java')
"$BT/d8" --min-api 9 --lib "${PLATFORM}android.jar" \
  --output "$WORK/guest-dex" \
  $(find "$WORK/guest-classes" -name '*.class')
# 0.7.10 field: app_process helper died SecurityException
# "Unable to find app for caller when getting content
# provider settings" -- AMS serves providers only to
# registered processes. Package helper as system/app apk
# (broadcast receiver); host seeds it into guest
# system/app and triggers via am broadcast post-boot.
"$BT/aapt2" link -o "$WORK/provisioned-base.apk" \
  -I "${PLATFORM}android.jar" \
  --manifest "$PROJ/guest-helper/AndroidManifest.xml" \
  --min-sdk-version 9 --target-sdk-version 9
# classes.dex must sit at apk root with that exact name:
python3 - "$WORK" <<'PYEOF'
import sys, zipfile, shutil
w=sys.argv[1]
src=zipfile.ZipFile(w+'/provisioned-base.apk')
out=zipfile.ZipFile(w+'/provisioned-unsigned.apk','w',zipfile.ZIP_DEFLATED)
for n in src.namelist():
    if n in ('provisioned-classes.dex','classes.dex'): continue
    out.writestr(n, src.read(n))
out.write(w+'/guest-dex/classes.dex','classes.dex')
out.close()
PYEOF
"$BT/zipalign" -f 4 "$WORK/provisioned-unsigned.apk" \
  "$WORK/provisioned-aligned.apk"
: "${PAXDROID_KEYSTORE_FILE:?missing signing keystore}"
"$BT/apksigner" sign --ks "$PAXDROID_KEYSTORE_FILE" \
  --ks-type PKCS12 \
  --ks-pass env:PAXDROID_KEYSTORE_PASSWORD \
  --key-pass env:PAXDROID_KEYSTORE_PASSWORD \
  --ks-key-alias "$PAXDROID_KEY_ALIAS" \
  --v1-signing-enabled true --v2-signing-enabled false \
  --v3-signing-enabled false \
  --out "$WORK/stage/assets/provisioned.apk" \
  "$WORK/provisioned-aligned.apk"
cp "$OUT/qemu-arm" "$WORK/stage/lib/arm64-v8a/libqemu.so"
cp "$OUT/binderd" "$WORK/stage/lib/arm64-v8a/libbinderd.so"
cp "$OUT/launcher" "$WORK/stage/lib/arm64-v8a/liblauncher.so"
cp "$OUT/n64probe" "$WORK/stage/lib/arm64-v8a/libn64probe.so"
cp "$OUT/busybox-arm" "$WORK/stage/assets/busybox-arm"
cp "$OUT/hello-arm" "$WORK/stage/assets/hello-arm"

"$BT/aapt2" link -o "$WORK/base.apk" \
  -I "${PLATFORM}android.jar" \
  --manifest "$PROJ/app/src/main/AndroidManifest.xml" \
  --min-sdk-version 26 --target-sdk-version 34
cd "$WORK/stage"
zip -q -r "$WORK/base.apk" classes.dex assets lib
cd "$WORK"
"$BT/zipalign" -f -p 4 base.apk aligned.apk

# Fixed long-term signing key, supplied by CI secrets. No debug
# fallback: a build without the key must fail, not silently change
# signer (that would break overlay installs).
: "${PAXDROID_KEYSTORE_FILE:?missing signing keystore}"
: "${PAXDROID_KEYSTORE_PASSWORD:?missing keystore password}"
: "${PAXDROID_KEY_ALIAS:?missing key alias}"
"$BT/apksigner" sign --ks "$PAXDROID_KEYSTORE_FILE" --ks-type PKCS12 \
  --ks-pass env:PAXDROID_KEYSTORE_PASSWORD \
  --key-pass env:PAXDROID_KEYSTORE_PASSWORD \
  --ks-key-alias "$PAXDROID_KEY_ALIAS" \
  --v1-signing-enabled true --v2-signing-enabled true \
  --v3-signing-enabled true \
  --out "$OUT/PaxDroid-stage2.apk" aligned.apk
"$BT/apksigner" verify --verbose "$OUT/PaxDroid-stage2.apk" | head -5
ls -l "$OUT/PaxDroid-stage2.apk"
sha256sum "$OUT/PaxDroid-stage2.apk"
unzip -l "$OUT/PaxDroid-stage2.apk"
