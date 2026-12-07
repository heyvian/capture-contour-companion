# Contour

Contour is an Android 3D scanner and a Windows companion for processing photo scans. Scan directly on a compatible Android phone or send a set of overlapping JPEG photos to a paired Windows PC. See the [Android guide](contour-scanner/README.md) and the [Windows guide](contour-companion/README.md).

Download current builds from [GitHub Releases](https://github.com/heyvian/capture-contour-companion/releases/latest).

## App updates

Companion and Android look for a signed update manifest in GitHub Releases. The signed app-updates branch is the fallback when release assets are unavailable. The public verification key is bundled with each app. Windows can stage and apply updates after current scans finish. Android can download updates automatically on Wi-Fi and opens Android's package installer for approval.

## Make a release

Build with Go 1.25+, NSIS 3.x, JDK 17+, and Android SDK 35. Run `scripts/build-release.sh VERSION ANDROID_VERSION_CODE` with `CONTOUR_MANIFEST_SIGNING_KEY` and `CONTOUR_ANDROID_KEYSTORE` set to absolute local paths. Custody of these keys is required to sign a new update and preserve upgrades for existing installations. Keep the private keys outside Git and back them up securely. The current Android distribution keeps the signing certificate used by the existing test APKs.

Publish the Windows installer, Android APK, and signed `update.json` from `dist/` in the GitHub Release tagged `vVERSION`. Each Android version code must increase. Build and sign both packages before publishing the release so clients see the assets and their signed hashes together. For the branch channel, push the manifest as `update.json` and both installers under `vVERSION/` in one commit on `app-updates`.
