plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Version: CI passes -PappVersion=2.4.0 from the release tag; local builds use the default below.
// versionCode is derived from it (2.4.0 → 20400) so the in-app updater can compare versions.
val appVersion = (findProperty("appVersion") as String?)?.removePrefix("v") ?: "2.4.1"
val appVersionCode = appVersion.split(".").map { it.toIntOrNull() ?: 0 }.let { p ->
    (p.getOrElse(0) { 0 } * 10000) + (p.getOrElse(1) { 0 } * 100) + p.getOrElse(2) { 0 }
}
// GitHub "owner/repo" the app checks for updates (set in gradle.properties).
val updateRepo = (findProperty("lanaudio.updateRepo") as String?) ?: ""

android {
    namespace = "com.lanaudio"
    compileSdk = 35

    defaultConfig {
        // One APK for both devices: it opens the sender UI on a phone and the receiver UI on a TV.
        applicationId = "com.lanaudio.app"
        minSdk = 29          // AudioPlaybackCapture needs Android 10; every Google TV is newer than that
        targetSdk = 35
        versionCode = appVersionCode
        versionName = appVersion
        buildConfigField("String", "UPDATE_REPO", "\"$updateRepo\"")
    }

    signingConfigs {
        // GitHub Actions points LANAUDIO_KEYSTORE at your debug keystore (from the repo secret),
        // so its builds are signed exactly like the ones Android Studio makes on your PC.
        System.getenv("LANAUDIO_KEYSTORE")?.let { path ->
            create("ci") {
                storeFile = file(path)
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // Signed with the debug key so the release APK can be sideloaded directly.
            signingConfig = signingConfigs.findByName("ci") ?: signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        buildConfig = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.media:media:1.7.0")
    implementation("androidx.palette:palette-ktx:1.0.0")             // album-art colours                    // MediaStyle notification
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
}
