#!/bin/bash
set -e

export TZ=UTC
KEYSTORE="${KEYSTORE:-theanine.keystore}"

rm -rf build Theanine.apk Theanine.apk.idsig
mkdir -p build/classes build/dex

aapt2 compile --dir res -o build/res.zip
aapt2 link -I libs/android.jar \
    --manifest AndroidManifest.xml \
    -A assets \
    -o build/unsigned.apk \
    build/res.zip

javac -g:none -source 11 -target 11 \
    -cp libs/android.jar:libs/api-82.jar \
    -d build/classes \
    $(find src -name '*.java')

d8 --release --min-api 26 \
    --lib libs/android.jar \
    --classpath libs/api-82.jar \
    --output build/dex \
    $(find build/classes -name '*.class')

touch -t 202611220000.00 build/dex/classes.dex
zip -0 -X -j build/unsigned.apk build/dex/classes.dex
zipalign -f 4 build/unsigned.apk build/aligned.apk
apksigner sign --ks "$KEYSTORE" --out Theanine.apk build/aligned.apk
