#!/usr/bin/env bash
set -euo pipefail

version=${1:?Usage: scripts/build-release.sh VERSION ANDROID_VERSION_CODE}
android_code=${2:?Android versionCode is required}
[[ "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ && "$android_code" =~ ^[0-9]+$ ]]
: "${CONTOUR_MANIFEST_SIGNING_KEY:?Set an absolute path to the private release-signing PEM}"
: "${CONTOUR_ANDROID_KEYSTORE:?Set an absolute path to the Android signing keystore}"

cd "$(dirname "$0")/.."
root=$PWD
mkdir -p "$root/dist" "$root/contour-companion/dist"
(
  cd contour-companion
  export GOOS=windows GOARCH=amd64 CGO_ENABLED=0
  go build -buildvcs=false -trimpath -ldflags="-s -w -H windowsgui -X main.appVersion=$version" -o dist/ContourCompanion.exe .
  makensis -NOCD "-DAPP_VERSION=$version" installer/Contour.nsi
)
(
  cd contour-scanner
  ./gradlew assembleRelease "-PcontourVersion=$version" "-PcontourVersionCode=$android_code" \
    "-PcontourSigningFile=$CONTOUR_ANDROID_KEYSTORE"
)
apk="$root/dist/Contour-Scanner-$version.apk"
setup="$root/dist/Contour-Companion-Setup-$version-x64.exe"
cp contour-companion/dist/"$(basename "$setup")" "$setup"
cp contour-scanner/app/build/outputs/apk/release/app-release.apk "$apk"
go run tools/release-manifest/main.go -version "$version" -android-code "$android_code" \
  -android "$apk" -windows "$setup" -key "$CONTOUR_MANIFEST_SIGNING_KEY" -out "$root/dist/update.json"
