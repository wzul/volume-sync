#!/usr/bin/env bash
# Bina APK debug + release (R8 minified) dan salin ke dist/.
#
#   ./scripts/build-apk.sh
#   RELAY_URL=wss://relay-anda.example.com/ ./scripts/build-apk.sh
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
RELAY_URL="${RELAY_URL:-wss://volume-sync.wanzul-hosting.com/}"

VERSION="$(grep -oP 'versionName = "\K[^"]+' "$ROOT/android/app/build.gradle.kts" | head -1)"
VERSION="${VERSION:-1.0.0}"

echo "Membina APK versi $VERSION (relay: $RELAY_URL)"
(cd "$ROOT/android" && ./gradlew --no-daemon :app:assembleDebug :app:assembleRelease -PrelayUrl="$RELAY_URL")

mkdir -p "$ROOT/dist"
cp "$ROOT/android/app/build/outputs/apk/release/app-release.apk" "$ROOT/dist/VolumeSync-$VERSION-release.apk"
cp "$ROOT/android/app/build/outputs/apk/debug/app-debug.apk" "$ROOT/dist/VolumeSync-$VERSION-debug.apk"

echo
ls -lh "$ROOT/dist"
