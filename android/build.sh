#!/usr/bin/env bash
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
SDK="${ANDROID_SDK_ROOT:-${HOME}/Android/Sdk}"
BUILD_TOOLS="${SDK}/build-tools/36.0.0"
PLATFORM_JAR="${SDK}/platforms/android-36/android.jar"
OUT="${HERE}/build"
KEYSTORE="${OUT}/debug.keystore"

[[ -f "${PLATFORM_JAR}" ]] || { echo "Missing ${PLATFORM_JAR} (set ANDROID_SDK_ROOT)"; exit 1; }
[[ -x "${BUILD_TOOLS}/aapt2" ]] || { echo "Missing ${BUILD_TOOLS}/aapt2"; exit 1; }

rm -rf "${OUT}/gen" "${OUT}/classes" "${OUT}/dex" "${OUT}/res.zip" "${OUT}/unsigned.apk" "${OUT}/aligned.apk"
mkdir -p "${OUT}/gen" "${OUT}/classes" "${OUT}/dex"

"${BUILD_TOOLS}/aapt2" compile --dir "${HERE}/res" -o "${OUT}/res.zip"
"${BUILD_TOOLS}/aapt2" link \
  -I "${PLATFORM_JAR}" \
  --manifest "${HERE}/AndroidManifest.xml" \
  --java "${OUT}/gen" \
  -o "${OUT}/unsigned.apk" \
  "${OUT}/res.zip"

find "${HERE}/src" "${OUT}/gen" -name '*.java' > "${OUT}/sources.txt"
javac --release 17 -cp "${PLATFORM_JAR}" -d "${OUT}/classes" @"${OUT}/sources.txt"

"${BUILD_TOOLS}/d8" --min-api 31 --lib "${PLATFORM_JAR}" --output "${OUT}/dex" $(find "${OUT}/classes" -name '*.class')

(cd "${OUT}/dex" && zip -q -u "${OUT}/unsigned.apk" classes*.dex)
"${BUILD_TOOLS}/zipalign" -f -p 4 "${OUT}/unsigned.apk" "${OUT}/aligned.apk"

if [[ ! -f "${KEYSTORE}" ]]; then
  keytool -genkeypair -v -keystore "${KEYSTORE}" -storepass android -alias lilithdebug \
    -keypass android -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=LilithOS Depth Wallpaper,O=LilithOS,C=US" >/dev/null 2>&1
fi

"${BUILD_TOOLS}/apksigner" sign \
  --ks "${KEYSTORE}" --ks-pass pass:android --key-pass pass:android \
  --out "${OUT}/lilith-depth-stationary.apk" "${OUT}/aligned.apk"

"${BUILD_TOOLS}/apksigner" verify "${OUT}/lilith-depth-stationary.apk"
ls -lh "${OUT}/lilith-depth-stationary.apk"
sha256sum "${OUT}/lilith-depth-stationary.apk"
