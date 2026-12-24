#!/usr/bin/env bash
# Manual APK build without Gradle (aapt2 + kotlinc + d8 + apksigner).
# Useful where the Gradle daemon cannot run. Normal builds can still
# use Gradle / GitHub Actions with the same sources.
#
# Required env: JAVA_HOME, ANDROID_SDK (platforms/android-34 +
# build-tools/34.0.0), KOTLINC_HOME. Dependencies are downloaded to
# .deps/ on first run. Signing uses keystore.properties if present.
set -euo pipefail
cd "$(dirname "$0")"

: "${JAVA_HOME:?set JAVA_HOME}"
: "${ANDROID_SDK:?set ANDROID_SDK}"
: "${KOTLINC_HOME:?set KOTLINC_HOME}"
export PATH="$JAVA_HOME/bin:$PATH"

BT="$ANDROID_SDK/build-tools/34.0.0"
ANDROID_JAR="$ANDROID_SDK/platforms/android-34/android.jar"
WORK=build-manual
DEPS=.deps
mkdir -p "$WORK/gen" "$WORK/classes" "$WORK/dex" "$DEPS"

[ -f "$DEPS/bcprov.jar" ] || curl -fsSL -o "$DEPS/bcprov.jar" \
  https://repo1.maven.org/maven2/org/bouncycastle/bcprov-jdk18on/1.78.1/bcprov-jdk18on-1.78.1.jar
[ -f "$DEPS/zxing-core.jar" ] || curl -fsSL -o "$DEPS/zxing-core.jar" \
  https://repo1.maven.org/maven2/com/google/zxing/core/3.5.3/core-3.5.3.jar

mkdir -p app/src/main/res/font
[ -f app/src/main/res/font/vazirmatn_regular.ttf ] || curl -fsSL -o app/src/main/res/font/vazirmatn_regular.ttf \
  https://github.com/rastikerdar/vazirmatn/raw/master/fonts/ttf/Vazirmatn-Regular.ttf
[ -f app/src/main/res/font/vazirmatn_bold.ttf ] || curl -fsSL -o app/src/main/res/font/vazirmatn_bold.ttf \
  https://github.com/rastikerdar/vazirmatn/raw/master/fonts/ttf/Vazirmatn-Bold.ttf

echo "== resources =="
"$BT/aapt2" compile --dir app/src/main/res -o "$WORK/compiled.zip"
"$BT/aapt2" link -o "$WORK/unsigned.apk" \
  -I "$ANDROID_JAR" \
  --manifest app/src/main/AndroidManifest.xml \
  --java "$WORK/gen" \
  --min-sdk-version 26 --target-sdk-version 34 \
  --version-code 2 --version-name 0.2.0 \
  "$WORK/compiled.zip"

echo "== kotlin =="
javac -cp "$ANDROID_JAR" -d "$WORK/classes" $(find "$WORK/gen" -name '*.java')
"$KOTLINC_HOME/bin/kotlinc" \
  -classpath "$ANDROID_JAR:$DEPS/bcprov.jar:$DEPS/zxing-core.jar:$WORK/classes" \
  -jvm-target 17 -nowarn \
  -d "$WORK/classes" \
  app/src/main/java/cyou/planasli/kaman/*.kt

echo "== dex =="
jar cf "$WORK/classes.jar" -C "$WORK/classes" .
"$BT/d8" --release --min-api 26 --lib "$ANDROID_JAR" \
  --output "$WORK/dex" \
  "$WORK/classes.jar" "$DEPS/bcprov.jar" "$DEPS/zxing-core.jar" \
  "$KOTLINC_HOME/lib/kotlin-stdlib.jar"

echo "== package =="
cp "$WORK/unsigned.apk" "$WORK/with-dex.apk"
(cd "$WORK/dex" && zip -q ../with-dex.apk classes.dex)
"$BT/zipalign" -f 4 "$WORK/with-dex.apk" "$WORK/aligned.apk"

OUT="Kaman-v0.2.0-arm64.apk"
if [ -f keystore.properties ]; then
  # shellcheck disable=SC1091
  STORE_FILE=$(grep '^storeFile=' keystore.properties | cut -d= -f2-)
  STORE_PASS=$(grep '^storePassword=' keystore.properties | cut -d= -f2-)
  KEY_ALIAS=$(grep '^keyAlias=' keystore.properties | cut -d= -f2-)
  KEY_PASS=$(grep '^keyPassword=' keystore.properties | cut -d= -f2-)
  "$BT/apksigner" sign --ks "$STORE_FILE" \
    --ks-pass "pass:$STORE_PASS" --ks-key-alias "$KEY_ALIAS" \
    --key-pass "pass:$KEY_PASS" \
    --out "$OUT" "$WORK/aligned.apk"
else
  echo "no keystore.properties: APK left unsigned at $WORK/aligned.apk"
  cp "$WORK/aligned.apk" "$OUT"
fi
"$BT/apksigner" verify --print-certs "$OUT" | head -3 || true
ls -lh "$OUT"
echo "built $OUT"
