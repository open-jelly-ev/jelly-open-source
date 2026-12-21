#!/bin/bash
# Build manual do Jelly Dashcam: aapt2 -> javac -> d8 -> zipalign -> apksigner.
# Assina com a testkey platform do AOSP (keys/) — vira platform-signed
# na IHU629G (build test-keys), herdando android.uid.system + perms signature.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
APP="$ROOT/dashcam"
OUT="$APP/build"
SRC="$APP/src/main"
PKG_JAR=""

SDK="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
BT="$(ls -d "$SDK"/build-tools/*/ | sort -V | tail -1)"
PLAT="$(ls -d "$SDK"/platforms/*/ | sort -V | tail -1)"
ANDROID_JAR="$PLAT/android.jar"

# JDK: prefere homebrew openjdk, cai no JBR do Android Studio
if [ -z "${JAVA_HOME:-}" ]; then
    if [ -x /opt/homebrew/opt/openjdk/libexec/openjdk.jdk/Contents/Home/bin/javac ]; then
        JAVA_HOME=/opt/homebrew/opt/openjdk/libexec/openjdk.jdk/Contents/Home
    elif [ -x "/Applications/Android Studio.app/Contents/jbr/Contents/Home/bin/javac" ]; then
        JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"
    fi
fi
JAVAC="$JAVA_HOME/bin/javac"
export PATH="$JAVA_HOME/bin:$BT:$PATH"

KEYS="$ROOT/keys"
APK_UNSIGNED="$OUT/app-unsigned.apk"
APK_ALIGNED="$OUT/app-aligned.apk"
APK="$OUT/jellydashcam.apk"

# WebRTC (sentinela): AAR do GetStream pinado + sha256 — classes.jar vira
# classpath do javac/input do d8, libjingle .so vai para lib/<abi>/ do apk.
WEBRTC_VER=1.3.10
WEBRTC_SHA256=afa3b0feaa2902f6ece10e67ce3b7e6d9def18a86b73f0c6a524209cb938aa96
WEBRTC_AAR="$APP/vendor/stream-webrtc-android-$WEBRTC_VER.aar"
WEBRTC_DIR="$OUT/webrtc"

echo "SDK=$SDK"
echo "build-tools=$BT"
echo "platform=$PLAT"
echo "javac=$("$JAVAC" --version 2>&1 | head -1)"

rm -rf "$OUT"
mkdir -p "$OUT/classes" "$OUT/gen" "$OUT/res" "$WEBRTC_DIR"
mkdir -p "$APP/vendor"

echo "== webrtc aar ($WEBRTC_VER)"
if [ ! -f "$WEBRTC_AAR" ]; then
    curl -fSL -o "$WEBRTC_AAR" \
        "https://repo1.maven.org/maven2/io/getstream/stream-webrtc-android/$WEBRTC_VER/stream-webrtc-android-$WEBRTC_VER.aar"
fi
echo "$WEBRTC_SHA256  $WEBRTC_AAR" | shasum -a 256 -c -
unzip -o -q "$WEBRTC_AAR" classes.jar 'jni/arm64-v8a/*' 'jni/armeabi-v7a/*' -d "$WEBRTC_DIR"
WEBRTC_JAR="$WEBRTC_DIR/classes.jar"

echo "== aapt2: compilando recursos"
"$BT/aapt2" compile --dir "$SRC/res" -o "$OUT/res/res.zip"

echo "== aapt2: link"
"$BT/aapt2" link -o "$APK_UNSIGNED" \
    --manifest "$SRC/AndroidManifest.xml" \
    -I "$ANDROID_JAR" \
    --java "$OUT/gen" \
    "$OUT/res/res.zip"

echo "== LocalConfig (local.properties)"
# Config por instalação (gitignored) — copiar local.properties.example.
# Sem o arquivo, o app builda com placeholder e o sentinela não conecta.
RTDB_URL="https://your-project-default-rtdb.firebaseio.com"
[ -f "$APP/local.properties" ] && . "$APP/local.properties"
mkdir -p "$OUT/gen/dev/jelly/dashcam"
cat > "$OUT/gen/dev/jelly/dashcam/LocalConfig.java" <<EOF
package dev.jelly.dashcam;
public final class LocalConfig {
    public static final String RTDB_URL = "$RTDB_URL";
    private LocalConfig() {}
}
EOF

echo "== javac"
find "$SRC/java" "$OUT/gen" -name '*.java' > "$OUT/sources.txt"
"$JAVAC" -source 8 -target 8 \
    -classpath "$ANDROID_JAR:$WEBRTC_JAR" \
    -d "$OUT/classes" \
    @"$OUT/sources.txt"

echo "== d8"
mkdir -p "$OUT/dex"
"$BT/d8" --min-api 28 --classpath "$ANDROID_JAR" \
    --output "$OUT/dex" \
    "$WEBRTC_JAR" \
    $(find "$OUT/classes" -name '*.class' -print0 | xargs -0 echo)

echo "== empacotando classes.dex + libs nativas no apk"
cp "$APK_UNSIGNED" "$APK_ALIGNED"
cd "$OUT/dex" && zip -q "$APK_ALIGNED" classes.dex && cd - >/dev/null
# jni/<abi>/ do AAR -> lib/<abi>/ no apk (extractNativeLibs=true no manifest)
mkdir -p "$OUT/native/lib"
cp -R "$WEBRTC_DIR/jni/arm64-v8a" "$WEBRTC_DIR/jni/armeabi-v7a" "$OUT/native/lib/"
cd "$OUT/native" && zip -q -r "$APK_ALIGNED" lib && cd - >/dev/null

echo "== zipalign"
"$BT/zipalign" -f -p 4 "$APK_ALIGNED" "$OUT/app-aligned2.apk" && mv "$OUT/app-aligned2.apk" "$APK_ALIGNED"

echo "== apksigner (platform testkey)"
"$BT/apksigner" sign \
    --key "$KEYS/platform.pk8" \
    --cert "$KEYS/platform.x509.pem" \
    --in "$APK_ALIGNED" \
    --out "$APK"

"$BT/apksigner" verify --print-certs "$APK" | head -4
echo ""
echo "OK: $APK"
echo "Instalar: adb -s ${CAR_ADB:-<car-ip>:5555} install -r -g $APK"
