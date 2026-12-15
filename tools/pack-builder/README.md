# Build your own game pack (Linux container)

The APK published by this repository contains **no game code**. The game pack is game code
translated from *your own* Mario Kart Wii disc; keep it private and never publish it.

1. `docker build -t kartpad-pack-builder tools/pack-builder`
2. Put your disc image alone in a folder (`disc/`) and the APK of the release you want to
   use in `app/` as `app.apk`.
3. Run (PowerShell example; use your own paths):
   `docker run --rm -e KARTPAD_BRANCH=main -v D:\disc:/disc:ro -v D:\app:/app:ro -v D:\out:/out -v ${PWD}/tools/pack-builder/build.sh:/usr/local/bin/build.sh:ro -v kartpad-build:/build kartpad-pack-builder bash /usr/local/bin/build.sh`
4. Copy `out/libkartpad_game.so` to the device and, in KartPad, choose **Play game > Choose
   file**. The app asks again only when an update changes the pack interface.

The pack must be rebuilt when the runtime, the translator pin, a builder profile or the
native build files change; the app tells you ("This KartPad needs a new game pack").
The game's language follows KartPad's **Game language** setting (English, German, French,
Spanish, Italian).
