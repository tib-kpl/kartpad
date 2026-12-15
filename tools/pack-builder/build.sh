#!/usr/bin/env bash
# Inside the container: build the game pack against a published app APK.
#   /disc/<image>   your own Mario Kart Wii disc (read-only)
#   /app/app.apk    the app the pack must fit
#   /out            where libkartpad_game.so and the game-data folder are written
set -euo pipefail
repo_url="${KARTPAD_REPO_URL:-https://github.com/tib-kpl/kartpad}"
branch="${KARTPAD_BRANCH:-main}"
jobs="${KARTPAD_JOBS:-8}"
disc="$(ls /disc/* | head -n 1)"
if [[ ! -d /build/kartpad ]]; then
  git clone "$repo_url" /build/kartpad
fi
cd /build/kartpad
# Always build exactly the requested commit, with its submodules (the pack must fit the app).
git fetch --quiet origin "$branch"
git checkout --quiet --force FETCH_HEAD
git submodule sync --recursive --quiet
git submodule update --init --recursive --force
export PYTHONPATH=builder PYTHONUTF8=1
python3 -m kartpad_builder.cli bootstrap --target android-pack
python3 -m kartpad_builder.cli doctor --target android-pack
rm -rf /out/libkartpad_game.so /out/game-data
python3 -m kartpad_builder.cli build-pack android "$disc" --app /app/app.apk \
  --work-root /build/work --output /out/libkartpad_game.so --jobs "$jobs" --game-data /out/game-data
ls -la /out
