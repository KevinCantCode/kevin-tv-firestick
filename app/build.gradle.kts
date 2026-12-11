plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.kevintv.firetv"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.kevintv.firetv"
        minSdk = 25          // Fire OS 6+; the Fire TV Stick (3rd gen) is Fire OS 7 = Android 9 (API 28)
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"
        ndk { abiFilters += listOf("armeabi-v7a", "arm64-v8a") }
    }
    signingConfigs {
        // A fixed key kept in the project, so every build can update the copy already on the stick.
        create("kevintv") {
            storeFile = rootProject.file("keystore/kevintv.jks")
            storePassword = "kevintv"
            keyAlias = "kevintv"
            keyPassword = "kevintv"
        }
    }
    buildTypes {
        debug { signingConfig = signingConfigs.getByName("kevintv") }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("kevintv")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { buildConfig = true }
}

dependencies {
    val media3 = "1.9.0"
    implementation("androidx.media3:media3-exoplayer:$media3")
    implementation("androidx.media3:media3-exoplayer-hls:$media3")
    implementation("androidx.media3:media3-ui:$media3")
    // Software decoders (DTS, TrueHD, AC-3 ...) for the audio formats the stick can't decode itself.
    implementation("org.jellyfin.media3:media3-ffmpeg-decoder:$media3+1")
}
