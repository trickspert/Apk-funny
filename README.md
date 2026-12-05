# RoyalAdvisor

A read-only, suggestion-only analysis overlay for your own Clash Royale recordings. It never touches the game: no touch injection, no accessibility service, no memory reads, no packet capture, and no network permission. It reads pixels and draws hints.

> **Replay first.** Using a real-time advisor during online matches very likely violates Supercell's Terms of Service. Replay mode is the default. Live mode needs a typed opt-in and is labelled while it runs.

Design document: [`docs/RoyalAdvisor-Design.md`](docs/RoyalAdvisor-Design.md).

## Project layout

| Path | What |
|---|---|
| `core/` | Pure Kotlin/JVM engines: vision (pHash hand matcher, self-labelling digit OCR, elixir-bar fill, IoU tracker), Kalman `ElixirTracker`, Bayesian `OpponentDeckInferencer` with cycle tracking, `DeckContextEngine`, `MatchStateMachine`, `DecisionEngine`, synthetic frame generator, demo scenario. JSON data: card catalog, 20-deck meta DB, 3 sample decks. |
| `app/` | Android app: replay player (MediaCodec), live capture (MediaProjection), non-touchable overlay plus drag bubble, calibration screen, deck library (Room), TFLite detector loader. |
| `scripts/verify-apk.sh` | Checks that a built APK has only the expected permissions, no accessibility/VPN components, and no game art in sources. |

## Build

You need JDK 17+ and an Android SDK with platform 34 and build-tools 34.0.0.

```bash
echo "sdk.dir=$ANDROID_HOME" > local.properties
./gradlew :core:test                 # 29 JVM tests
./gradlew :app:testDebugUnitTest     # 5 Robolectric smoke tests
./gradlew :app:assembleDebug         # app/build/outputs/apk/debug/app-debug.apk
./gradlew :app:bundleRelease         # .aab; set RA_KEYSTORE, RA_KEYSTORE_PW, RA_KEY_ALIAS, RA_KEY_PW to sign
./scripts/verify-apk.sh
```

## Using it

1. **Demo.** Main screen → *Demo (synthetic match)*. It needs no footage and no model. A scripted enemy unit walks to your tower, and the Log Bait sample deck gets a "Knight 4-tile pull" suggestion. This exercises the whole pipeline.
2. **Record** one of your own matches with the system screen recorder.
3. **Calibrate.** *Calibrate on a recording*, then for each ROI drag boxes for the arena, the 4 hand slots, the next card, the elixir bar and digit, the timer and the 6 tower bars. *Capture hand* assigns the visible cards (do this on 2–3 frames so all 8 cards get captured). *Learn colours* reads the elixir and bar hues. Tap *Save*.
4. **Decks.** Three sample decks are seeded on first run. Add your own (8 cards, win condition, counters as JSON).
5. **Replay.** *Open recording* plays the video with the overlay drawn in-app: elixir bar and regen, opponent panel, and the suggestion ghost, arrow and reason. You can pause, step, change speed and force the deck.
6. **Detector (optional).** Unit and spell detection needs a model you train on your own replays (docs §10.5). Import `model.tflite` (YOLOv8-style output `[1, 4+C, N]`, float32 outputs) and then `labels.txt` (one card key per line, e.g. `hog_rider`). Without a model, hand, elixir and timer still work, but opponent cards and defend suggestions don't.

Digit OCR needs no setup. It labels itself from the elixir bar during the first seconds of a match.

## Values that are not verified

Elixir regen timings, the double-elixir start, card costs, the 18×32 arena grid and the default ROI fractions come from general game knowledge. They were not measured. Each one sits in `GameConstants.kt`, `cards.json` or the calibration and is marked `unverified` until you calibrate.
