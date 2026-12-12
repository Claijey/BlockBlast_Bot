#!/usr/bin/env bash
set -euo pipefail

PROJECT_DIR="$(cd "$(dirname "$0")" && pwd)"
if [ -z "${ANDROID_JAR:-}" ]; then
    for cand in \
        "${ANDROID_SDK_ROOT:-}/platforms"/android-*/android.jar \
        "${ANDROID_HOME:-}/platforms"/android-*/android.jar \
        /usr/local/lib/android/sdk/platforms/android-*/android.jar \
        "$HOME/Android/Sdk/platforms"/android-*/android.jar \
        "$HOME/antigravity/blissful-borg/android-sdk/android.jar"; do
        if [ -f "$cand" ]; then
            ANDROID_JAR="$cand"
        fi
    done
fi

if [ ! -f "$ANDROID_JAR" ]; then
    echo "ERROR: android.jar not found at $ANDROID_JAR" >&2
    exit 1
fi

cd "$PROJECT_DIR"

echo "=== [1/7] Cleaning & preparing build directories ==="
rm -rf build
mkdir -p build/gen build/obj build/dex build/apk

echo "=== [2/7] Generating R.java (aapt) ==="
aapt package -f -m \
    -J build/gen \
    -M AndroidManifest.xml \
    -S res \
    -I "$ANDROID_JAR"

echo "=== [3/7] Compiling Java sources (javac) ==="
JAVA_FILES=$(find build/gen src -name "*.java")
javac -encoding UTF-8 \
    -source 1.8 -target 1.8 \
    -cp "$ANDROID_JAR:build/gen" \
    -d build/obj \
    $JAVA_FILES

echo "=== [4/7] Converting bytecode to DEX (d8) ==="
CLASS_FILES=$(find build/obj -name "*.class")
d8 --min-api 30 \
    --output build/dex \
    --lib "$ANDROID_JAR" \
    $CLASS_FILES

echo "=== [5/7] Packaging unsigned APK (aapt) ==="
aapt package -f \
    -M AndroidManifest.xml \
    -S res \
    -A assets \
    -I "$ANDROID_JAR" \
    -F build/apk/BlockBlastBot.unsigned.apk

(cd build/dex && aapt add "$PROJECT_DIR/build/apk/BlockBlastBot.unsigned.apk" classes.dex)

echo "=== [6/7] Aligning APK (zipalign) ==="
zipalign -f -p 4 \
    build/apk/BlockBlastBot.unsigned.apk \
    build/apk/BlockBlastBot.aligned.apk

echo "=== [7/7] Signing & verifying APK (apksigner) ==="
if [ ! -f debug.keystore ]; then
    keytool -genkeypair -v \
        -keystore debug.keystore \
        -storepass android \
        -alias androiddebugkey \
        -keypass android \
        -keyalg RSA \
        -keysize 2048 \
        -validity 10000 \
        -dname "CN=BlockBlastBot, O=BlockBlast, C=TR"
fi

apksigner sign \
    --ks debug.keystore \
    --ks-pass pass:android \
    --ks-key-alias androiddebugkey \
    --out BlockBlastBot.apk \
    build/apk/BlockBlastBot.aligned.apk

apksigner verify --verbose BlockBlastBot.apk

cp -f BlockBlastBot.apk /storage/emulated/0/Download/BlockBlastBot.apk || true

echo "=================================================="
echo "SUCCESS: $PROJECT_DIR/BlockBlastBot.apk"
echo "COPY:    /storage/emulated/0/Download/BlockBlastBot.apk"
echo "=================================================="
