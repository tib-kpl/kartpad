#!/usr/bin/env bash
# CI step: take the ready-to-play game pack out of the pinned official release APK
# (android/bundled-pack.txt) and export KARTPAD_ANDROID_BUNDLED_GAME_PACK for the build.
# Needs GH_TOKEN. The app build checks the pack's interface fingerprint itself.
set -euo pipefail
repo_root="$(git rev-parse --show-toplevel)"
cd "$repo_root"
config="android/bundled-pack.txt"
value() { sed -n "s/^$1=//p" "$config" | head -n 1; }
repository="$(value repository)"; tag="$(value tag)"; apk="$(value apk)"; sha256="$(value sha256)"
work="$repo_root/build/official-pack"
mkdir -p "$work"
gh release download "$tag" -R "$repository" -p "$apk" -D "$work" --clobber
actual="$(shasum -a 256 "$work/$apk" | awk '{print $1}')"
if [[ "$actual" != "$sha256" ]]; then
  echo "ERROR: $apk has SHA-256 $actual, expected $sha256" >&2
  exit 1
fi
unzip -o -q -j "$work/$apk" 'lib/arm64-v8a/libkartpad_game.so' -d "$work"
[[ -s "$work/libkartpad_game.so" ]] || { echo "ERROR: no game pack in $apk" >&2; exit 1; }
rm -f "$work/$apk"
echo "Game pack: $work/libkartpad_game.so"
echo "KARTPAD_ANDROID_BUNDLED_GAME_PACK=$work/libkartpad_game.so" >> "${GITHUB_ENV:?run this inside GitHub Actions}"
