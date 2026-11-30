plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.gifwall"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.gifwall"
        minSdk = 28
        targetSdk = 35
        // CI passes its run number so every published build is newer than the last (auto-update).
        versionCode = (project.findProperty("buildNumber") as String?)?.toIntOrNull()?.plus(100) ?: 17
        versionName = "2.8"
    }

    // Fixed key so new builds install over old ones without uninstalling.
    signingConfigs {
        create("shared") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        getByName("debug") { signingConfig = signingConfigs.getByName("shared") }
        getByName("release") {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("shared")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}
