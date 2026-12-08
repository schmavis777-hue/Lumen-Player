plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "app.lumen.player"
    compileSdk = 35

    defaultConfig {
        applicationId = "app.lumen.player"
        minSdk = 29          // Android 10+
        targetSdk = 34
        versionCode = 150
        versionName = "1.5.0"
    }

    // Fester Schlüssel, damit neue APKs ältere ohne Deinstallation aktualisieren.
    // Für eine Veröffentlichung im Play Store einen eigenen, geheimen Schlüssel verwenden.
    signingConfigs {
        create("lumen") {
            storeFile = file("lumen.keystore")
            storeType = "jks"
            storePassword = "lumenplayer"
            keyAlias = "lumen"
            keyPassword = "lumenplayer"
        }
    }

    buildTypes {
        getByName("release") {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("lumen")
        }
        getByName("debug") {
            signingConfig = signingConfigs.getByName("lumen")
        }
    }

    // Eine APK pro Prozessor-Typ: arm64-v8a passt für fast alle aktuellen Handys
    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a")
            isUniversalApk = false
        }
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true   // yt-dlp/Python/FFmpeg brauchen entpackte Bibliotheken
            pickFirsts += listOf("**/libc++_shared.so")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("org.videolan.android:libvlc-all:3.7.6")
    implementation("io.github.junkfood02.youtubedl-android:library:0.17.4")
    implementation("io.github.junkfood02.youtubedl-android:ffmpeg:0.17.4")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.documentfile:documentfile:1.0.1")
}
