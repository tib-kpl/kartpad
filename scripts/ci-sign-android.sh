#!/usr/bin/env bash
# CI step: sign the release bundle with the key from the environment and audit the APK.
# Needs KEYSTORE_B64, KEYSTORE_PASSWORD and KARTPAD_ANDROID_KEY_ALIAS; writes dist/.
set -euo pipefail
repo_root="$(git rev-parse --show-toplevel)"
cd "$repo_root"
secrets_dir="$(mktemp -d)"
trap 'rm -rf "$secrets_dir"' EXIT
printf '%s' "$KEYSTORE_B64" | tr -d '[:space:]' | base64 --decode > "$secrets_dir/release.jks"
printf '%s' "$KEYSTORE_PASSWORD" | tr -d '\r\n' > "$secrets_dir/password.txt"
export KARTPAD_ANDROID_KEYSTORE="$secrets_dir/release.jks"
export KARTPAD_ANDROID_PASSWORD_FILE="$secrets_dir/password.txt"
version="$(python3 -c 'import json; print(json.load(open("version.json"))["version"])')"
bundle="$(find build/android-app -name app-release.aab | head -n 1)"
mkdir -p dist
scripts/derive-android-release-apk.sh "$bundle" "dist/KartPad-v${version}-android.apk"
(cd dist && shasum -a 256 ./*.apk > SHA256SUMS)
