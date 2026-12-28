#!/bin/bash
# Manual APK build (no Gradle). Needs: JDK 17, Android SDK build-tools + platform android-36.
set -e
SDK="${ANDROID_SDK:-/opt/android-sdk}"
BT="$SDK/build-tools/36.0.0"
PLAT="$SDK/platforms/android-29/android.jar"
APP="$(cd "$(dirname "$0")" && pwd)"
OUT="$APP/build"
rm -rf "$OUT"; mkdir -p "$OUT/gen/com/qqvault/app" "$OUT/classes" "$OUT/dex"
# Distro aapt (v1) is used because SDK aapt2 here is x86_64; Android 29 platform jar is the newest
# resource table it can parse. All APIs used by the app are <= 29; targetSdk=29 is fine for sideloading.
aapt package -f -m -J "$OUT/gen" -M "$APP/AndroidManifest.xml" -S "$APP/res" -A "$APP/assets" -I "$PLAT" -F "$OUT/base.apk" --min-sdk-version 26 --target-sdk-version 29 --version-code 10 --version-name 1.3.2
find "$APP/java" "$OUT/gen" -name '*.java' > "$OUT/sources.txt"
javac --release 8 -encoding UTF-8 -cp "$PLAT" -d "$OUT/classes" @"$OUT/sources.txt"
jar cf "$OUT/app.jar" -C "$OUT/classes" .
"$BT/d8" --release --lib "$PLAT" --min-api 26 --output "$OUT/dex" "$OUT/app.jar"
KS="$APP/qqvault.keystore"
if [ ! -f "$KS" ]; then
  keytool -genkeypair -keystore "$KS" -alias qqvault -keyalg RSA -keysize 2048 -validity 10000 \
    -storepass qqvault123 -keypass qqvault123 -dname "CN=QQVault, OU=Dev, O=Dev, C=CN" >/dev/null 2>&1
fi
cp "$OUT/base.apk" "$OUT/unaligned.apk"
cd "$OUT" && zip -q -j unaligned.apk dex/classes.dex
zl="$(command -v zipalign || true)"; [ -n "$zl" ] || zl="$BT/zipalign"
"$zl" -f 4 "$OUT/unaligned.apk" "$OUT/aligned.apk"
asg="$(command -v apksigner || true)"; [ -n "$asg" ] || asg="$BT/apksigner"
"$asg" sign --ks "$KS" --ks-pass pass:qqvault123 --key-pass pass:qqvault123 --out "$OUT/qqvault.apk" "$OUT/aligned.apk"
echo "APK: $OUT/qqvault.apk"
ls -la "$OUT/qqvault.apk"
