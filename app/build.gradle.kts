plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.bikemode.callassistant"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.bikemode.callassistant"
        minSdk = 28
        targetSdk = 34
        versionCode = (System.getenv("VERSION_CODE") ?: "1").toInt()
        versionName = System.getenv("VERSION_NAME") ?: "1.0"
        ndk {
            // Real phones only; keeps the APK smaller.
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    signingConfigs {
        // A fixed key committed to the repo so every build can update the previous install.
        // This is a sideload-only personal app, not a Play Store key.
        create("shared") {
            storeFile = file("app-signing.keystore")
            storePassword = "bikemode"
            keyAlias = "bikemode"
            keyPassword = "bikemode"
        }
    }

    buildTypes {
        getByName("release") {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("shared")
        }
        getByName("debug") {
            signingConfig = signingConfigs.getByName("shared")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    androidResources {
        // Keep the speech model files uncompressed-friendly and never strip them.
        noCompress += listOf("mdl", "fst", "int", "conf", "mat")
    }
}

dependencies {
    implementation("net.java.dev.jna:jna:5.18.1@aar")
    implementation("com.alphacephei:vosk-android:0.3.75@aar")
}
