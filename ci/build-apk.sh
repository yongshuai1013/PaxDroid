#!/bin/bash
# Package the stage-1 APK without Gradle:
# javac -> d8 -> aapt2 link -> add dex/lib/assets -> zipalign ->
# apksigner with a throwaway debug key (stage 0 only).
# Expects out/qemu-arm, out/binderd, out/busybox-arm, out/hello-arm.
set -euo pipefail
PROJ="$(cd "$(dirname "$0")/.." && pwd)"
OUT="$PROJ/out"
WORK="${WORK:-$PROJ/.build-apk}"
mkdir -p "$WORK" "$OUT"
for f in qemu-arm binderd busybox-arm hello-arm; do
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
cp "$OUT/qemu-arm" "$WORK/stage/lib/arm64-v8a/libqemu.so"
cp "$OUT/binderd" "$WORK/stage/lib/arm64-v8a/libbinderd.so"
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

if [ ! -f debug.keystore ]; then
  keytool -genkeypair -keystore debug.keystore -storepass android \
    -keypass android -alias androiddebugkey -keyalg RSA -keysize 2048 \
    -validity 10000 -dname "CN=Android Debug,O=Android,C=US" >/dev/null
fi
"$BT/apksigner" sign --ks debug.keystore --ks-pass pass:android \
  --key-pass pass:android --out "$OUT/PaxDroid-stage1.apk" aligned.apk
"$BT/apksigner" verify --verbose "$OUT/PaxDroid-stage1.apk" | head -5
ls -l "$OUT/PaxDroid-stage1.apk"
sha256sum "$OUT/PaxDroid-stage1.apk"
unzip -l "$OUT/PaxDroid-stage1.apk"
