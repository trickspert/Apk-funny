plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("com.google.devtools.ksp")
}

android {
    namespace = "dev.royaladvisor.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "dev.royaladvisor"
        minSdk = 29
        targetSdk = 34
        versionCode = 3
        versionName = "0.3.0"
        // arm64 covers current phones; add "armeabi-v7a" for old 32-bit devices, "x86_64" for emulators.
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
        buildConfigField("boolean", "DEFAULT_REPLAY_MODE", "true")
        buildConfigField("boolean", "LIVE_MODE_AVAILABLE", "true")
    }

    signingConfigs {
        create("release") {
            // Supplied by CI/env; never committed. Falls back to unsigned if absent.
            System.getenv("RA_KEYSTORE")?.let { storeFile = file(it) }
            storePassword = System.getenv("RA_KEYSTORE_PW")
            keyAlias = System.getenv("RA_KEY_ALIAS")
            keyPassword = System.getenv("RA_KEY_PW")
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
            // signed with the SDK's auto-generated debug keystore (~/.android/debug.keystore)
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (System.getenv("RA_KEYSTORE") != null) signingConfig = signingConfigs.getByName("release")
        }
    }

    androidResources { noCompress += listOf("tflite") }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { buildConfig = true }
    packaging { jniLibs { useLegacyPackaging = false } }
    lint { abortOnError = false; checkReleaseBuilds = false }
    testOptions { unitTests { isIncludeAndroidResources = true; isReturnDefaultValues = true } }
}

dependencies {
    implementation(project(":core"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.lifecycle:lifecycle-service:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    ksp("androidx.room:room-compiler:2.6.1")
    implementation("org.tensorflow:tensorflow-lite:2.16.1")
    implementation("org.tensorflow:tensorflow-lite-gpu:2.16.1")
    implementation("org.tensorflow:tensorflow-lite-gpu-api:2.16.1")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.13")
    testImplementation("androidx.test:core-ktx:1.6.1")
    testImplementation("androidx.test.ext:junit:1.2.1")
    // Deliberately absent: any networking, analytics or accessibility library.
}
