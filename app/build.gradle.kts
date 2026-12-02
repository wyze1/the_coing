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
        // Rolled back to the Nov 26 app (2.4). CI passes its run number so this installs over the
        // newer builds (Android refuses a lower version number).
        versionCode = (project.findProperty("buildNumber") as String?)?.toIntOrNull()?.plus(100) ?: 200
        versionName = "2.4 (restored)"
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
