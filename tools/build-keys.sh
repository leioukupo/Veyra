#!/bin/bash
# Build the root key companion (runs under app_process, not inside the APK).
set -e
cd "$(dirname "$0")/.."
SDK=/opt/android-sdk
BT=$SDK/build-tools/28.0.3
PLATFORM=$SDK/platforms/android-27/android.jar
OUT=build/keyd

rm -rf $OUT && mkdir -p $OUT/classes
echo "== javac"
javac -source 1.8 -target 1.8 -encoding UTF-8 -cp "$PLATFORM" -d $OUT/classes \
  $(find tools/src -name '*.java')
echo "== d8"
$BT/d8 --min-api 21 --lib $PLATFORM --output $OUT/veyra-keys.jar \
  $(find $OUT/classes -name '*.class')
echo "OK: $OUT/veyra-keys.jar ($(du -h $OUT/veyra-keys.jar | cut -f1))"
