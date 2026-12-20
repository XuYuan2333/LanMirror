#!/usr/bin/env bash
# Build a signed, installable APK without Gradle.
# Usage: ./build-apk.sh
#   ANDROID_SDK_ROOT (default: /home/user/.android-sdk)
#   JAVA_HOME        (default: /home/user/.jdk/jdk-17)
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
SDK="${ANDROID_SDK_ROOT:-/home/user/.android-sdk}"
JDK="${JAVA_HOME:-/home/user/.jdk/jdk-17}"
BT="$SDK/build-tools/34.0.0"
PLATFORM_JAR="$SDK/platforms/android-34/android.jar"
APP="$ROOT/app/src/main"
BUILD="$ROOT/build"
DIST="$ROOT/dist"
VERSION="4.18.0"
VERSION_CODE="52"
APK_NAME="LanMirror-v${VERSION}.apk"
LIBS="$ROOT/app/libs"
BCPROV="$LIBS/bcprov-jdk15to18-1.84.jar"
CONSCRYPT="$LIBS/conscrypt-classes-2.6.1.jar"
ANNOT="$LIBS/androidx-annotation-compileonly.jar"

export JAVA_HOME="$JDK"
export PATH="$JDK/bin:$PATH"

if [ ! -f "$PLATFORM_JAR" ]; then
  echo "android.jar not found: $PLATFORM_JAR" >&2
  exit 1
fi
for f in "$BCPROV" "$CONSCRYPT" "$ANNOT"; do
  if [ ! -f "$f" ]; then
    echo "required library missing: $f" >&2
    exit 1
  fi
done

rm -rf "$BUILD"
mkdir -p "$BUILD/gen" "$BUILD/classes" "$BUILD/dex" "$DIST" "$BUILD/assets"

echo "[1/7] aapt2 compile resources"
"$BT/aapt2" compile --dir "$APP/res" -o "$BUILD/res.zip"

echo "[2/7] copy assets and aapt2 link"
cp -R "$APP/assets/." "$BUILD/assets/"
"$BT/aapt2" link \
  -o "$BUILD/base.apk" \
  -I "$PLATFORM_JAR" \
  --manifest "$APP/AndroidManifest.xml" \
  -R "$BUILD/res.zip" \
  --java "$BUILD/gen" \
  -A "$BUILD/assets" \
  --auto-add-overlay \
  --min-sdk-version 26 \
  --target-sdk-version 34 \
  --version-code "$VERSION_CODE" \
  --version-name "$VERSION"

echo "[3/7] javac (app + bundled libadb/spake2 sources)"
find "$APP/java" "$BUILD/gen" -name "*.java" | sort > "$BUILD/sources.txt"
"$JDK/bin/javac" \
  -encoding UTF-8 \
  --release 8 \
  -Xlint:-options \
  -classpath "$PLATFORM_JAR:$BCPROV:$CONSCRYPT:$ANNOT" \
  -d "$BUILD/classes" \
  @"$BUILD/sources.txt"

echo "[4/7] d8 -> classes*.dex"
"$JDK/bin/jar" cf "$BUILD/classes.jar" -C "$BUILD/classes" .
"$BT/d8" --release --min-api 26 --lib "$PLATFORM_JAR" \
  --output "$BUILD/dex" \
  "$BUILD/classes.jar" "$BCPROV" "$CONSCRYPT"

echo "[5/7] package + native libs + zipalign"
cp "$BUILD/base.apk" "$BUILD/unsigned.apk"
( cd "$BUILD/dex" && zip -q "$BUILD/unsigned.apk" classes*.dex )
mkdir -p "$BUILD/native/lib/arm64-v8a"
cp "$APP/jniLibs/arm64-v8a/"*.so "$BUILD/native/lib/arm64-v8a/"
( cd "$BUILD/native" && zip -q -0 -r "$BUILD/unsigned.apk" lib )
"$BT/zipalign" -f -p 4 "$BUILD/unsigned.apk" "$BUILD/aligned.apk"

echo "[6/7] sign"
# Release signing material is kept out of git. Set LANMIRROR_KEYSTORE_PASS,
# or keep the password in signing/.keystore-pass (gitignored), or let this
# script generate a fresh local signing key + password on first build.
KEYSTORE="${LANMIRROR_KEYSTORE:-$ROOT/signing/lanmirror-release.jks}"
PASS_FILE="${LANMIRROR_KEYSTORE_PASS_FILE:-$ROOT/signing/.keystore-pass}"
STORE_PASS="${LANMIRROR_KEYSTORE_PASS:-}"
if [ -z "$STORE_PASS" ] && [ -f "$PASS_FILE" ]; then
  STORE_PASS="$(tr -d '\r\n' < "$PASS_FILE")"
fi
if [ -z "$STORE_PASS" ]; then
  if [ -f "$KEYSTORE" ]; then
    echo "missing keystore password: set LANMIRROR_KEYSTORE_PASS or create $PASS_FILE" >&2
    exit 1
  fi
  STORE_PASS="$(head -c 48 /dev/urandom | base64 | tr -dc 'A-Za-z0-9' | head -c 24)"
  mkdir -p "$(dirname "$PASS_FILE")"
  ( umask 077; printf '%s' "$STORE_PASS" > "$PASS_FILE" )
fi
if [ ! -f "$KEYSTORE" ]; then
  mkdir -p "$(dirname "$KEYSTORE")"
  "$JDK/bin/keytool" -genkeypair -v \
    -keystore "$KEYSTORE" \
    -storepass "$STORE_PASS" -keypass "$STORE_PASS" \
    -alias lanmirror -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=LanMirror, OU=Personal, O=XuYuan, L=Nanjing, C=CN" >/dev/null 2>&1
fi
"$BT/apksigner" sign \
  --ks "$KEYSTORE" --ks-key-alias lanmirror \
  --ks-pass "pass:$STORE_PASS" --key-pass "pass:$STORE_PASS" \
  --out "$DIST/$APK_NAME" \
  "$BUILD/aligned.apk"

echo "[7/7] verify"
"$BT/apksigner" verify --verbose --print-certs "$DIST/$APK_NAME"
echo
echo "APK contents:"
unzip -l "$DIST/$APK_NAME" | grep -E "classes[0-9]*\.dex|lib/arm64-v8a|assets/scrcpy-server|assets/index.html" || true
echo
echo "APK ready: $DIST/$APK_NAME"
ls -lh "$DIST/$APK_NAME"
