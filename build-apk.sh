#!/bin/bash
# Manual APK build (Gradle daemon gets killed in this VM, so we drive
# aapt2 + kotlinc + d8 + zipalign + apksigner directly).
# Dependencies are expected in /var/tmp/deps (see README.md).
set -euo pipefail

APP_DIR="$(cd "$(dirname "$0")" && pwd)"
JAVA_HOME="${JAVA_HOME:-$HOME/toolchain/jdk-17.0.21+9}"
ANDROID_HOME="${ANDROID_HOME:-$HOME/Android/Sdk}"
BT="$ANDROID_HOME/build-tools/36.0.0"
export PATH="$JAVA_HOME/bin:$PATH"
ANDROID_JAR="$ANDROID_HOME/platforms/android-36/android.jar"
DEPS=/var/tmp/deps
WORK=/var/tmp/rottr-mod-importer-build
KEYSTORE="$HOME/workspace/keystores-backup/rottr-mod-importer.keystore"
KEYSTORE_PASS_FILE="$HOME/workspace/keystores-backup/rottr-mod-importer.PASSWORD.txt"
OUT_APK="$HOME/workspace/your_files/ROTTR-Mod-Importer.apk"

rm -rf "$WORK"
mkdir -p "$WORK/deps" "$WORK/gen" "$WORK/classes" "$WORK/dex" "$WORK/res"

# Extract classes.jar from AAR dependencies
for aar in "$DEPS"/*.aar; do
    name="$(basename "$aar" .aar)"
    unzip -o -q "$aar" classes.jar -d "$WORK/deps/$name" || true
done

DEP_JARS=""
# Only the dependencies actually used: DocumentFile (SAF), Shizuku api/provider,
# commons-compress (+ its commons-io/lang3/codec transitives, without which
# SevenZFile dies with NoClassDefFoundError), xz and the Kotlin stdlib. No AndroidX Activity/Lifecycle:
# MainActivity extends android.app.Activity (a previous build crashed with
# NoClassDefFoundError FastSafeIterableMap from missing arch.core transitives).
for jar in \
    "$DEPS/kotlin-stdlib-2.0.21.jar" \
    "$DEPS/annotations-13.0.jar" \
    "$DEPS/commons-compress-1.27.1.jar" \
    "$DEPS/commons-io-2.16.1.jar" \
    "$DEPS/commons-lang3-3.16.0.jar" \
    "$DEPS/commons-codec-1.17.1.jar" \
    "$DEPS/xz-1.10.jar" \
    "$WORK/deps/documentfile-1.0.1/classes.jar" \
    "$WORK/deps/api-13.1.5/classes.jar" \
    "$WORK/deps/aidl-13.1.5/classes.jar" \
    "$WORK/deps/provider-13.1.5/classes.jar"; do
    DEP_JARS="$DEP_JARS:$jar"
done
DEP_JARS="${DEP_JARS#:}"

# Manifest with package attr (aapt2 manual link needs it)
sed 's|<manifest |<manifest package="com.kronos.rottrmodimporter" |' \
    "$APP_DIR/app/src/main/AndroidManifest.xml" > "$WORK/AndroidManifest.xml"

# Compile resources (strings EN default + PT-BR, theme, icon) and generate R.java
"$BT/aapt2" compile --dir "$APP_DIR/app/src/main/res" -o "$WORK/res/compiled.zip"
"$BT/aapt2" link -o "$WORK/res-only.apk" \
    -I "$ANDROID_JAR" \
    --manifest "$WORK/AndroidManifest.xml" \
    -R "$WORK/res/compiled.zip" --auto-add-overlay \
    --java "$WORK/gen" \
    --min-sdk-version 29 --target-sdk-version 35 \
    --version-code 8 --version-name 1.7

# AIDL -> Java stub
"$BT/aidl" -I"$APP_DIR/app/src/main/aidl" -o"$WORK/gen" \
    "$APP_DIR/app/src/main/aidl/com/kronos/rottrmodimporter/IFileService.aidl"

# Compile Kotlin sources
KOTLINC_CP="$DEPS/kotlin-compiler-embeddable-2.0.21.jar:$DEPS/kotlin-stdlib-2.0.21.jar:$DEPS/annotations-13.0.jar:$DEPS/kotlinx-coroutines-core-jvm-1.8.1.jar:$DEPS/trove4j-1.0.20200330.jar"
"$JAVA_HOME/bin/java" -Xmx1g -cp "$KOTLINC_CP" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
    -no-stdlib -no-reflect \
    -cp "$ANDROID_JAR:$DEP_JARS" \
    -d "$WORK/classes" \
    "$APP_DIR"/app/src/main/java/com/kronos/rottrmodimporter/*.kt \
    "$WORK"/gen/com/kronos/rottrmodimporter/IFileService.java \
    "$WORK"/gen/com/kronos/rottrmodimporter/R.java

# Compile the AIDL Java stub
"$JAVA_HOME/bin/javac" -cp "$ANDROID_JAR" -d "$WORK/classes" \
    "$WORK/gen/com/kronos/rottrmodimporter/IFileService.java"

# Dex everything
# shellcheck disable=SC2086
"$BT/d8" --release --min-api 29 --lib "$ANDROID_JAR" --output "$WORK/dex" \
    $(find "$WORK/classes" -name '*.class') \
    $(echo "$DEP_JARS" | tr ':' ' ')

# Package resources + manifest + assets
"$BT/aapt2" link -o "$WORK/unsigned.apk" \
    -I "$ANDROID_JAR" \
    --manifest "$WORK/AndroidManifest.xml" \
    -R "$WORK/res/compiled.zip" --auto-add-overlay \
    -A "$APP_DIR/app/src/main/assets" \
    --min-sdk-version 29 --target-sdk-version 35 \
    --version-code 8 --version-name 1.7

cd "$WORK/dex" && zip -q "$WORK/unsigned.apk" classes*.dex
"$BT/zipalign" -p -f 4 "$WORK/unsigned.apk" "$WORK/aligned.apk"

# Keystore (created once, never deleted)
if [ ! -f "$KEYSTORE" ]; then
    PASS="$(openssl rand -hex 16)"
    printf '%s' "$PASS" > "$KEYSTORE_PASS_FILE"
    chmod 600 "$KEYSTORE_PASS_FILE"
    "$JAVA_HOME/bin/keytool" -genkeypair -keystore "$KEYSTORE" \
        -storepass "$PASS" -keypass "$PASS" -alias rottr-mod-importer \
        -keyalg RSA -keysize 2048 -validity 10000 \
        -dname "CN=ROTTR Mod Importer, O=Kronos"
fi
PASS="$(cat "$KEYSTORE_PASS_FILE")"
mkdir -p "$(dirname "$OUT_APK")"
"$BT/apksigner" sign --ks "$KEYSTORE" --ks-pass "pass:$PASS" \
    --key-pass "pass:$PASS" --out "$OUT_APK" "$WORK/aligned.apk"
"$BT/apksigner" verify --verbose "$OUT_APK"
ls -lh "$OUT_APK"
sha256sum "$OUT_APK"
