# RoyalAdvisor — Technical Design & Build Plan

Read-only, suggestion-only screen overlay for Clash Royale. **Replay/training tool first.**

| Property | Value |
|---|---|
| Input | Screen pixels only (MediaProjection) or a recorded video file (REPLAY_MODE, default) |
| Output | Pixels drawn in a non-touchable overlay window |
| Never | Touch injection, `AccessibilityService`, `/proc/<pid>/mem`, ptrace, Frida, VPN/packet capture, game file edits |
| Platform | Android 10+ (minSdk 29), targetSdk 34, Kotlin 1.9, AGP 8.x |
| Network | None. No `INTERNET` permission in the manifest. |

> **Implementation status.** The design below is implemented in this repository: `core/` holds the pure-Kotlin engines (JVM tests) and `app/` the Android app. The planned `vision-android` and `data` modules were folded into `app/` packages (`app/vision`, `app/data`) to keep the build small. See `README.md` for build and usage steps.

> **Status of values in this document.** Game constants (elixir regen, phase timings, card costs, arena grid, UI layout fractions) are written from general game knowledge and are **not measured in this session**. All of them live in one file, `GameConstants.kt` / `layout_profiles.json`, each tagged `source = "unverified"` until you calibrate them against a replay (§10.4). Benchmark numbers (latency, APK size) are estimates and are labelled as such.

---

## 0. Corrections to the brief (applied throughout)

| Brief said | Changed to | Why |
|---|---|---|
| ImageReader 1280×720 | **720×1280 (portrait)** | Clash Royale runs in portrait. A landscape buffer would letterbox or squash the frame. Capture size is derived from the display aspect ratio (§3.3). |
| Opponent elixir = `10 − seen×cost` | **Starts at 5**, regenerates, and is clamped to [0, 10] | Both players start a match with 5 elixir. 10 is the cap, not the starting value. |
| Tower type → champion identity | Tower type → **tower-troop identity only** | Tower troops (Tower Princess, Cannoneer, Dagger Duchess, Royal Chef, …) are chosen separately from the 8-card deck. They do not imply a champion. They only feed the archetype prior weakly. |
| `myElixir` "negative buffer" | Clamped to **[0, 10]**. Leaked elixir at 10 is counted as a separate stat. | Elixir can't go negative in the game. Overspend means a detection error, which is handled by re-anchoring (§5.4). |
| Services list | Add **`FOREGROUND_SERVICE_SPECIAL_USE`** permission + `PROPERTY_SPECIAL_USE_FGS_SUBTYPE` | Required on targetSdk 34 for `foregroundServiceType="specialUse"`. |
| Overlay: "no touch listener ever attached" + "drag bubble" | **Two windows.** The full-screen render layer is non-touchable and has no listener. The bubble is a separate 48 dp window whose touch handler only moves itself and toggles panels. | A draggable bubble needs touch events. Those events go only to our own window and are never forwarded or injected. |
| Heatmap 16×32 | Grid size comes from config. Default **18×32** (verify in replay). | Verify the arena tile count against a calibrated replay before you tune heatmaps. |
| "YOLOv8-nano" | Allowed, but **check the license**. See §2.3. | Ultralytics YOLOv8 code and weights are AGPL-3.0. |

---

## 1. Project structure

### 1.1 Gradle modules

```
RoyalAdvisor/
├── settings.gradle.kts
├── build.gradle.kts                  (root: plugin versions only)
├── gradle/libs.versions.toml
├── core/                             (pure Kotlin/JVM, no Android deps)
│   └── src/main/kotlin/dev/royaladvisor/core/
│       ├── model/                    CardId, Card, Deck, FrameState, Detection, Tile, Suggestion …
│       ├── constants/GameConstants.kt
│       ├── vision/VisionEngine.kt    (logic on RgbaFrame + Detector interface)
│       ├── vision/Tracker.kt         (IoU tracker)
│       ├── vision/DigitMatcher.kt    (template OCR)
│       ├── vision/PHash.kt
│       ├── elixir/ElixirTracker.kt
│       ├── opponent/OpponentDeckInferencer.kt
│       ├── deck/DeckContextEngine.kt
│       ├── decision/DecisionEngine.kt
│       ├── decision/MatchStateMachine.kt
│       └── replay/SyntheticFrameGenerator.kt
│   └── src/test/kotlin/…             (JUnit5 + kotest assertions)
├── vision-android/                   (Android library: TFLite, OpenCV, Bitmap adapters)
│   └── src/main/kotlin/dev/royaladvisor/vision/
│       ├── TfliteDetector.kt         (implements core Detector)
│       ├── BitmapFrames.kt           (Image/Bitmap → RgbaFrame, rowStride-safe)
│       └── OpenCvOps.kt              (optional: matchTemplate, resize)
├── data/                             (Android library: Room + asset loaders)
│   └── src/main/kotlin/dev/royaladvisor/data/
│       ├── db/AppDatabase.kt, DeckDao.kt, DeckEntity.kt, Converters.kt
│       └── assets/MetaDeckRepository.kt, CardCatalogRepository.kt
└── app/                              (Android application)
    └── src/main/kotlin/dev/royaladvisor/app/
        ├── RoyalAdvisorApp.kt
        ├── ui/MainActivity.kt, ui/ConsentActivity.kt, ui/deck/*
        ├── capture/CaptureService.kt, capture/FrameSource.kt,
        │   capture/ProjectionFrameSource.kt, capture/VideoFrameSource.kt
        ├── overlay/OverlayService.kt, overlay/OverlayView.kt, overlay/BubbleView.kt
        └── pipeline/AdvisorPipeline.kt   (wires FrameSource → engines → overlay)
```

The brief asks for `VisionEngine.analyze(bmp: Bitmap)`. That breaks the "no Android deps" rule, so it is split into two layers:

* `core.VisionEngine.analyze(frame: RgbaFrame): FrameState` holds all the logic and is unit-testable on the JVM.
* `vision-android.BitmapFrames.toRgbaFrame(bmp)` is the thin adapter. The Android-facing signature `analyze(bmp: Bitmap)` becomes a one-line extension in `vision-android`.

### 1.2 Packages

| Module | Package | Kind |
|---|---|---|
| core | `dev.royaladvisor.core` | `kotlin("jvm")` |
| vision-android | `dev.royaladvisor.vision` | `com.android.library` |
| data | `dev.royaladvisor.data` | `com.android.library` |
| app | `dev.royaladvisor.app` (applicationId `dev.royaladvisor`) | `com.android.application` |

### 1.3 AndroidManifest.xml (app)

```xml
<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    xmlns:tools="http://schemas.android.com/tools">

    <uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE_MEDIA_PROJECTION" />
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE_SPECIAL_USE" />
    <uses-permission android:name="android.permission.SYSTEM_ALERT_WINDOW" />
    <uses-permission android:name="android.permission.POST_NOTIFICATIONS" />

    <!-- Hard guarantees: strip anything a transitive dependency might merge in. -->
    <uses-permission android:name="android.permission.INTERNET" tools:node="remove" />
    <uses-permission android:name="android.permission.ACCESS_NETWORK_STATE" tools:node="remove" />
    <uses-permission android:name="android.permission.BIND_ACCESSIBILITY_SERVICE" tools:node="remove" />

    <application
        android:name=".RoyalAdvisorApp"
        android:label="RoyalAdvisor"
        android:icon="@mipmap/ic_launcher"
        android:allowBackup="false"
        android:theme="@style/Theme.RoyalAdvisor">

        <activity android:name=".ui.MainActivity" android:exported="true">
            <intent-filter>
                <action android:name="android.intent.action.MAIN" />
                <category android:name="android.intent.category.LAUNCHER" />
            </intent-filter>
        </activity>

        <activity android:name=".ui.ConsentActivity" android:exported="false"
            android:theme="@style/Theme.RoyalAdvisor.Dialog" />

        <service android:name=".capture.CaptureService"
            android:exported="false"
            android:foregroundServiceType="mediaProjection" />

        <service android:name=".overlay.OverlayService"
            android:exported="false"
            android:foregroundServiceType="specialUse">
            <property android:name="android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE"
                android:value="Renders a user-enabled, non-interactive analysis overlay for screen recordings and replays." />
        </service>
    </application>
</manifest>
```

CI verifies the "no accessibility, no network" claims with `aapt2 dump permissions` (§10.3). The claims are not taken on trust.

### 1.4 Core engines and their contracts

```kotlin
// core/model/Types.kt
@JvmInline value class CardId(val key: String)          // "hog_rider", "the_log"
@JvmInline value class EntityId(val v: Int)
data class Tile(val x: Int, val y: Int)                 // x: 0..W-1 left→right, y: 0..H-1, y=0 = my back row
enum class Side { MINE, ENEMY }
enum class Phase { PRE_MATCH, SINGLE, DOUBLE, OVERTIME_DOUBLE, OVERTIME_TRIPLE, POST_MATCH, UNKNOWN }

data class Conf<T>(val value: T?, val p: Float) {       // value == null ⇒ UNKNOWN
    val known get() = value != null && p >= GameConstants.CONF_GATE
}

data class Detection(val cls: CardId, val box: RectF, val score: Float)
data class Entity(val id: EntityId, val cls: CardId, val side: Side, val tile: Tile,
                  val box: RectF, val firstSeenMs: Long, val lastSeenMs: Long, val score: Float)

data class FrameState(
    val tMs: Long,
    val screen: ScreenKind,                    // MATCH, MENU, LOADING, RESULT, UNKNOWN
    val hand: List<Conf<CardId>>,              // size 4, slot order
    val next: Conf<CardId>,
    val elixirOcr: Conf<Int>,                  // 0..10
    val timerSec: Conf<Int>,                   // seconds remaining
    val overtime: Conf<Boolean>,
    val towers: Map<TowerSlot, Conf<Float>>,   // 6 slots, hp fraction 0..1
    val entities: List<Entity>,
    val spawnsThisFrame: List<Entity>,         // tracks born this frame
)
```

| Engine | Input | Output | State |
|---|---|---|---|
| `VisionEngine` | `RgbaFrame` | `FrameState` | tracker, last hand |
| `ElixirTracker` | `FrameState`, my plays | `ElixirState` | Kalman (x, P), play log |
| `OpponentDeckInferencer` | enemy spawns, tower troop, time | `OpponentModel` | posterior over decks, play log |
| `DeckContextEngine` | hand cards, saved decks | `ActiveDeckContext` | session deck lock |
| `MatchStateMachine` | all of the above | `MatchMode` | current mode + dwell timers |
| `DecisionEngine` | all of the above | `Suggestion?` | cooldown per suggestion |

---

## 2. Build files

### 2.1 `gradle/libs.versions.toml`

```toml
[versions]
agp = "8.5.2"
kotlin = "1.9.24"
ksp = "1.9.24-1.0.20"
room = "2.6.1"
tflite = "2.14.0"          # or LiteRT equivalent: com.google.ai.edge.litert:litert:1.0.1
tfliteSupport = "0.4.4"
opencv = "4.9.0"           # org.opencv:opencv on Maven Central (published from 4.9.0 on; verify)
coroutines = "1.8.1"
serialization = "1.6.3"
junit = "5.10.2"

[libraries]
room-runtime   = { module = "androidx.room:room-runtime", version.ref = "room" }
room-ktx       = { module = "androidx.room:room-ktx", version.ref = "room" }
room-compiler  = { module = "androidx.room:room-compiler", version.ref = "room" }
tflite         = { module = "org.tensorflow:tensorflow-lite", version.ref = "tflite" }
tflite-gpu     = { module = "org.tensorflow:tensorflow-lite-gpu", version.ref = "tflite" }
tflite-gpu-api = { module = "org.tensorflow:tensorflow-lite-gpu-api", version.ref = "tflite" }
tflite-support = { module = "org.tensorflow:tensorflow-lite-support", version.ref = "tfliteSupport" }
opencv         = { module = "org.opencv:opencv", version.ref = "opencv" }
coroutines     = { module = "org.jetbrains.kotlinx:kotlinx-coroutines-core", version.ref = "coroutines" }
coroutines-android = { module = "org.jetbrains.kotlinx:kotlinx-coroutines-android", version.ref = "coroutines" }
serialization-json = { module = "org.jetbrains.kotlinx:kotlinx-serialization-json", version.ref = "serialization" }
junit-api      = { module = "org.junit.jupiter:junit-jupiter", version.ref = "junit" }

[plugins]
android-app  = { id = "com.android.application", version.ref = "agp" }
android-lib  = { id = "com.android.library", version.ref = "agp" }
kotlin-android = { id = "org.jetbrains.kotlin.android", version.ref = "kotlin" }
kotlin-jvm   = { id = "org.jetbrains.kotlin.jvm", version.ref = "kotlin" }
kotlin-serialization = { id = "org.jetbrains.kotlin.plugin.serialization", version.ref = "kotlin" }
ksp          = { id = "com.google.devtools.ksp", version.ref = "ksp" }
```

### 2.2 `app/build.gradle.kts`

```kotlin
plugins {
    alias(libs.plugins.android.app)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "dev.royaladvisor.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "dev.royaladvisor"
        minSdk = 29
        targetSdk = 34
        versionCode = 1
        versionName = "0.1.0"
        ndk { abiFilters += listOf("arm64-v8a") }          // add "armeabi-v7a" only if needed: +~40% native size
        buildConfigField("boolean", "DEFAULT_REPLAY_MODE", "true")
        buildConfigField("boolean", "LIVE_MODE_AVAILABLE", "true")
    }

    signingConfigs {
        getByName("debug") {
            // Placeholder. The default ~/.android/debug.keystore is used if this file is absent.
            storeFile = rootProject.file("keystore/debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
        create("release") {
            // Supplied by CI env vars; never committed.
            storeFile = System.getenv("RA_KEYSTORE")?.let { file(it) }
            storePassword = System.getenv("RA_KEYSTORE_PW")
            keyAlias = System.getenv("RA_KEY_ALIAS")
            keyPassword = System.getenv("RA_KEY_PW")
        }
    }

    buildTypes {
        debug { isMinifyEnabled = false }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("release")
        }
    }

    androidResources {
        noCompress += listOf("tflite")                     // mmap the model straight from the APK
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { buildConfig = true; viewBinding = true }
    packaging { jniLibs { useLegacyPackaging = false } }
}

dependencies {
    implementation(project(":core"))
    implementation(project(":vision-android"))
    implementation(project(":data"))
    implementation(libs.coroutines.android)
    implementation(libs.serialization.json)
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.9.1")
    implementation("androidx.lifecycle:lifecycle-service:2.8.4")
    implementation("com.google.android.material:material:1.12.0")
    // Deliberately absent: okhttp, retrofit, firebase, any analytics SDK.
}
```

`vision-android/build.gradle.kts` (the relevant part):

```kotlin
dependencies {
    api(project(":core"))
    implementation(libs.tflite)
    implementation(libs.tflite.gpu)
    implementation(libs.tflite.gpu.api)
    implementation(libs.tflite.support)
    implementation(libs.opencv)        // optional: see 2.4
}
```

`core/build.gradle.kts`:

```kotlin
plugins { alias(libs.plugins.kotlin.jvm); alias(libs.plugins.kotlin.serialization) }
dependencies {
    implementation(libs.serialization.json)
    testImplementation(libs.junit.api)
}
tasks.test { useJUnitPlatform() }
```

### 2.3 Model asset and license

* Asset: `app/src/main/assets/models/ra_detector_320.tflite` (int8 or fp16) plus `labels.txt`.
* **License.** Ultralytics YOLOv8 (code and the weights trained from it) is AGPL-3.0. Shipping a closed APK with it requires an Ultralytics Enterprise license, or you publish the full source under AGPL. If neither works for you, use an Apache-2.0 detector with the same I/O contract instead: YOLOX-Nano, NanoDet-Plus or RTMDet-tiny. The `Detector` interface (§4.2) hides the choice.
* **No pretrained model exists for this game.** You train it on frames from your own replays (§10.5). Card art and unit sprites are Supercell IP. Do not redistribute the dataset, and do not bundle card art in the APK. Hand-slot templates are captured on-device from the user's own screen during calibration (§4.4).

### 2.4 OpenCV: optional

The pipeline needs only resize, crop, template matching on very small patches, and HSV thresholding. All of these are about 200 lines of Kotlin on `IntArray`. OpenCV adds roughly 10–20 MB per ABI (estimate). Ship it behind a flag (`useOpenCv`), keep the pure-Kotlin path as the default, and drop OpenCV from the dependencies if the benchmarks in §10.6 show the Kotlin path stays under budget.

### 2.5 `app/proguard-rules.pro`

```proguard
# --- TensorFlow Lite ---
-keep class org.tensorflow.lite.** { *; }
-keep interface org.tensorflow.lite.** { *; }
-keepclassmembers class org.tensorflow.lite.** { native <methods>; }
-dontwarn org.tensorflow.lite.**
-keep class org.tensorflow.lite.gpu.GpuDelegateFactory$Options { *; }

# --- OpenCV ---
-keep class org.opencv.** { *; }
-keepclassmembers class org.opencv.** { native <methods>; }
-dontwarn org.opencv.**

# --- kotlinx.serialization (meta DB / layout JSON) ---
-keepattributes *Annotation*, InnerClasses
-keepclassmembers class dev.royaladvisor.** {
    *** Companion;
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class dev.royaladvisor.**$$serializer { *; }

# --- Room ---
-keep class * extends androidx.room.RoomDatabase
-keep @androidx.room.Entity class *
-dontwarn androidx.room.paging.**
```

---

## 3. Permissions and runtime flow

### 3.1 Onboarding state machine (MainActivity)

```
[Start] → ConsentActivity (ToS + scope screen; mode = REPLAY default)
        → POST_NOTIFICATIONS (API 33+ runtime request)
        → Overlay permission  → verify canDrawOverlays()
        → Mode choice:
             REPLAY  → pick video (ACTION_OPEN_DOCUMENT, video/*)  → start pipeline
             LIVE    → second ToS confirmation (§11) → MediaProjection consent → start pipeline
```

```kotlin
// MainActivity.kt (excerpt)
private val notifPerm = registerForActivityResult(ActivityResultContracts.RequestPermission()) { refresh() }

private val overlayPerm = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
    // Some OEMs grant the permission asynchronously; re-check after a short delay as well.
    lifecycleScope.launch { delay(300); refresh() }
}

private val projection = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
    if (r.resultCode == RESULT_OK && r.data != null) {
        val i = Intent(this, CaptureService::class.java)
            .putExtra(CaptureService.EXTRA_RESULT_CODE, r.resultCode)
            .putExtra(CaptureService.EXTRA_RESULT_DATA, r.data)
            .putExtra(CaptureService.EXTRA_MODE, Mode.LIVE.name)
        ContextCompat.startForegroundService(this, i)
        ContextCompat.startForegroundService(this, Intent(this, OverlayService::class.java))
    } else toast("Screen capture denied")
}

private val pickVideo = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
    uri ?: return@registerForActivityResult
    contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
    val i = Intent(this, CaptureService::class.java)
        .putExtra(CaptureService.EXTRA_MODE, Mode.REPLAY.name)
        .putExtra(CaptureService.EXTRA_VIDEO_URI, uri)
    ContextCompat.startForegroundService(this, i)
    ContextCompat.startForegroundService(this, Intent(this, OverlayService::class.java))
}

fun requestOverlay() = overlayPerm.launch(
    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))

fun requestCapture() {
    val mpm = getSystemService(MediaProjectionManager::class.java)
    projection.launch(mpm.createScreenCaptureIntent())     // the consent token is single-use: request it again every session
}

private fun refresh() {
    ui.overlayOk = Settings.canDrawOverlays(this)
    ui.notifOk = Build.VERSION.SDK_INT < 33 ||
        checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PERMISSION_GRANTED
}
```

### 3.2 CaptureService: Android 14 ordering rules

Android 14 requires these steps in this exact order, or the service throws `SecurityException` or `IllegalStateException`:

1. `startForeground(id, notif, FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)` **before** `getMediaProjection()`.
2. `projection.registerCallback(cb, handler)` **before** `createVirtualDisplay()`.
3. Call `createVirtualDisplay()` **once** per token. To resize, use `VirtualDisplay.resize()`; never create a second display.
4. In `onStop`, the user or system revoked the projection. Tear everything down and return to MainActivity.

Android 14 also lets the user share **a single app** instead of the whole screen. That mode works well here: share only the game.

```kotlin
class CaptureService : LifecycleService() {
    companion object {
        const val EXTRA_RESULT_CODE = "rc"; const val EXTRA_RESULT_DATA = "rd"
        const val EXTRA_MODE = "mode"; const val EXTRA_VIDEO_URI = "uri"
        private const val NOTIF_ID = 41
    }

    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private lateinit var captureThread: HandlerThread
    private lateinit var pipeline: AdvisorPipeline
    private var videoSource: VideoFrameSource? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        val mode = Mode.valueOf(intent?.getStringExtra(EXTRA_MODE) ?: Mode.REPLAY.name)
        val fgsType = if (mode == Mode.LIVE) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                      else ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE   // replay needs no projection
        ServiceCompat.startForeground(this, NOTIF_ID, buildNotification(mode), fgsType)

        pipeline = AdvisorPipeline.create(applicationContext)   // engines + overlay bus
        captureThread = HandlerThread("ra-capture").apply { start() }

        when (mode) {
            Mode.LIVE -> startProjection(intent!!)
            Mode.REPLAY -> startReplay(intent!!.getParcelableExtra(EXTRA_VIDEO_URI, Uri::class.java)!!)
        }
        return START_NOT_STICKY            // a projection token can't be reused after process death
    }

    private fun startProjection(intent: Intent) {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        val p = mpm.getMediaProjection(
            intent.getIntExtra(EXTRA_RESULT_CODE, 0),
            intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)!!
        ) ?: return stopSelf()
        projection = p
        val h = Handler(captureThread.looper)
        p.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() = shutdown()
            override fun onCapturedContentResize(width: Int, height: Int) {   // API 34
                val (w, h2) = CaptureSize.fit(width, height)
                display?.resize(w, h2, resources.displayMetrics.densityDpi)
                reader?.close(); reader = newReader(w, h2, h); display?.surface = reader!!.surface
            }
        }, h)

        val (w, hgt) = CaptureSize.forDisplay(this)              // §3.3 → e.g. 720x1280 or 720x1560
        reader = newReader(w, hgt, h)
        display = p.createVirtualDisplay("ra-capture", w, hgt, resources.displayMetrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader!!.surface, null, h)
    }

    private fun newReader(w: Int, h: Int, handler: Handler) =
        ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, /*maxImages=*/2).apply {
            setOnImageAvailableListener({ r -> pipeline.onImageAvailable(r) }, handler)
        }

    private fun startReplay(uri: Uri) {
        videoSource = VideoFrameSource(this, uri, pipeline::onFrame).also { it.start() }
    }

    private fun shutdown() {
        // Single teardown path, used by onStop, onDestroy and errors.
        videoSource?.stop(); videoSource = null
        display?.release(); display = null
        reader?.setOnImageAvailableListener(null, null); reader?.close(); reader = null
        projection?.stop(); projection = null
        if (::pipeline.isInitialized) pipeline.close()
        if (::captureThread.isInitialized) captureThread.quitSafely()
        stopService(Intent(this, OverlayService::class.java))
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() { shutdown(); super.onDestroy() }
}
```

> When the replay is a **file**, there is no reason to run a capture-type FGS. Replay therefore runs under `specialUse`, and the mediaProjection FGS type is only claimed in LIVE.

### 3.3 Capture size

```kotlin
object CaptureSize {
    /** Keep the native aspect ratio, short side = 720. Portrait game ⇒ e.g. 720x1280 (16:9) or 720x1600 (20:9). */
    fun forDisplay(ctx: Context): Pair<Int, Int> {
        val b = ctx.getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
        return fit(b.width(), b.height())
    }
    fun fit(w: Int, h: Int): Pair<Int, Int> {
        val short = minOf(w, h); val s = 720f / short
        fun even(v: Float) = (v.roundToInt() / 2) * 2
        return if (w <= h) even(w * s) to even(h * s) else even(w * s) to even(h * s)
    }
}
```

All ROIs (§4.1) are stored as **fractions of the game viewport**, not as pixels. The game viewport itself is found once per session by detecting letterbox bars, because the game letterboxes on tall phones.

### 3.4 Frame loop: drop if busy, always release

```kotlin
class AdvisorPipeline(...) : Closeable {
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "ra-vision").apply { priority = Thread.NORM_PRIORITY + 1 } }
    private val busy = AtomicBoolean(false)
    private var bmp: Bitmap? = null               // reused; owned by the worker after hand-off
    private var rgba = RgbaFrame.EMPTY

    fun onImageAvailable(r: ImageReader) {
        val img = try { r.acquireLatestImage() } catch (e: IllegalStateException) { null } ?: return
        try {
            if (!busy.compareAndSet(false, true)) { stats.dropped++; return }  // drop: worker still on the previous frame
            val frame = copyToFrame(img)                                        // copies the pixels, so img can be closed now
            val t = img.timestamp / 1_000_000
            worker.execute {
                try { process(frame, t) } catch (e: Throwable) { diag.error(e) } finally { busy.set(false) }
            }
        } finally {
            img.close()                                                         // ALWAYS release, on every path
        }
    }

    /** rowStride-safe copy: rowStride is usually > width*4 because of GPU alignment. */
    private fun copyToFrame(img: Image): RgbaFrame {
        val plane = img.planes[0]
        val w = img.width; val h = img.height
        val ps = plane.pixelStride; val rs = plane.rowStride
        val pad = (rs - ps * w) / ps
        val b = bmp?.takeIf { it.width == w + pad && it.height == h }
            ?: Bitmap.createBitmap(w + pad, h, Bitmap.Config.ARGB_8888).also { bmp?.recycle(); bmp = it }
        plane.buffer.rewind(); b.copyPixelsFromBuffer(plane.buffer)
        return BitmapFrames.toRgbaFrame(b, cropWidth = w, reuse = rgba).also { rgba = it }
    }
    // NOTE: rgba is reused. Safe because busy==true guarantees the worker isn't reading it.

    private fun process(frame: RgbaFrame, tMs: Long) {
        val fs = vision.analyze(frame.masked(overlay.lastDrawnRects()))   // §9.5: hide our own overlay from vision
        val deck = deckCtx.update(fs)
        val elixir = elixirTracker.update(fs, deck)
        val opp = opponent.update(fs)
        val mode = fsm.update(fs, elixir, opp)
        val sug = decision.decide(fs, deck, opp, elixir, mode)
        overlay.post(OverlayModel(fs, elixir, opp, sug, mode, diag.snapshot()))
    }
}
```

### 3.5 OverlayService: windows

```kotlin
private fun renderLayerParams() = WindowManager.LayoutParams(
    MATCH_PARENT, MATCH_PARENT,
    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
    PixelFormat.TRANSLUCENT
).apply {
    // Android 12+ "untrusted touch" rule: a NOT_TOUCHABLE overlay from another UID passes touches through
    // only if its window alpha ≤ InputManager.maximumObscuringOpacityForTouch (default 0.8).
    // Above that, the system BLOCKS the game's touches. Keep it at 0.8.
    alpha = 0.8f
    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
    title = "RoyalAdvisor-render"
}
```

* **Render layer.** Full screen, `OverlayView` (a custom `View` with `onDraw`). It has no `OnTouchListener`, no clickable children, and `isClickable = false`.
* **Bubble layer.** `WRAP_CONTENT` 48 dp, flags `FLAG_NOT_FOCUSABLE | FLAG_LAYOUT_NO_LIMITS`. It is touchable and handles only its own drag and tap. Taps cycle the panel visibility (`ALL → ELIXIR_ONLY → OFF`). Long-press stops both services. Panel toggles are also available as notification actions, so the bubble can be hidden entirely.
* The bubble consumes touches only inside its own 48 dp bounds. Nothing is ever dispatched to another window.

---

## 4. Vision engine

### 4.1 Regions (fractions of the game viewport, portrait)

`layout_profiles.json` holds starting values that are **unverified** and must be calibrated on a replay (§10.4). They vary with aspect ratio and game UI updates.

```json
{
  "profile": "portrait_16x9_default",
  "source": "unverified",
  "arena":       { "x": 0.000, "y": 0.060, "w": 1.000, "h": 0.740 },
  "hand_slots": [
    { "x": 0.225, "y": 0.840, "w": 0.170, "h": 0.120 },
    { "x": 0.410, "y": 0.840, "w": 0.170, "h": 0.120 },
    { "x": 0.595, "y": 0.840, "w": 0.170, "h": 0.120 },
    { "x": 0.780, "y": 0.840, "w": 0.170, "h": 0.120 }
  ],
  "next_slot":   { "x": 0.030, "y": 0.880, "w": 0.110, "h": 0.080 },
  "elixir_bar":  { "x": 0.180, "y": 0.965, "w": 0.790, "h": 0.025 },
  "elixir_digit":{ "x": 0.200, "y": 0.955, "w": 0.060, "h": 0.040 },
  "timer":       { "x": 0.780, "y": 0.065, "w": 0.200, "h": 0.040 },
  "towers": {
    "ENEMY_LEFT":  { "x": 0.150, "y": 0.150, "w": 0.180, "h": 0.012 },
    "ENEMY_KING":  { "x": 0.380, "y": 0.080, "w": 0.240, "h": 0.012 },
    "ENEMY_RIGHT": { "x": 0.670, "y": 0.150, "w": 0.180, "h": 0.012 },
    "MY_LEFT":     { "x": 0.150, "y": 0.640, "w": 0.180, "h": 0.012 },
    "MY_KING":     { "x": 0.380, "y": 0.730, "w": 0.240, "h": 0.012 },
    "MY_RIGHT":    { "x": 0.670, "y": 0.640, "w": 0.180, "h": 0.012 }
  },
  "arena_grid": { "cols": 18, "rows": 32, "source": "unverified" }
}
```

### 4.2 Pipeline

```kotlin
interface Detector { fun detect(frame: RgbaFrame, roi: RectF): List<Detection> }   // TFLite impl lives in vision-android

class VisionEngine(
    private val layout: LayoutProfile,
    private val detector: Detector,
    private val handMatcher: HandMatcher,
    private val digits: DigitMatcher,
    private val screenClassifier: ScreenClassifier,
    private val tracker: IouTracker = IouTracker(),
    private val grid: ArenaGrid = ArenaGrid(layout),
) {
    fun analyze(f: RgbaFrame): FrameState {
        val t = f.tMs
        val vp = layout.viewport(f)                                  // letterbox-corrected
        val screen = screenClassifier.classify(f, vp)                // cheap: color histograms of 3 probes
        if (screen != ScreenKind.MATCH) {
            tracker.reset()
            return FrameState.nonMatch(t, screen)
        }

        val hand = layout.handSlots.map { handMatcher.match(f, vp.map(it)) }      // Conf<CardId>
        val next = handMatcher.match(f, vp.map(layout.nextSlot), small = true)
        val elixir = digits.readInt(f, vp.map(layout.elixirDigit), range = 0..10)
            .crossCheckWithBar(barFill(f, vp.map(layout.elixirBar)))              // §4.5
        val timer = digits.readClock(f, vp.map(layout.timer))                     // "m:ss" → seconds
        val overtime = detectOvertimeBanner(f, vp)
        val towers = layout.towers.mapValues { (_, r) -> towerHp(f, vp.map(r)) }

        val dets = detector.detect(f, vp.map(layout.arena))
            .filter { it.score >= GameConstants.DET_SCORE_MIN }               // 0.35 pre-gate; final gate 0.6 downstream
        val (entities, spawned) = tracker.update(dets, t) { box -> grid.toTile(box.bottomCenter()) to grid.sideOf(box) }

        return FrameState(t, screen, hand, next, elixir, timer, overtime, towers, entities, spawned)
    }
}
```

### 4.3 Detector (TFLite, 320×320)

* Input is a letterboxed arena crop at 320×320 RGB, normalized to [0, 1]. Use int8-quantized weights if the delegate supports them; otherwise fp16.
* Output follows the YOLOv8 export layout `[1, 4 + C, N]` with N = 2100 at 320 px. Decode it to `cx, cy, w, h, class scores`, then run class-aware NMS at IoU 0.45.
* Classes: one per troop/building/spell visual, plus `tower_*`, plus the effects `spell_area_*` (log roll, fireball impact, zap flash …). With 120+ card classes, collect **≥150 labeled instances per class** before you trust the per-class AP. See §10.5 for the hierarchical fallback.
* **Side** is decided by the health-bar color above the unit (blue = mine, red = enemy). This is a small HSV test in a box just above the detection, and it is far more reliable than y-position near the river.

```kotlin
class TfliteDetector(ctx: Context, asset: String, labels: List<CardId>) : Detector, Closeable {
    private val interpreter: Interpreter
    private val gpu: GpuDelegate?
    private val input = ByteBuffer.allocateDirect(1 * 320 * 320 * 3 * 4).order(ByteOrder.nativeOrder())
    private val output: Array<Array<FloatArray>>          // [1][4+C][2100]

    init {
        val opts = Interpreter.Options().setNumThreads(4)
        gpu = if (CompatibilityList().isDelegateSupportedOnThisDevice)
            GpuDelegate(CompatibilityList().bestOptionsForThisDevice).also { opts.addDelegate(it) } else null
        interpreter = Interpreter(FileUtil.loadMappedFile(ctx, asset), opts)
        val shape = interpreter.getOutputTensor(0).shape()     // validate at load; fail loudly
        require(shape[0] == 1 && shape[1] == 4 + labels.size) { "model/labels mismatch: ${shape.contentToString()}" }
        output = Array(1) { Array(shape[1]) { FloatArray(shape[2]) } }
    }

    override fun detect(frame: RgbaFrame, roi: RectF): List<Detection> {
        val lb = Letterbox.fill(frame, roi, 320, input)        // returns scale+pad for un-mapping
        interpreter.run(input, output)
        return Yolo.decode(output[0], labels, scoreMin = 0.35f)
            .let { Nms.classAware(it, iou = 0.45f) }
            .map { it.copy(box = lb.unmap(it.box)) }
    }
    override fun close() { interpreter.close(); gpu?.close() }
}
```

### 4.4 IoU tracker (persistent entity IDs)

```kotlin
class IouTracker(private val iouMin: Float = 0.3f, private val maxAgeMs: Long = 400) {
    private val tracks = mutableListOf<Track>(); private var nextId = 1
    fun update(dets: List<Detection>, t: Long, place: (RectF) -> Pair<Tile, Side>): Pair<List<Entity>, List<Entity>> {
        val unmatched = dets.toMutableList(); val born = mutableListOf<Entity>()
        // Greedy match: highest IoU first, same class only (falls back to any class if IoU > 0.6 → reclass with vote)
        val pairs = tracks.flatMap { tr -> unmatched.map { d -> Triple(tr, d, iou(tr.box, d.box)) } }
            .filter { it.third >= iouMin }.sortedByDescending { it.third }
        val usedT = HashSet<Track>(); val usedD = HashSet<Detection>()
        for ((tr, d, _) in pairs) {
            if (tr in usedT || d in usedD) continue
            if (tr.cls != d.cls && iou(tr.box, d.box) < 0.6f) continue
            tr.observe(d, t); usedT += tr; usedD += d
        }
        unmatched.removeAll(usedD)
        for (d in unmatched) {
            val (tile, side) = place(d.box)
            val tr = Track(nextId++, d, t, side); tracks += tr
            if (tr.isSpawnCandidate()) born += tr.toEntity(tile)   // a spawn = new track not explained by a split/occlusion
        }
        tracks.removeAll { t - it.lastSeen > maxAgeMs }
        return tracks.map { it.toEntity(place(it.box).first) } to born
    }
}
```

A track's class is the **majority vote** over its last 8 observations. That suppresses single-frame misclassification. A spawn reaches the downstream engines only after the track survives **3 frames** or **150 ms**. Spells get a dedicated short-lived class set with a 1-frame confirmation, because their effects last only a few frames.

### 4.5 Hand cards, OCR and tower HP

**Hand recognition (pHash + template).**
1. Calibration (one time per deck, in replay mode): the user scrubs to a frame where a card is in hand and taps "capture" in **MainActivity**. That is our own UI, not the overlay. The 4 slot crops are stored as templates in app-private storage, keyed by the card the user picks. Nothing ships in the APK.
2. Runtime: compute a 64-bit DCT pHash of each slot crop (32×32 gray → 8×8 low-frequency block). The candidates are the cards of the saved decks. Score = `1 − hamming/64`. If the best two are within 0.05, run a normalized cross-correlation on a 48×48 crop to break the tie.
3. A slot that is **greyed out** (unaffordable) has lower saturation. Compare pHash on the luminance-normalized image, then report `affordable = saturation > τ` as a separate signal. This gives a free cross-check of elixir (§5).
4. Confidence = calibrated score. Below 0.6 the value is `UNKNOWN`.

**Elixir digit.** Binarize the digit ROI (white text + dark outline → threshold on V channel), take the connected components, and match each component against 11 templates (`0`…`9`, plus a two-component `10`) with NCC. Then cross-check against the **bar fill**: the fraction of pink/magenta pixels along the bar's center row, times 10. The bar also shows the partial fill, which is how the fractional part is measured.

```kotlin
fun barFill(f: RgbaFrame, r: Rect): Float {
    val y = r.centerY(); var lit = 0
    for (x in r.left until r.right) if (isElixirPink(f.argb(x, y))) lit++
    return 10f * lit / r.width()      // continuous 0..10, includes partial pip
}
```

**Timer.** Same digit matcher on `m:ss`. When the overtime banner is present, the clock counts overtime. Phase comes from `Phase.fromClock(sec, overtime)` (§5.2).

**Tower HP.** HP-bar fill fraction along the bar row: the count of bar-colored pixels (blue for mine, red for enemy) divided by the bar width. A destroyed tower shows no bar and the tower detector class reports a rubble state, so the result is `0`. A tower at full HP often hides its bar, so the value is `1.0` when a tower is detected and has no bar.

### 4.6 Confidence gate

Every field is `Conf<T>`. A field with `p < 0.6` is `UNKNOWN` (`value = null`). Downstream rules:
* `ElixirTracker` predicts through UNKNOWN measurements (no update step).
* `OpponentDeckInferencer` ignores spawns with `p < 0.6`.
* `DecisionEngine` emits nothing if any **required** input for the chosen suggestion is UNKNOWN.

### 4.7 Latency budget (estimates; measure per device in §10.6)

| Stage | Budget | Note |
|---|---|---|
| Capture → `acquireLatestImage` | ≤ 33 ms | frame interval at 30 fps; not additive if the worker keeps up |
| Copy + crop + letterbox | 6 ms | single reused Bitmap/IntArray |
| Detector 320×320 | 80 ms | GPU delegate on a mid-range SoC (estimate) |
| Hand + OCR + towers | 8 ms | pure Kotlin on small crops |
| All engines | ≤ 25 ms | measured: target < 3 ms; the budget is slack |
| Draw | 16 ms | one `invalidate()` per result |
| **Total** | **< 160 ms** | the effective analysis rate is ~6–8 Hz; capture keeps running at 30 Hz and drops frames |

Optimization: run the detector at most every 2nd accepted frame. Hand, elixir and timer reads are cheap and run on every frame.

---

## 5. Elixir tracker

### 5.1 Constants (all in `GameConstants`, `source = "unverified"`)

```kotlin
object GameConstants {
    const val CONF_GATE = 0.6f
    const val DET_SCORE_MIN = 0.35f
    const val ELIXIR_MAX = 10f
    const val ELIXIR_START = 5f
    const val REGEN_SINGLE_S = 2.8f          // seconds per elixir
    const val REGEN_DOUBLE_S = 1.4f
    const val REGEN_TRIPLE_S = 0.93f
    const val REGULATION_S = 180
    const val DOUBLE_STARTS_AT_REMAINING_S = 60      // last minute of regulation: verify on current season
    // Overtime phases (double, then triple) vary by game mode/season → read from the clock+banner, keep configurable.
}
```

### 5.2 Phase detection

```kotlin
fun Phase.Companion.fromClock(remainingS: Int?, overtime: Boolean?, cfg: PhaseConfig): Phase = when {
    remainingS == null -> Phase.UNKNOWN
    overtime == true && remainingS <= cfg.overtimeTripleAtRemainingS -> Phase.OVERTIME_TRIPLE
    overtime == true -> Phase.OVERTIME_DOUBLE
    remainingS <= cfg.doubleAtRemainingS -> Phase.DOUBLE
    else -> Phase.SINGLE
}
fun Phase.ratePerSec() = when (this) {
    Phase.SINGLE -> 1f / REGEN_SINGLE_S
    Phase.DOUBLE, Phase.OVERTIME_DOUBLE -> 1f / REGEN_DOUBLE_S
    Phase.OVERTIME_TRIPLE -> 1f / REGEN_TRIPLE_S
    else -> 0f
}
```

The regen rate also gets an **empirical cross-check**. When no card is played for ≥ 3 s, regress the OCR bar fill against time. If the slope disagrees with the phase rate by more than 30 %, the clock read is suspect: set `phaseConfidence` low and use the measured slope.

### 5.3 Filter

The state is 2-D, `x = [elixir, rate]`. The rate has a strong prior from the phase. Plays are a known control input, `u = −cost`, at the play time.

```kotlin
class ElixirTracker(private val cfg: PhaseConfig = PhaseConfig.DEFAULT) {
    // x = [e, r]
    private var e = GameConstants.ELIXIR_START; private var r = 1f / GameConstants.REGEN_SINGLE_S
    private var P = floatArrayOf(0.25f, 0f, 0f, 0.0004f)            // 2x2 row-major
    private val qE = 0.02f; private val qR = 1e-5f                  // process noise per second
    private val rOcrInt = 0.35f; private val rBar = 0.08f           // measurement variances
    private var lastT = -1L
    private val plays = ArrayDeque<Play>()                          // my confirmed plays
    private var disagreeSinceMs = -1L
    var leaked = 0f; private set

    fun update(fs: FrameState, deck: ActiveDeckContext): ElixirState {
        if (fs.screen != ScreenKind.MATCH) return ElixirState.inactive()
        val t = fs.tMs; val dt = if (lastT < 0) 0f else (t - lastT) / 1000f; lastT = t
        val phase = Phase.fromClock(fs.timerSec.value, fs.overtime.value, cfg)
        val rPrior = phase.ratePerSec()

        // ---- predict
        val eNew = e + r * dt
        if (eNew > ELIXIR_MAX) leaked += eNew - ELIXIR_MAX
        e = eNew.coerceIn(0f, ELIXIR_MAX)
        if (e >= ELIXIR_MAX) r = r // regen stops at cap; rate state still describes the phase
        P = predictCov(P, dt, qE * dt, qR * dt)
        // pull rate toward the phase prior (pseudo-measurement on r)
        if (phase != Phase.UNKNOWN) measure(H = 1, z = rPrior, R = 4e-5f)

        // ---- control: my plays (card left hand + friendly spawn of that card within 600 ms)
        for (p in detectMyPlays(fs, deck)) { e = (e - p.cost).coerceAtLeast(0f); plays += p; P[0] += 0.05f }

        // ---- measurement: OCR integer (floor of true value) + bar fill (continuous)
        fs.elixirOcr.takeIf { it.known }?.value?.let { z ->
            measure(H = 0, z = z + 0.5f, R = rOcrInt)       // integer display = floor(e) → centre of the bin
        }
        val bar = fs.elixirBarFill
        if (bar.known) measure(H = 0, z = bar.value!!, R = rBar)

        // ---- re-anchor rule (§5.4)
        reanchorIfNeeded(fs, t)

        val sigma = sqrt(P[0])
        return ElixirState(
            myElixir = e, rate = r, phase = phase,
            elixirConfidence = (1f - (sigma / 1.5f)).coerceIn(0f, 1f),
            leaked = leaked, lastPlays = plays.takeLast(8)
        )
    }
    // measure(): standard scalar Kalman update on component H (0 = e, 1 = r); omitted for brevity:
    // y = z - x[H]; S = P[H,H] + R; K = P[:,H]/S; x += K*y; P -= K * P[H,:]
}
```

### 5.4 Play-history cross-check

* **My play detection.** A card disappears from hand slot *i* (`hand[i]` changes, and the old card ID is ≠ the new one), and within ±600 ms a `MINE`-side spawn appears whose class maps to that card, or its spell effect class does. Both signals are required. Hand-only means a misread; spawn-only means a split unit or a mirror.
* **Disagreement.** If `|e_kalman − e_ocr| > 1` holds continuously for > 2 s and the play-history estimate (last anchor + regen − Σ costs) is within 0.5 of the Kalman value, then OCR is wrong. Raise `rOcrInt` ×4 for 5 s (OCR distrusted), keep the estimate, and set `elixirConfidence` ≤ 0.7.
* **Re-anchor.** If OCR and bar fill **agree with each other** (within 0.5) but disagree with play history for > 2 s, the play history is wrong (a missed or double-counted play). Snap `e` to the OCR/bar value and reset `P[0] = 0.1`.

This refines the brief's "trust play-history". The tiebreak goes to whichever **two** of the three sources agree. Two independent pixel sources outvote one inference chain.

### 5.5 Opponent elixir

```kotlin
class OpponentElixir(private val cfg: PhaseConfig) {
    private var mean = ELIXIR_START; private var varE = 0f
    fun update(dtS: Float, phase: Phase, enemyPlays: List<Play>, detectionMissRate: Float): Pair<Float, Float> {
        mean = (mean + phase.ratePerSec() * dtS).coerceAtMost(ELIXIR_MAX)
        varE += 0.01f * dtS                            // timing jitter of play detection
        for (p in enemyPlays) {
            mean -= p.cost
            if (mean < 0f) { mean = 0f; varE += 1f }   // impossible ⇒ we missed regen or misread a card
            varE += 0.15f
        }
        // An unseen play (missed detection) is the main error: inflate the band by the miss rate.
        val band = 1.96f * sqrt(varE + detectionMissRate * 4f)
        if (mean >= ELIXIR_MAX - 0.01f) varE *= 0.5f   // at cap the uncertainty collapses (they can't hold more)
        return mean to band.coerceAtMost(5f)
    }
}
```

The overlay shows this as `Opp ≈ 6 ±2`, **never** as a single number. When the band is > 3, it shows `Opp: ?`.

### 5.6 Overlay output

A thin bar across the top of the hand area with `7.4  ⟳1.4s`. Bar color: white in single phase, pink in double, gold in triple. Alpha scales with `elixirConfidence`.

---

## 6. Opponent deck inferencer

### 6.1 Meta deck database (asset `meta_decks.json`)

You build and maintain this file yourself, e.g. curated from your own ladder observations. Popularity is a static prior. The schema:

```json
{
  "version": 3,
  "source": "curated-manually",
  "cards": {
    "hog_rider":   { "cost": 4, "type": "troop",    "roles": ["win_condition", "building_targeter"] },
    "the_log":     { "cost": 2, "type": "spell",    "roles": ["small_spell"] },
    "golem":       { "cost": 8, "type": "troop",    "roles": ["win_condition", "tank"] },
    "mega_knight": { "cost": 7, "type": "troop",    "roles": ["tank", "splash", "anti_swarm"] }
  },
  "decks": [
    {
      "id": "hog_26",
      "name": "Hog 2.6 Cycle",
      "cards": ["hog_rider","musketeer","ice_golem","cannon","fireball","the_log","skeletons","ice_spirit"],
      "archetype": "cycle",
      "avgElixir": 2.6,
      "winCondition": "hog_rider",
      "keyCards": ["hog_rider","cannon","ice_golem"],
      "hardCounters": ["pekka","mini_pekka","tornado","tombstone"],
      "weakTo": ["heavy_splash_beatdown"],
      "popularity": 0.031
    }
  ]
}
```

At load time, a validator rejects a deck that doesn't have exactly 8 unique known card IDs, and rejects any `avgElixir` that differs from the computed average by > 0.05.

### 6.2 Algorithm

```kotlin
class OpponentDeckInferencer(
    private val db: MetaDb,
    private val pMiss: Float = 0.02f,                 // P(observe card | card NOT in deck): misdetection floor
) {
    private val seen = LinkedHashMap<CardId, Long>()  // first-seen time
    private val playLog = mutableListOf<Play>()
    private var logPost = DoubleArray(db.decks.size) { ln(db.decks[it].popularity.coerceAtLeast(1e-4).toDouble()) }
    private var towerTroop: CardId? = null
    private val oppElixir = OpponentElixir(PhaseConfig.DEFAULT)

    fun reset() { seen.clear(); playLog.clear(); logPost = DoubleArray(db.decks.size) { ln(db.decks[it].popularity.toDouble()) } }

    fun update(fs: FrameState, phase: Phase, dtS: Float): OpponentModel {
        val newPlays = fs.spawnsThisFrame
            .filter { it.side == Side.ENEMY && it.score >= CONF_GATE }
            .mapNotNull { db.cardForVisual(it.cls) }             // e.g. "skeleton_unit" ×3 → one "skeletons" play
            .let(::dedupeMultiUnitSpawns)
            .map { Play(it, fs.tMs, db.cost(it)) }

        for (p in newPlays) {
            playLog += p
            if (seen.putIfAbsent(p.card, p.tMs) == null) observeNewCard(p.card)
        }
        towerTroop = towerTroop ?: detectTowerTroop(fs)

        val (eMean, eBand) = oppElixir.update(dtS, phase, newPlays, detectionMissRate = 0.1f)
        return buildModel(eMean, eBand)
    }

    /** Bayes step: P(obs|deck) = 1 if card ∈ deck else pMiss. Soft, so one misdetection doesn't zero the true deck. */
    private fun observeNewCard(c: CardId) {
        val lIn = 0.0; val lOut = ln(pMiss.toDouble())
        for (i in logPost.indices) logPost[i] += if (c in db.decks[i].cardSet) lIn else lOut
    }

    private fun posterior(): DoubleArray {
        val m = logPost.max(); val w = DoubleArray(logPost.size) { exp(logPost[it] - m) }
        val s = w.sum(); for (i in w.indices) w[i] /= s; return w
    }

    private fun buildModel(eMean: Float, eBand: Float): OpponentModel {
        val p = posterior()
        val order = p.indices.sortedByDescending { p[it] }
        val top = order.take(5).map { db.decks[it].id to p[it].toFloat() }

        // Probability each unseen card is in their deck: Σ_decks p(deck) · 1[card ∈ deck]
        val cardP = HashMap<CardId, Double>()
        for (i in p.indices) if (p[i] > 1e-4) for (c in db.decks[i].cards) if (c !in seen) cardP.merge(c, p[i], Double::plus)
        val remaining = cardP.entries.sortedByDescending { it.value }.take(6).map { it.key to it.value.toFloat() }

        // Did the observations fit anything? (max likelihood vs. "all seen cards in deck")
        val fitsAny = db.decks.any { d -> seen.keys.all { it in d.cardSet } }
        val archetype = when {
            seen.size < 3 -> ArchetypeGuess.Unknown(watchFor = highestEntropyCard(cardP))
            fitsAny && p[order[0]] >= 0.7 -> ArchetypeGuess.Deck(db.decks[order[0]].archetype, p[order[0]].toFloat())
            fitsAny -> ArchetypeGuess.Mixed(archetypeMass(p))
            else -> ArchetypeGuess.Heuristic(heuristicArchetype(seen.keys, playLog))
        }
        return OpponentModel(
            seenCards = seen.keys.toList(), likelyArchetype = archetype, topDecks = top,
            likelyRemaining = remaining, opponentElixirEstimate = eMean, opponentElixirBand = eBand,
            cyclePosition = cycleEstimate(), towerTroop = towerTroop,
        )
    }

    /** The card whose presence is most uncertain (p≈0.5) carries the most information when it shows up or doesn't. */
    private fun highestEntropyCard(cardP: Map<CardId, Double>): CardId? =
        cardP.maxByOrNull { (_, q) -> val x = q.coerceIn(1e-6, 1 - 1e-6); -(x * ln(x) + (1 - x) * ln(1 - x)) }?.key
}
```

### 6.3 Cycle position

Clash Royale's hand is a queue. The card you play goes to the back, behind the 4 cards waiting. A card the opponent played at index *k* in `playLog` is back in their hand after **4 more plays** (`k + 4`). The engine exposes:

* `cycle.outOfHand`: the **last 4** cards played. The waiting queue holds exactly these 4, so they are **not** in hand right now, and the oldest of them is their next card. (Corrected during implementation: an earlier draft said "last 3".)
* `cycle.inHand`: once all 8 cards have been seen, hand = deck − last 4 plays.

A missed play shifts the estimate. When `detectionMissRate` is high, report it as "likely".

### 6.4 Archetype fallback (no DB fit)

```kotlin
fun heuristicArchetype(seen: Set<CardId>, log: List<Play>): Archetype {
    val avg = seen.map(db::cost).average()
    val roles = seen.flatMap(db::roles).groupingBy { it }.eachCount()
    val bridgePlays = log.count { it.tile != null && it.tile.isNearBridge() }
    return when {
        roles["tank"] ?: 0 >= 1 && avg >= 4.0 -> Archetype.BEATDOWN
        roles["bait_spell_target"] ?: 0 >= 2 -> Archetype.BAIT
        bridgePlays >= log.size / 2 && log.size >= 4 -> Archetype.BRIDGE_SPAM
        avg <= 3.0 -> Archetype.CYCLE
        else -> Archetype.CONTROL
    }
}
```

The tower troop only shifts the archetype prior by ≤ 10 %. It never selects a deck.

### 6.5 Output

```kotlin
data class OpponentModel(
    val seenCards: List<CardId>,
    val likelyArchetype: ArchetypeGuess,               // Unknown(watchFor) | Deck(arch,p) | Mixed(map) | Heuristic(arch)
    val topDecks: List<Pair<String, Float>>,
    val likelyRemaining: List<Pair<CardId, Float>>,
    val opponentElixirEstimate: Float,
    val opponentElixirBand: Float,
    val cyclePosition: CycleEstimate,
    val towerTroop: CardId?,
)
```

---

## 7. Multi-deck management

### 7.1 Room schema

```kotlin
@Entity(tableName = "decks")
data class DeckEntity(
    @PrimaryKey val deckId: String,                 // UUID
    val name: String,
    val cards: List<String>,                        // exactly 8 CardId keys (TypeConverter → JSON)
    val notes: String = "",
    val winCondition: String,
    val preferredCounters: Map<String, CounterRule>,// enemy card → rule
    val contextJson: String,                        // DeckContext (heatmap, timings…) as JSON
    val updatedAt: Long,
)

@Serializable data class CounterRule(
    val card: String,              // my card
    val tile: Tile,                // placement, in my-side coordinates
    val tileLane: Lane = Lane.AUTO,// AUTO = mirror x to the lane the threat is in
    val elixirThreshold: Int,      // min elixir to suggest it (cost + reserve)
    val reason: String,
    val priority: Int = 0,
)

@Serializable data class DeckContext(
    val counters: Map<String, List<CounterRule>>,   // enemy card → ordered options
    val placementHeatmap: FloatArray,               // cols*rows, row-major, my half only meaningful
    val winCondition: WinCondition,                 // {type, card, cycleCards, pushTiming}
    val hardCounters: List<String>,                 // enemy cards that wreck this deck
    val weakTo: List<Archetype>,
    val matchupWeights: Map<Archetype, Float>,      // 0.5..1.5
)

@Dao interface DeckDao {
    @Query("SELECT * FROM decks ORDER BY updatedAt DESC") fun all(): Flow<List<DeckEntity>>
    @Upsert suspend fun upsert(d: DeckEntity)
    @Delete suspend fun delete(d: DeckEntity)
}
```

The editor (`ui/deck/DeckEditActivity`) enforces 8 unique cards from `CardCatalogRepository`. It shows the computed average elixir and keeps per-card counter rules in a list editor.

### 7.2 Active-deck auto-detection

```kotlin
class DeckContextEngine(private val decks: () -> List<Deck>) {
    private var locked: Deck? = null
    private var askedThisSession = false

    fun update(fs: FrameState): ActiveDeckContext {
        if (fs.screen != ScreenKind.MATCH) return ActiveDeckContext(locked, needsUserPick = false)
        locked?.let { return ActiveDeckContext(it, false) }

        val visible = (fs.hand + fs.next).filter { it.known }.map { it.value!! }.toSet()
        if (visible.size < 3) return ActiveDeckContext(null, false)
        val candidates = decks().filter { d -> visible.all { it in d.cardSet } }
        return when {
            candidates.size == 1 -> { locked = candidates[0]; ActiveDeckContext(locked, false) }
            candidates.isEmpty() -> ActiveDeckContext(null, false)            // unknown deck: suggestions off
            else -> ActiveDeckContext(null, needsUserPick = !askedThisSession.also { askedThisSession = true },
                                      ambiguous = candidates)
        }
    }
    fun userPicked(d: Deck) { locked = d }
    fun onMatchEnd() { /* keep lock for the session: same deck usually */ }
}
```

The "ask once" bubble appears **on the bubble window**, the touchable one: 2–3 deck names, one tap each. The choice is remembered for the session. With a single saved deck, this step never shows.

### 7.3 Three example decks

Card costs are listed for the average-elixir check. Verify costs and balance changes against the current game before relying on them.

**A. Hog 2.6 Cycle**: `hog_rider 4, musketeer 4, ice_golem 2, cannon 3, fireball 4, the_log 2, skeletons 1, ice_spirit 1` → 21/8 = **2.63**

```json
{
  "winCondition": { "type": "bridge_pressure", "card": "hog_rider",
                    "cycleCards": ["ice_spirit","skeletons","the_log","ice_golem"],
                    "pushTiming": "hog + ice_spirit when opp elixir est < 4 or after a positive defense" },
  "hardCounters": ["pekka","mini_pekka","tornado","tombstone","building_heavy"],
  "weakTo": ["BEATDOWN"],
  "matchupWeights": { "CYCLE": 1.0, "BEATDOWN": 0.8, "BAIT": 1.1, "CONTROL": 1.0, "BRIDGE_SPAM": 0.9 },
  "counters": {
    "hog_rider":   [{ "card":"cannon", "tile":{"x":8,"y":11}, "elixirThreshold":3, "reason":"Cannon center pulls Hog, +1." }],
    "giant":       [{ "card":"cannon", "tile":{"x":8,"y":11}, "elixirThreshold":3, "reason":"Cannon pull, Musk behind." },
                    { "card":"skeletons", "tile":{"x":-1,"y":-1}, "tileLane":"ON_THREAT", "elixirThreshold":1, "reason":"Skellies on Giant for DPS." }],
    "goblin_barrel":[{ "card":"the_log", "tile":{"x":-1,"y":-1}, "tileLane":"ON_THREAT", "elixirThreshold":2, "reason":"Log barrel, +1." }],
    "minion_horde":[{ "card":"fireball", "tile":{"x":-1,"y":-1}, "tileLane":"ON_THREAT", "elixirThreshold":4, "reason":"Fireball horde, +1." }]
  }
}
```

**B. Log Bait**: `goblin_barrel 3, princess 3, goblin_gang 3, knight 3, inferno_tower 5, rocket 6, the_log 2, ice_spirit 1` → 26/8 = **3.25**

```json
{
  "winCondition": { "type": "spell_bait", "card": "goblin_barrel",
                    "cycleCards": ["ice_spirit","the_log","knight"],
                    "pushTiming": "barrel after their small spell is out of cycle (cycle tracker), or rocket tower in OT" },
  "hardCounters": ["the_log","barbarian_barrel","valkyrie","bowler"],
  "weakTo": ["CONTROL"],
  "matchupWeights": { "BEATDOWN": 1.1, "CYCLE": 0.95, "BAIT": 1.0, "CONTROL": 0.85, "BRIDGE_SPAM": 1.0 },
  "counters": {
    "mega_knight": [
      { "card":"knight", "tile":{"x":8,"y":9}, "elixirThreshold":3, "priority":1,
        "reason":"MK push: Knight 4-tile pull to center, both towers hit. 3 elixir." },
      { "card":"inferno_tower", "tile":{"x":8,"y":10}, "elixirThreshold":5, "priority":2,
        "reason":"Inferno center melts MK, +2." }
    ],
    "golem":       [{ "card":"inferno_tower", "tile":{"x":8,"y":10}, "elixirThreshold":5, "reason":"Inferno on Golem, +3." }],
    "hog_rider":   [{ "card":"inferno_tower", "tile":{"x":8,"y":10}, "elixirThreshold":5, "reason":"Inferno pull." },
                    { "card":"knight", "tile":{"x":-1,"y":-1}, "tileLane":"IN_FRONT", "elixirThreshold":3, "reason":"Knight tank + tower." }]
  }
}
```

**C. Golem Beatdown**: `golem 8, night_witch 4, baby_dragon 4, lumberjack 4, tornado 3, lightning 6, mega_minion 3, barbarian_barrel 2` → 34/8 = **4.25**

```json
{
  "winCondition": { "type": "beatdown", "card": "golem",
                    "cycleCards": ["barbarian_barrel","mega_minion","tornado"],
                    "pushTiming": "golem in back at 10 elixir or in double; support at bridge when golem reaches river" },
  "hardCounters": ["inferno_tower","inferno_dragon","pekka"],
  "weakTo": ["CYCLE","BRIDGE_SPAM"],
  "matchupWeights": { "BEATDOWN": 1.0, "CYCLE": 0.8, "BAIT": 1.15, "CONTROL": 1.1, "BRIDGE_SPAM": 0.85 },
  "counters": {
    "hog_rider":   [{ "card":"tornado", "tile":{"x":-1,"y":-1}, "tileLane":"ON_THREAT", "elixirThreshold":3, "reason":"Tornado Hog to King tower." }],
    "goblin_gang": [{ "card":"barbarian_barrel", "tile":{"x":-1,"y":-1}, "tileLane":"ON_THREAT", "elixirThreshold":2, "reason":"BBarrel gang, +1." }]
  }
}
```

### 7.4 Worked example: Mega Knight vs Knight pull

Situation: the opponent drops Mega Knight (7) at the left bridge. Tiles are in **my-side coordinates** on an 18×32 grid, `x` 0–17 left→right, `y = 0` my back row, river around `y = 15–16` (verify with calibration).

1. Vision: an enemy track `mega_knight` is born at tile (3, 17) with score 0.82. After 3 frames it is confirmed as a spawn.
2. Opponent model: `seen += mega_knight`, MK-containing decks gain mass. `opponentElixirEstimate` drops by 7 → e.g. `0.8 ± 1.2`.
3. FSM: an enemy troop is headed to my side → **DEFEND**.
4. Candidates from the active deck (Log Bait) that are in hand or next: `knight` (in hand, cost 3) and `inferno_tower` (next slot, not playable now).
5. `myElixir = 4.1` ≥ `knight.elixirThreshold (3)`. Inferno is not in hand, so it is excluded from the immediate pick. It is offered as the follow-up.
6. Placement: the rule tile (8, 9) is the center, ~4 tiles inside the left lane from the bridge line. Mega Knight targets the nearest ground unit. Knight drawn to center keeps MK walking inward, inside the range of **both** princess towers and the king, instead of locking onto the left tower.
7. Suggestion: `Knight @ (8, 9)`. Reason: **"MK push: Knight 4-tile pull, 3 elixir."** Follow-up hint: "Inferno next, 5 elixir, ~2.1 s."
8. Note: Knight alone **does not kill** MK. The trade only becomes positive with tower damage plus Inferno, so the engine scores this as `tower_preserved` high and `trade` neutral (§8.2).

---

## 8. Decision engine and match state machine

### 8.1 FSM

```
           enemy troop on/approaching my side
  WAIT ───────────────────────────────────────▶ DEFEND
   ▲  ▲                                         │
   │  │  no threats ≥1.5s & my unit survived     │
   │  └──────────── COUNTERPUSH ◀───────────────┘
   │                   │  push ended / unit died
   │                   ▼
   │  opponent archetype BAIT|CYCLE (p≥0.6) and spell targets visible
   ├──────────────── SPELL_CYCLE
   │
   └─ overtime banner ──▶ OVERTIME (sub-mode; still runs DEFEND/COUNTERPUSH logic with OT weights)
```

```kotlin
enum class MatchMode { WAIT, DEFEND, COUNTERPUSH, SPELL_CYCLE, OVERTIME }

class MatchStateMachine(private val minDwellMs: Long = 600) {
    var mode = MatchMode.WAIT; private set
    private var since = 0L
    private var lastDefenderId: EntityId? = null

    fun update(fs: FrameState, el: ElixirState, opp: OpponentModel): MatchMode {
        val t = fs.tMs
        val threats = fs.entities.filter { it.side == Side.ENEMY && it.tile.y <= 18 }   // my half + bridge lip
        val myAlive = fs.entities.filter { it.side == Side.MINE }
        val towerDrop = fs.towerDelta(Side.MINE) < -0.02f                           // HP falling now
        val next = when {
            fs.overtime.value == true && threats.isEmpty() -> MatchMode.OVERTIME
            threats.isNotEmpty() || towerDrop -> MatchMode.DEFEND.also {
                lastDefenderId = myAlive.maxByOrNull { e -> e.lastSeenMs }?.id
            }
            mode == MatchMode.DEFEND && myAlive.any { it.id == lastDefenderId } -> MatchMode.COUNTERPUSH
            opp.likelyArchetype.isAny(Archetype.BAIT, Archetype.CYCLE, pMin = 0.6f) &&
                spellTargetsVisible(fs) -> MatchMode.SPELL_CYCLE
            else -> MatchMode.WAIT
        }
        // Hysteresis: DEFEND preempts immediately; other transitions need min dwell.
        if (next != mode && (next == MatchMode.DEFEND || t - since >= minDwellMs)) { mode = next; since = t }
        return mode
    }
}
```

### 8.2 Decision scoring

```kotlin
class DecisionEngine(private val cooldownMs: Long = 1500) {
    private var lastKey: String? = null; private var lastAt = 0L

    fun decide(fs: FrameState, deck: ActiveDeckContext, opp: OpponentModel, el: ElixirState, mode: MatchMode): Suggestion? {
        val d = deck.deck ?: return null
        if (fs.screen != ScreenKind.MATCH || el.elixirConfidence < CONF_GATE) return null
        val playable = fs.hand.mapIndexedNotNull { i, c -> c.takeIf { it.known }?.value?.let { i to it } }

        val cands: List<Candidate> = when (mode) {
            MatchMode.DEFEND, MatchMode.OVERTIME -> defend(fs, d, opp, el, playable)
            MatchMode.COUNTERPUSH -> counterpush(fs, d, opp, el, playable)
            MatchMode.SPELL_CYCLE -> spellValue(fs, d, opp, el, playable)
            MatchMode.WAIT -> waitAdvice(d, opp, el, playable)       // e.g. "hold — leak at 10 in 3s: cycle Ice Spirit back"
        }
        val best = cands.maxByOrNull { it.score } ?: return null
        if (best.confidence < CONF_GATE) return null                 // silence beats a bad hint
        if (best.cost > el.myElixir + 0.05f) return null             // hide if unaffordable (§9.3)

        val key = "${best.card.key}@${best.tile}"
        if (key == lastKey && fs.tMs - lastAt < cooldownMs) return best.toSuggestion(repeat = true)
        lastKey = key; lastAt = fs.tMs
        return best.toSuggestion(repeat = false)
    }

    private fun defend(fs: FrameState, d: Deck, opp: OpponentModel, el: ElixirState, hand: List<Pair<Int, CardId>>): List<Candidate> {
        val threat = fs.entities.filter { it.side == Side.ENEMY }.maxByOrNull { threatValue(it) } ?: return emptyList()
        val rules = d.context.counters[threat.cls.key].orEmpty()
        return rules.mapNotNull { r ->
            val slot = hand.firstOrNull { it.second.key == r.card }?.first ?: return@mapNotNull null   // (a) in hand
            val cost = d.cost(r.card)
            if (el.myElixir < r.elixirThreshold) return@mapNotNull null                               // (b) affordable
            val trade = (threatCost(threat) - cost).toFloat()                                         // +ve = good trade
            val tradeW = sigmoid(trade / 2f)                                                          // 0..1
            val towerW = towerPreserved(r, threat, fs)                                                // 0..1 heuristic
            val matchW = d.context.matchupWeights[opp.archetypeOrNull()] ?: 1f                        // (c) archetype
            val conf = minOf(threat.score, fs.hand[slot].p, el.elixirConfidence)
            Candidate(r.card, slot, resolveTile(r, threat), cost,
                score = tradeW * towerW * matchW - 0.05f * r.priority,
                confidence = conf,
                reason = r.reason.take(48))
        }
    }
}
```

`towerPreserved()` is a lookup. It is 1.0 when the rule's tile pulls the threat to center and the threat is a building-targeter or a tank, 0.6 when it only absorbs damage, and 0.3 when the card arrives after the threat has reached the tower (ETA from distance ÷ speed table in the card catalog).

**Next card.** If the best counter is the `next` card and `myElixir` will cover it by the time it rotates in, emit a **pre-hint** (dim ghost, no arrow): "Inferno next, ~2.1 s".

**COUNTERPUSH.** Applies when my defender survived with > 40 % HP and sits on my side. The engine picks the win-condition card if it's in hand and `myElixir ≥ cost + 1`, and places it at the bridge **in the defender's lane**. Timing = time for the defender to reach the bridge. Example reason: "Hog at bridge in 2s, you have 6 elixir."

**SPELL_CYCLE.** Applies when the opponent's likely remaining cards include a bait target and their counter spell is out of cycle per §6.3. The engine suggests the bait card ("Barrel now: their Log is out of cycle"). When the spell value is ≥ 2× its cost, it suggests a value spell (Fireball on Musketeer + Princess clump). Otherwise it suggests **holding** the spell, as a text-only hint.

### 8.3 Reason-string rules

≤ 48 chars, format `<threat>: <card> <placement>, <cost/trade>`, e.g.:
* `MK push, Knight 4-tile pull, 3 elixir.`
* `Barrel: Log now, +1.`
* `Their Log out of cycle: Barrel.`

---

## 9. Overlay rendering

### 9.1 Layers (one `OverlayView`, three draw passes)

| Layer | Content | Position |
|---|---|---|
| (a) Elixir | thin bar (6 dp), `7.4 ⟳1.4s`, phase color | above the hand row |
| (b) Opponent panel | up to 8 seen-card chips, `likely: Hog 2.6 (72%)`, `remaining: Fireball, Skeletons`, `Opp ≈ 6 ±2`, `out of cycle: Log, Fireball, Skel` | top band, under the timer, clear of the arena center |
| (c) Suggestion | ghost card 64×64 at alpha 0.7, pulsing ring (scale 1.0→1.25, 900 ms), arrow from the hand slot center to the tile center, elixir badge (green if `myElixir ≥ cost`, red otherwise) | arena |

Card chips and ghosts are drawn **from the user's own captured hand templates** (§4.5), with a text label as the fallback. The APK contains no game art.

### 9.2 Drawing

```kotlin
class OverlayView(ctx: Context) : View(ctx) {
    @Volatile private var model: OverlayModel? = null
    private val ring = ValueAnimator.ofFloat(1f, 1.25f).apply {
        duration = 900; repeatMode = ValueAnimator.REVERSE; repeatCount = ValueAnimator.INFINITE
        addUpdateListener { invalidate() }
    }
    init { isClickable = false; isFocusable = false; setWillNotDraw(false) }

    fun post(m: OverlayModel) { model = m; postInvalidateOnAnimation() }

    override fun onDraw(c: Canvas) {
        val m = model ?: return
        if (m.frame.screen != ScreenKind.MATCH) return                       // menu/loading/opening: draw nothing
        if (m.panels.elixir) drawElixir(c, m.elixir)
        if (m.panels.opponent) drawOpponent(c, m.opponent)
        val s = m.suggestion ?: return
        if (m.elixir.myElixir < s.cost || s.confidence < CONF_GATE) return  // §9.3 hide rules
        if (m.frame.openingAnimation) return
        drawGhost(c, s, alpha = 0.7f, scale = ring.animatedValue as Float)
        drawArrow(c, from = m.layout.handSlotCenter(s.handSlot), to = m.layout.tileCenter(s.tile))
        drawBadge(c, s.cost, affordable = m.elixir.myElixir >= s.cost)
        drawReason(c, s.reason)
        lastDrawn = computeDrawnRects(m)                                   // for vision masking (§9.5)
    }
}
```

### 9.3 Hide rules (all must pass for layer c)

* `screen == MATCH`, and the opening animation is not active (the first ~3 s after the arena appears, or until the timer starts counting).
* `suggestion.confidence ≥ 0.6`.
* `myElixir ≥ cost`. The red badge only shows on **pre-hints** for the next card.
* The active deck is known (not ambiguous).

### 9.4 Bubble

48 dp circle. Drag moves the bubble and it snaps to the nearest edge. A tap cycles `ALL → ELIXIR+OPP → OFF`. Long-press opens a 3-item radial menu: Pause, Pick deck, Stop. Notification actions duplicate the same toggles.

### 9.5 Feedback loop: the overlay is captured too

MediaProjection captures our own overlay, so the detector would see the ghost troop. Mitigations, all on by default:
1. **Mask.** `OverlayView` publishes the screen rects it drew last frame. Before analysis, `RgbaFrame.masked(rects)` paints them with the median color of their border, and any detection whose box is > 50 % inside a mask is dropped.
2. **Panel placement.** Panels stay outside the hand, elixir, timer and tower ROIs.
3. **Ghost style.** Ghosts carry a 2 px magenta outline, a color the game never uses, which a cheap pre-filter rejects.

`FLAG_SECURE` on the overlay would **black out** those pixels in the capture rather than hide them. That is worse, so it is not used.

---

## 10. APK build and testing

### 10.1 Build commands

```bash
./gradlew :core:test                      # pure JVM unit tests
./gradlew :app:assembleDebug              # → app/build/outputs/apk/debug/app-debug.apk
./gradlew :app:bundleRelease              # → app/build/outputs/bundle/release/app-release.aab
./gradlew :app:connectedDebugAndroidTest  # instrumentation (device/emulator)
```

### 10.2 Size estimate (estimate; measure with `apkanalyzer`)

| Part | arm64-only | with v7a |
|---|---|---|
| OpenCV native (if kept) | ~12–20 MB | +~10 MB |
| TFLite + GPU delegate | ~4–10 MB | +~4 MB |
| Model (320 px nano, int8 / fp16) | ~3 / ~6 MB | — |
| Meta DB + layouts + labels | < 1 MB | — |
| Kotlin/AndroidX/Material (R8) | ~4 MB | — |
| **Total** | **~25–40 MB**, ~45 MB with OpenCV + both ABIs | |

The `.aab` lets Play split by ABI. Dropping OpenCV (§2.4) brings the APK to about 15–20 MB.

### 10.3 Static guarantees in CI

```bash
APK=app/build/outputs/apk/debug/app-debug.apk
aapt2 dump permissions "$APK" | tee perms.txt
! grep -E 'INTERNET|BIND_ACCESSIBILITY_SERVICE|ACCESS_NETWORK_STATE' perms.txt
! aapt2 dump xmltree --file AndroidManifest.xml "$APK" | grep -q 'accessibilityservice'
! unzip -l "$APK" | grep -E '\.(png|webp)$' | grep -iE 'card_|troop_'   # no bundled game art
```

### 10.4 Calibration (replay)

1. Record a replay of your own match with the system screen recorder, same device.
2. In REPLAY mode, open **Calibrate**. It shows a frame scrubber in MainActivity (normal touchable UI).
3. Drag the ROI boxes onto the arena, hand, elixir, timer and towers. The app saves `layout_profiles.json` for this aspect ratio in app-private storage with `source = "calibrated:<device>:<date>"`.
4. Scrub to where each of your 8 cards is in hand. Tap → assign a card ID → template saved.
5. Mark one tile at each bridge and the king tower. The arena grid is fit by an affine transform from those 3 points.

### 10.5 Detector training (offline, on PC)

* Export frames from your replays at 5 fps. Label boxes with CVAT or Label Studio, one class per unit visual.
* Bootstrap: train a **coarse** detector first (classes `unit_ground`, `unit_air`, `building`, `spell_effect`, `tower`) plus a **crop classifier** (MobileNetV3-small, 64×64) for card identity. This needs far less data per card than a 120-class detector. Merge into one model once each class has enough labels.
* Export: `yolo export format=tflite imgsz=320 int8=True`, or the equivalent for an Apache-2.0 detector. Verify the output tensor shape at load (§4.3).
* Holdout: whole matches, never random frames, or the score is inflated by near-duplicate frames.

### 10.6 Unit tests (core, JVM only)

```kotlin
class ElixirTrackerTest {
    private fun stream(seconds: Int, phase: Phase, plays: Map<Int, Int> = emptyMap(), noise: Float = 0f, seed: Int = 1) =
        SyntheticFrameGenerator(seed).elixirStream(seconds, fps = 10, phase, plays, ocrNoiseProb = noise)

    @Test fun `regenerates at single rate from 5`() {
        val tr = ElixirTracker(); var last: ElixirState? = null
        stream(5, Phase.SINGLE).forEach { last = tr.update(it, DeckFixtures.hog26Ctx) }
        last!!.myElixir shouldBe (5f + 5f / 2.8f plusOrMinus 0.25f)
    }

    @Test fun `caps at 10 and counts leak`() {
        val tr = ElixirTracker(); var s: ElixirState? = null
        stream(20, Phase.SINGLE).forEach { s = tr.update(it, DeckFixtures.hog26Ctx) }
        s!!.myElixir shouldBe (10f plusOrMinus 0.05f)
        s!!.leaked shouldBeGreaterThan 1.5f
    }

    @Test fun `double phase regen`() { /* 4 s from 2.0 → 2.0 + 4/1.4 ≈ 4.86 */ }

    @Test fun `subtracts confirmed play cost`() {
        // play hog (4) at t=1s while holding 7 → ~3 + regen
    }

    @Test fun `survives 20 percent OCR garbage`() {
        val tr = ElixirTracker(); val truth = SyntheticFrameGenerator(7).trueElixir
        stream(30, Phase.SINGLE, plays = mapOf(3 to 4, 9 to 2, 15 to 3), noise = 0.2f, seed = 7)
            .forEach { val s = tr.update(it, DeckFixtures.hog26Ctx); abs(s.myElixir - truth(it.tMs)) shouldBeLessThan 0.8f }
    }

    @Test fun `re-anchors after missed play`() {
        // drop the spawn of a play from the stream (hand change only) → OCR+bar agree → tracker snaps within 2.5 s
    }
}

class OpponentDeckInferencerTest {
    private val db = MetaDb.load(File("src/test/resources/meta_decks_test.json"))

    @Test fun `hog 2_6 reveal sequence converges`() {
        val inf = OpponentDeckInferencer(db)
        listOf("ice_spirit", "hog_rider", "cannon", "the_log").forEachIndexed { i, c -> inf.feed(c, tMs = i * 4000L) }
        inf.model().topDecks.first() shouldBe ("hog_26" to (it > 0.7f))
        inf.model().likelyRemaining.map { it.first.key } shouldContainAnyOf listOf("fireball", "musketeer", "skeletons", "ice_golem")
    }

    @Test fun `single misdetection does not kill true deck`() {
        val inf = OpponentDeckInferencer(db)
        listOf("hog_rider", "golem" /* false positive */, "cannon", "ice_spirit", "the_log").forEach(inf::feed)
        inf.model().topDecks.first().first shouldBe "hog_26"
    }

    @Test fun `under 3 cards returns watch-for`() {
        val inf = OpponentDeckInferencer(db); inf.feed("the_log")
        inf.model().likelyArchetype.shouldBeInstanceOf<ArchetypeGuess.Unknown>().watchFor shouldNotBe null
    }

    @Test fun `off-meta deck falls back to heuristic archetype`() { /* golem + lightning + two unknown cards → BEATDOWN */ }

    @Test fun `randomized: true deck in top-3 after 5 reveals in 95 percent of 2000 sims`() {
        // sample deck by popularity, reveal random order, 3% misdetection → assert hit rate ≥ 0.95
    }

    @Test fun `opponent elixir starts at 5 and band widens with misses`() { /* … */ }
}

class DeckContextEngineTest {
    @Test fun `locks the unique superset deck`() { /* hand ⊂ hog26 only → locked */ }
    @Test fun `ambiguous asks once per session`() { /* two decks share the 4 cards → needsUserPick true once, then false */ }
    @Test fun `unknown hand gives no deck and no suggestions`() { /* … */ }
}

class DecisionEngineTest {
    @Test fun `MK at bridge with Knight in hand and 4 elixir suggests Knight center`() {
        val s = DecisionEngine().decide(Fixtures.mkAtLeftBridge(myElixir = 4.1f), Fixtures.logBaitCtx, Fixtures.oppUnknown, Fixtures.elixir(4.1f), MatchMode.DEFEND)
        s!!.card.key shouldBe "knight"; s.tile shouldBe Tile(8, 9); s.reason shouldStartWith "MK push"
    }
    @Test fun `returns null when unaffordable`() { /* 2 elixir, knight costs 3 → null */ }
    @Test fun `returns null when confidence below gate`() { /* threat score 0.5 → null */ }
}
```

`SyntheticFrameGenerator` (in `core`) substitutes for live capture in all tests. It emits `FrameState` streams directly, using a ground-truth elixir model, scripted plays for both sides, a clock, OCR corruption (random digit swaps, drop-outs, ±1 errors), spawn detection misses and false positives. A second mode renders **actual RGBA frames** (colored rectangles for units, real digit glyphs from a font) for testing `VisionEngine`'s ROI/OCR code without game footage.

### 10.7 REPLAY_MODE

```kotlin
interface FrameSource : Closeable { fun start() }

/** Decodes a local video with MediaCodec into an ImageReader surface: same downstream path as live. */
class VideoFrameSource(
    ctx: Context, private val uri: Uri, private val sink: (RgbaFrame, Long) -> Unit,
    private val speed: Float = 1f, private val loop: Boolean = false,
) : FrameSource {
    private val extractor = MediaExtractor().apply { setDataSource(ctx, uri, null) }
    private lateinit var codec: MediaCodec
    private lateinit var reader: ImageReader
    private val thread = HandlerThread("ra-replay").apply { start() }

    override fun start() {
        val track = (0 until extractor.trackCount).first { extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith("video/") }
        extractor.selectTrack(track)
        val fmt = extractor.getTrackFormat(track)
        val (w, h) = CaptureSize.fit(fmt.getInteger(MediaFormat.KEY_WIDTH), fmt.getInteger(MediaFormat.KEY_HEIGHT))
        reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)   // decoder → GPU scale → RGBA via surface
        reader.setOnImageAvailableListener({ r -> /* same copy+release path as live */ }, Handler(thread.looper))
        codec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!)
        codec.configure(fmt, reader.surface, null, 0)
        codec.setCallback(PacedCallback(extractor, speed, loop), Handler(thread.looper))  // renders at PTS/speed
        codec.start()
    }
    override fun close() { runCatching { codec.stop(); codec.release() }; reader.close(); extractor.release(); thread.quitSafely() }
}
```

Replay extras:
* **Speed control** at 0.25×–4×, plus a frame-step mode. In step mode the engines run on every frame, with no drops, for deterministic tuning.
* **Overlay rendered in-app** on a `TextureView`, not as a system overlay. Replay needs no `SYSTEM_ALERT_WINDOW` at all, and the overlay feedback loop (§9.5) disappears.
* **Session log:** JSONL of `FrameState`, `ElixirState`, `OpponentModel` and `Suggestion` per analyzed frame. It is saved to app storage for offline diffing when you change thresholds.
* **Heatmap editor:** tap tiles on a paused frame to paint `placementHeatmap` values for the active deck.

---

## 11. Safety and scope

**What the app does not do**, enforced in code and checked by CI:
* No input injection: no `dispatchGesture`, no `Instrumentation`, no `input tap` shell, no `AccessibilityService` declared or bound. The render overlay is `FLAG_NOT_TOUCHABLE` with alpha ≤ 0.8, so touches pass straight to the game.
* No game memory reads, no root, no ptrace, no hooking frameworks.
* No packet capture: no `VpnService`, no `INTERNET` permission.
* No bundled game assets. Card visuals come from the user's own screen at calibration.

**ToS.** Using a real-time advisor during a live online match is very likely a violation of Supercell's Terms of Service and fair-play rules, and can lead to account action. The app is built for **replay analysis and personal training**:

* **REPLAY_MODE is the default.** `BuildConfig.DEFAULT_REPLAY_MODE = true`. First launch goes straight to "Open recording".
* **Live mode is opt-in.** It sits behind Settings → Advanced → "Live overlay". Enabling it shows a full-screen ToS warning that requires typing `I UNDERSTAND`. The opt-in is stored per install and is asked again after every app update.
* **Live mode is labelled.** While it runs, a persistent notification reads "Live overlay active — may violate game ToS". One action stops it.
* **Build flag.** `LIVE_MODE_AVAILABLE = false` produces a replay-only build with no MediaProjection code path, intended for distribution.

---

## Appendix A: build order

1. `core` model + `GameConstants` + `SyntheticFrameGenerator` → ElixirTracker and Inferencer with tests green.
2. `data` (Room + meta DB loader + validator) → 3 example decks seeded on first run.
3. `app` replay path: `VideoFrameSource` → in-app TextureView overlay → calibration UI.
4. `VisionEngine` ROI/OCR/hand on the synthetic RGBA frames, then on your replays.
5. Detector: coarse model + classifier → `TfliteDetector` → tracker → spawn events.
6. FSM + DecisionEngine → tune on replay logs.
7. Live path (CaptureService + OverlayService + masking), gated as in §11.

## Appendix B: open items that need your input or a measurement

| Item | How to obtain |
|---|---|
| ROI fractions for your device aspect | §10.4 calibration on one replay |
| Arena grid size and river rows | 3-point calibration, then verify by eye that tiles align with the game's own placement grid |
| Double/overtime timings for the current season | read the clock + banner on a replay that reaches overtime; update `PhaseConfig` |
| Card costs after balance changes | edit `meta_decks.json` `cards` table; the validator recomputes `avgElixir` |
| Detector weights | §10.5; none exist until you train them |
| Real latency on your phone | `diag` overlay line: per-stage ms (p50/p95) over a 3-min replay |
