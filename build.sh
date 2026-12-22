#!/data/data/com.termux/files/usr/bin/bash
set -euo pipefail
cd "$(dirname "$0")"

SDK="${ANDROID_SDK_ROOT:-$HOME/android-sdk}"
BT="$SDK/build-tools/34.0.0"
PLATFORM="$SDK/platforms/android-33/android.jar"
AAPT2="${AAPT2:-aapt2}"
KEYSTORE="keystore.jks"
KS_PASS="pdfreader"
KS_ALIAS="pdfreader"

if [ ! -f "$PLATFORM" ]; then
  echo "Missing $PLATFORM" >&2
  exit 1
fi
if [ ! -f libs/pdfbox.jar ]; then
  echo "Missing libs/pdfbox.jar" >&2
  exit 1
fi

rm -rf build
mkdir -p build/compiled build/gen build/classes build/dex build/apk/assets

echo "[1/6] aapt2 compile"
"$AAPT2" compile --dir app/res -o build/compiled/res.zip

echo "[2/6] aapt2 link"
"$AAPT2" link \
  -o build/base.apk \
  -I "$PLATFORM" \
  --manifest app/AndroidManifest.xml \
  -R build/compiled/res.zip \
  --java build/gen \
  --min-sdk-version 26 \
  --target-sdk-version 33 \
  --version-code 1 \
  --version-name 1.0 \
  --auto-add-overlay

echo "[3/6] javac"
find app/java build/gen -name '*.java' > build/sources.txt
javac -encoding UTF-8 -source 8 -target 8 \
  -bootclasspath "$PLATFORM:$BT/core-lambda-stubs.jar" \
  -cp libs/pdfbox.jar \
  -d build/classes \
  @build/sources.txt

echo "[4/6] d8"
jar cf build/classes.jar -C build/classes .
java -Xmx2G -cp "$BT/lib/d8.jar" com.android.tools.r8.D8 \
  --lib "$PLATFORM" \
  --min-api 26 \
  --output build/dex \
  build/classes.jar libs/pdfbox.jar

echo "[5/6] package"
cp build/base.apk build/app-unsigned.apk
cp build/dex/classes.dex build/apk/classes.dex
cp -R libs/pdfbox-assets/. build/apk/assets/
mkdir -p build/apk/lib/arm64-v8a
cp jniLibs/arm64-v8a/*.so* build/apk/lib/arm64-v8a/
if [ -d app/assets ]; then
  cp -R app/assets/. build/apk/assets/
fi
( cd build/apk && zip -q -r ../app-unsigned.apk classes.dex assets lib )

python3 - <<'PY'
import struct, sys, zipfile
path = 'build/app-unsigned.apk'
z = zipfile.ZipFile(path)
info = z.getinfo('resources.arsc')
with open(path, 'rb') as f:
    f.seek(info.header_offset)
    hdr = f.read(30)
    name_len, extra_len = struct.unpack('<HH', hdr[26:30])
    data_off = info.header_offset + 30 + name_len + extra_len
print('resources.arsc: method=%d data_offset=%d aligned=%s' %
      (info.compress_type, data_off, (data_off % 4 == 0)))
if info.compress_type != 0 or data_off % 4 != 0:
    print('WARNING: resources.arsc is not stored/aligned as required', file=sys.stderr)
PY

echo "[6/6] sign"
if [ ! -f "$KEYSTORE" ]; then
  keytool -genkeypair -keystore "$KEYSTORE" -storepass "$KS_PASS" -keypass "$KS_PASS" \
    -alias "$KS_ALIAS" -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=PDF Reader, O=OpenCode, C=RU" >/dev/null 2>&1
fi
apksigner sign \
  --ks "$KEYSTORE" \
  --ks-pass "pass:$KS_PASS" \
  --key-pass "pass:$KS_PASS" \
  --ks-key-alias "$KS_ALIAS" \
  --out PDFReader.apk \
  build/app-unsigned.apk

apksigner verify --print-certs PDFReader.apk | head -5
ls -lh PDFReader.apk
