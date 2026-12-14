#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
export JAVA_HOME="${JAVA_HOME:-$PWD/../android-toolchain/jdk}"
export ANDROID_HOME="${ANDROID_HOME:-$PWD/../android-toolchain/sdk}"
BT="$ANDROID_HOME/build-tools/34.0.0"
ANDROID_JAR="$ANDROID_HOME/platforms/android-34/android.jar"
export PATH="$JAVA_HOME/bin:$PATH"
export _JAVA_OPTIONS="${_JAVA_OPTIONS:--Xmx640m}"
rm -rf build && mkdir -p build/compiled build/gen build/classes build/dex
"$BT/aapt2" compile --dir res -o build/compiled/res.zip
"$BT/aapt2" link -o build/unsigned.apk -I "$ANDROID_JAR" \
  --manifest AndroidManifest.xml -A assets --java build/gen \
  build/compiled/res.zip
find src build/gen -name '*.java' > build/sources.txt
javac -encoding UTF-8 -source 8 -target 8 -nowarn \
  -cp "$ANDROID_JAR:libs/junrar-8.1.2.jar:libs/commons-compress-1.21.jar:libs/xz-1.9.jar:libs/slf4j-api-1.7.36.jar" \
  -d build/classes @build/sources.txt
"$BT/d8" --lib "$ANDROID_JAR" --min-api 21 --output build/dex \
  $(find build/classes -name '*.class') \
  libs/junrar-8.1.2.jar libs/slf4j-api-1.7.36.jar \
  libs/commons-compress-1.21.jar libs/xz-1.9.jar
cp build/unsigned.apk build/with-dex.apk
(cd build/dex && zip -q ../with-dex.apk classes*.dex)
"$BT/zipalign" -f 4 build/with-dex.apk build/aligned.apk
if [ ! -f debug.keystore ]; then
  keytool -genkeypair -keystore debug.keystore -storepass android -keypass android \
    -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=Manhuale Debug,O=Kang,C=TW"
fi
"$BT/apksigner" sign --ks debug.keystore --ks-pass pass:android --key-pass pass:android \
  --out build/Manhuale-next.apk build/aligned.apk
"$BT/apksigner" verify --verbose build/Manhuale-next.apk
ls -lh build/Manhuale-next.apk; sha256sum build/Manhuale-next.apk
