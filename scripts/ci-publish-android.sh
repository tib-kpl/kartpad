#!/usr/bin/env bash
# CI step: put dist/*.apk on the release for this commit (a normal release, marked
# Latest). Two jobs can build the same APK; one that arrives second leaves it alone.
# Needs GH_TOKEN and GITHUB_SHA, GITHUB_REPOSITORY.
set -euo pipefail
repo_root="$(git rev-parse --show-toplevel)"
cd "$repo_root"
version="$(python3 -c 'import json; print(json.load(open("version.json"))["version"])')"
tag="v${version}-${GITHUB_SHA::7}"
apk="$(ls dist/*.apk)"
name="$(basename "$apk")"
if gh release view "$tag" >/dev/null 2>&1; then
  if gh release view "$tag" --json assets --jq '.assets[].name' | grep -qx "$name"; then
    echo "$name is already on release $tag: leaving it."
    exit 0
  fi
  gh release upload "$tag" "$apk" dist/SHA256SUMS
else
  gh release create "$tag" "$apk" dist/SHA256SUMS \
    --target "$GITHUB_SHA" \
    --title "KartPad ${version} (${GITHUB_SHA::7})" \
    --latest \
    --notes "Automatic build of ${GITHUB_SHA}. Android app without game pack: add your own pack built from your disc."
fi
