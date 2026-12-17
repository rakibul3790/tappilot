plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// ===== One place for the app's name, id and relay =====
val appName = "TapPilot"
val appId = "com.rakib.tappilot"
val defaultRelay = "https://relay.example.com"
val appVersion = "1.0.1"
val appVersionCode = 2
// ======================================================

android {
    namespace = "com.rakib.tappilot"
    compileSdk = 35

    defaultConfig {
        applicationId = appId
        minSdk = 30
        targetSdk = 35
        versionCode = appVersionCode
        versionName = appVersion
        resValue("string", "app_name", appName)
        buildConfigField("String", "APP_NAME", "\"$appName\"")
        buildConfigField("String", "DEFAULT_RELAY", "\"$defaultRelay\"")
    }

    buildFeatures {
        buildConfig = true
    }

    buildTypes {
        release {
            isMinifyEnabled = false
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
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.google.zxing:core:3.5.3")
}
