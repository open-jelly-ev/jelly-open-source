#!/bin/bash
# Build manual do Jelly Store: aapt2 -> javac -> d8 -> zipalign -> apksigner.
# Mesma testkey platform do AOSP (keys/) -> uid 1000 na IHU629G.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
APP="$ROOT/store"
OUT="$APP/build"
SRC="$APP/src/main"

SDK="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
BT="$(ls -d "$SDK"/build-tools/*/ | sort -V | tail -1)"
PLAT="$(ls -d "$SDK"/platforms/*/ | sort -V | tail -1)"
ANDROID_JAR="$PLAT/android.jar"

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
APK="$OUT/jellystore.apk"

rm -rf "$OUT"
mkdir -p "$OUT/classes" "$OUT/gen" "$OUT/res" "$OUT/dex"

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
# Sem o arquivo, o app builda com placeholder e a loja não lista apps.
STORE_INDEX_URL="https://storage.googleapis.com/your-appstore-bucket/index.json"
[ -f "$APP/local.properties" ] && . "$APP/local.properties"
mkdir -p "$OUT/gen/dev/jelly/store"
cat > "$OUT/gen/dev/jelly/store/LocalConfig.java" <<EOF
package dev.jelly.store;
public final class LocalConfig {
    public static final String STORE_INDEX_URL = "$STORE_INDEX_URL";
    private LocalConfig() {}
}
EOF

echo "== javac"
find "$SRC/java" "$OUT/gen" -name '*.java' > "$OUT/sources.txt"
"$JAVAC" -source 8 -target 8 \
    -classpath "$ANDROID_JAR" \
    -d "$OUT/classes" \
    @"$OUT/sources.txt"

echo "== d8"
"$BT/d8" --min-api 28 --classpath "$ANDROID_JAR" \
    --output "$OUT/dex" \
    $(find "$OUT/classes" -name '*.class' -print0 | xargs -0 echo)

echo "== empacotando classes.dex no apk"
cp "$APK_UNSIGNED" "$APK_ALIGNED"
cd "$OUT/dex" && zip -q "$APK_ALIGNED" classes.dex && cd - >/dev/null

echo "== zipalign"
"$BT/zipalign" -f -p 4 "$APK_ALIGNED" "$OUT/app-aligned2.apk" && mv "$OUT/app-aligned2.apk" "$APK_ALIGNED"

echo "== apksigner (platform testkey)"
"$BT/apksigner" sign \
    --key "$KEYS/platform.pk8" \
    --cert "$KEYS/platform.x509.pem" \
    --in "$APK_ALIGNED" \
    --out "$APK"

echo ""
echo "OK: $APK"
echo "Instalar: adb -s ${CAR_ADB:-<car-ip>:5555} install -r -g $APK"
