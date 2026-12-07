import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Optional release signing: keystore/release.properties (storeFile, storePassword, keyAlias, keyPassword)
val signingProps = Properties().apply {
    val f = rootProject.file("keystore/release.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

android {
    namespace = "io.github.trickspert.ubuntudesk"
    compileSdk = 34

    defaultConfig {
        applicationId = "io.github.trickspert.ubuntudesk"
        minSdk = 26
        // 28 on purpose: like Termux (F-Droid), so Android lets the app execute the Linux userland
        // it unpacks into its own data directory. Sideload-only; not for Play Store.
        targetSdk = 28
        versionCode = 2
        versionName = "2.0.0"
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        if (signingProps.isNotEmpty()) {
            create("release") {
                storeFile = rootProject.file(signingProps.getProperty("storeFile"))
                storePassword = signingProps.getProperty("storePassword")
                keyAlias = signingProps.getProperty("keyAlias")
                keyPassword = signingProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    // proot + loader ship as lib*.so so Android installs them executable in nativeLibraryDir
    packaging { jniLibs { useLegacyPackaging = true } }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    testOptions { unitTests.isReturnDefaultValues = true; unitTests.isIncludeAndroidResources = true }
    buildFeatures { buildConfig = true; viewBinding = true }
    lint {
        // targetSdk 28 is deliberate (see above)
        disable += listOf("ExpiredTargetSdkVersion", "OldTargetApi")
        abortOnError = false
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("org.apache.commons:commons-compress:1.27.1")

    testImplementation("junit:junit:4.13.2")
    // real org.json for parsing tests (android.jar only has stubs)
    testImplementation("org.json:json:20240303")
    // renders the shell to PNGs with real Android graphics (ShellRenderTest, run with -Pshots)
    testImplementation("org.robolectric:robolectric:4.14.1")
}

// Shell screenshots are slow (Robolectric native graphics): only with ./gradlew ... -Pshots
tasks.withType<Test>().configureEach {
    systemProperty("ud.shots", if (project.hasProperty("shots")) "1" else "0")
    systemProperty("ud.shotsDir", rootProject.file("docs/screenshots").absolutePath)
    // Robolectric fetches its Android runtime jar itself; Central rate-limits it, the mirror doesn't
    systemProperty("robolectric.dependency.repo.url", "https://maven-central.storage-download.googleapis.com/maven2")
    systemProperty("robolectric.dependency.repo.id", "central-mirror")
}
