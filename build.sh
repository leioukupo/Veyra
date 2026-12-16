#!/bin/bash
# Veyra APK build (manual toolchain: aapt2 + javac + d8 + apksigner)
set -e
cd "$(dirname "$0")"

# SDK location: ANDROID_HOME wins (that is where the GitHub runner keeps it), /opt/android-sdk
# is this dev box. The toolchain version is pinned so CI and local builds stay identical.
SDK=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/opt/android-sdk}}
BT=$SDK/build-tools/28.0.3
if [ ! -x "$BT/aapt2" ]; then
  echo "build-tools 28.0.3 not found under $SDK - install it: sdkmanager \"build-tools;28.0.3\" \"platforms;android-27\"" >&2
  exit 1
fi
PLATFORM=$SDK/platforms/android-27/android.jar
OUT=build
APK=app/veyra.apk

KS=key/veyra.keystore
KS_ALIAS=veyra
# the signing password is not in the repo: VEYRA_KS_PASS wins, otherwise key/pass
# (both untracked - key/ is in .gitignore). A fresh clone generates its own key.
KS_PASS=${VEYRA_KS_PASS:-}
if [ -z "$KS_PASS" ] && [ -f key/pass ]; then KS_PASS="$(head -n 1 key/pass | tr -d ' \r\n')"; fi
if [ -z "$KS_PASS" ]; then
  echo "keystore password missing: set VEYRA_KS_PASS or put it in key/pass (neither is committed)"
  exit 1
fi

[ -f "$KS" ] || keytool -genkeypair -v -keystore "$KS" -storepass $KS_PASS -keypass $KS_PASS \
  -alias $KS_ALIAS -keyalg RSA -keysize 2048 -validity 10000 \
  -dname "CN=Veyra, OU=Veyra, O=Veyra, L=Shanghai, C=CN"

rm -rf $OUT/work && mkdir -p $OUT/work/gen

mkdir -p app/res/raw && cp web/index.html app/res/raw/index.html

echo "== aapt2 compile"
$BT/aapt2 compile --dir app/res -o $OUT/work/res.zip

echo "== aapt2 link"
$BT/aapt2 link \
  --manifest app/AndroidManifest.xml \
  -I $PLATFORM \
  $OUT/work/res.zip \
  --java $OUT/work/gen \
  --min-sdk-version 21 --target-sdk-version 27 \
  -o $OUT/work/base.apk

echo "== javac"
javac -source 1.8 -target 1.8 -encoding UTF-8 \
  -cp "$PLATFORM:libs/*" \
  -d $OUT/work/classes \
  $(find app/src $OUT/work/gen -name '*.java')

mkdir -p $OUT/work/dex
echo "== d8"
$BT/d8 --min-api 21 --lib $PLATFORM \
  --output $OUT/work/dex \
  $(find $OUT/work/classes -name '*.class') \
  libs/okhttp-3.12.13.jar libs/okio-1.15.0.jar

echo "== package"
cp $OUT/work/base.apk $OUT/work/unsigned.apk
(cd $OUT/work/dex && zip -q ../unsigned.apk classes.dex)

echo "== zipalign + sign"
$BT/zipalign -f 4 $OUT/work/unsigned.apk $OUT/work/aligned.apk
$BT/apksigner sign --ks $KS --ks-pass pass:$KS_PASS --key-pass pass:$KS_PASS \
  --ks-key-alias $KS_ALIAS \
  --out $APK $OUT/work/aligned.apk
$BT/apksigner verify --print-certs $APK | head -3

if command -v node >/dev/null 2>&1; then
  echo "== web page js check"
  python3 tools/js-check.py web/index.html || exit 1
else
  echo "js-check: skipped (no node on PATH)"
fi

if command -v node >/dev/null 2>&1; then
  # functional smoke test of the page (needs jsdom; skipped when it is absent)
  NODE_PATH="jsdom/node_modules:$NODE_PATH" node tools/page-check.js web/index.html || exit 1
fi

echo "== spoken-number check"
python3 tools/speech-check.py || exit 1

echo "== api check (JDK-only members leaking into API 27)"
DEXDUMP=$BT/dexdump python3 tools/api-check.py $OUT/work/dex/classes.dex $PLATFORM
echo "OK: $APK ($(du -h $APK | cut -f1))"
