#!/usr/bin/env bash
# CI step: download the game pack named in android/bundled-pack.txt, check its SHA-256 and
# export KARTPAD_ANDROID_BUNDLED_GAME_PACK for the build. Needs GH_TOKEN. The app build
# checks the pack's interface fingerprint itself.
# The config names either an asset of a release (asset=) or an APK (apk=) to take the pack
# from (lib/arm64-v8a/libkartpad_game.so).
set -euo pipefail
repo_root="$(git rev-parse --show-toplevel)"
cd "$repo_root"
config="android/bundled-pack.txt"
value() { sed -n "s/^$1=//p" "$config" | head -n 1 | tr -d '\r'; }
repository="$(value repository)"; tag="$(value tag)"; asset="$(value asset)"; apk="$(value apk)"; sha256="$(value sha256)"
work="$repo_root/build/bundled-pack"
mkdir -p "$work"
if [[ -n "$asset" ]]; then
  gh release download "$tag" -R "$repository" -p "$asset" -D "$work" --clobber
  pack="$work/$asset"
  actual="$(shasum -a 256 "$pack" | awk '{print $1}')"
else
  gh release download "$tag" -R "$repository" -p "$apk" -D "$work" --clobber
  actual="$(shasum -a 256 "$work/$apk" | awk '{print $1}')"
  pack="$work/libkartpad_game.so"
  [[ "$actual" == "$sha256" ]] || { echo "ERROR: $apk has SHA-256 $actual, expected $sha256" >&2; exit 1; }
  unzip -o -q -j "$work/$apk" 'lib/arm64-v8a/libkartpad_game.so' -d "$work"
  rm -f "$work/$apk"
  actual="$sha256"
fi
if [[ "$actual" != "$sha256" ]]; then
  echo "ERROR: game pack has SHA-256 $actual, expected $sha256" >&2
  exit 1
fi
[[ -s "$pack" ]] || { echo "ERROR: no game pack at $pack" >&2; exit 1; }
echo "Game pack: $pack"
echo "KARTPAD_ANDROID_BUNDLED_GAME_PACK=$pack" >> "${GITHUB_ENV:?run this inside GitHub Actions}"
