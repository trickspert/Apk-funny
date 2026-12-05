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
./gradlew :core:test                 # 39 JVM tests
./gradlew :app:testDebugUnitTest     # 6 Robolectric smoke tests
./gradlew :app:assembleDebug         # app/build/outputs/apk/debug/app-debug.apk
./gradlew :app:bundleRelease         # .aab; set RA_KEYSTORE, RA_KEYSTORE_PW, RA_KEY_ALIAS, RA_KEY_PW to sign
./scripts/verify-apk.sh
```

## Live overlay (automatic)

After the typed opt-in, pick the deck you're playing and grant screen capture. Then it works on its own:

- **Layout:** if you never calibrated, it finds the elixir bar and builds the hand-slot layout from it (`source: auto:elixir-bar`).
- **Your hand:** it groups the card images it sees in each slot. Every time a card leaves your hand it measures the elixir drop, which is the card's cost, and names the card against your deck. Cards with a unique cost in your deck get named automatically. When only one is left, it's named by elimination. Cost ties (two 4-elixir cards, for example) show "learning…". Label them once in **Teach cards** and they're remembered from then on.
- **Enemy units and spells:** the built-in detector names them on the arena (side comes from the health-bar colour). Without a model they're found by their red health bars instead. Unidentified ones show as "enemy ?" boxes and still trigger generic defence advice. Label a few in **Teach cards** and they're recognized after that.
- **Counters:** generated for every card in the catalog from its traits (air, hits-air, targets, splash, swarm, tank, tank-killer, building), plus elixir trade and your card levels (set in the deck editor). Hand-written deck rules still take priority.
- **Notification actions:** *Panels* cycles the panels, *Regions* draws the detected boxes so you can check the layout, *Snapshot* saves the current frame. Main → *Calibrate on last live snapshot* lets you fix boxes by hand (*Auto-find* runs the same detection).

It never taps or plays a card: what you do with a hint is up to you.

## Using it

1. **Demo.** Main screen → *Demo (synthetic match)*. It needs no footage and no model. A scripted enemy unit walks to your tower, and the Log Bait sample deck gets a "Knight 4-tile pull" suggestion. This exercises the whole pipeline.
2. **Record** one of your own matches with the system screen recorder.
3. **Calibrate.** *Calibrate on a recording*, then for each ROI drag boxes for the arena, the 4 hand slots, the next card, the elixir bar and digit, the timer and the 6 tower bars. *Capture hand* assigns the visible cards (do this on 2–3 frames so all 8 cards get captured). *Learn colours* reads the elixir and bar hues. Tap *Save*.
4. **Decks.** Three sample decks are seeded on first run. Add your own (8 cards, win condition, counters as JSON).
5. **Replay.** *Open recording* plays the video with the overlay drawn in-app: elixir bar and regen, opponent panel, and the suggestion ghost, arrow and reason. You can pause, step, change speed and force the deck.
6. **Detector.** The APK ships a built-in YOLOv8n unit/spell detector (105 cards, see below). To use your own instead, import `model.tflite` (YOLOv8-style output `[1, 4+C, N]`, float32, NHWC or NCHW input) and then `labels.txt` (one card key per line, e.g. `hog_rider`). *Remove imported model* switches back to the built-in one.

Digit OCR needs no setup. It labels itself from the elixir bar during the first seconds of a match.

## Built-in detector

`tools/detector/` rebuilds it from the public [Clash-Royale-Detection-Dataset](https://github.com/wty-yy/Clash-Royale-Detection-Dataset) (MIT, by wty-yy / KataCR):

```bash
python3 tools/detector/build_dataset.py --src <dataset clone> --out ds --synthetic 6000   # real frames + sprite composites
python3 tools/detector/train.py --data ds/data.yaml --weights yolov8n.pt --epochs 20 --out runs/v1   # needs ultralytics, litert-torch
python3 tools/detector/check_tflite.py --model runs/v1/export/model.tflite --labels runs/v1/export/labels.txt --images ds/images/val
cp runs/v1/export/{model.tflite,labels.txt} app/src/main/assets/detector/
```

- **Classes:** they are card keys. Units shared by several cards map to the most common card, e.g. `goblin` to `goblins` and `skeleton` to `skeletons`. 13 newer cards have no training data and are never detected: `berserker`, `boss_bandit`, `goblin_curse`, `goblin_demolisher`, `goblin_gang`, `goblin_machine`, `goblinstein`, `minion_horde`, `rune_giant`, `skeleton_army`, `suspicious_bush`, `three_musketeers`, `void`.
- **Not in git:** the dataset and the model are not committed (`app/src/main/assets/detector/` is ignored). An APK built from a clean checkout has no built-in model and falls back to health-bar detection.
- **Arena box:** the model was trained on the arena crop `(0.021, 0.073, 0.960, 0.700)` of a 2.16 height/width screen, which is the app's default arena. Recalibrate the arena if your screen differs a lot.

## Values that are not verified

Elixir regen timings, the double-elixir start, card costs, the 18×32 arena grid and the default ROI fractions come from general game knowledge. They were not measured. Each one sits in `GameConstants.kt`, `cards.json` or the calibration and is marked `unverified` until you calibrate.
