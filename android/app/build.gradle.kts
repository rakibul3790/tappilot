plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// ===== One place for the app's name, id and relay =====
val appName = "TapPilot"
val appId = "com.rakib.tappilot"
val defaultRelay = "https://relay.example.com"
// Version: only in the VERSION file at the repo root (relay reads the same file).
val appVersion = rootProject.file("../VERSION").readText().trim()
val appVersionCode = appVersion.split(".").map { it.toInt() }.let { (a, b, c) -> a * 10000 + b * 100 + c }
// ======================================================

// Fixed signing key (made and kept by the GitHub build, never in the repo as plain file).
// With the same key every time, a new APK installs over the old one and pairing stays.
val signKeystore: String? = System.getenv("TAPPILOT_KEYSTORE")?.takeIf { it.isNotBlank() }
val signPass: String? = System.getenv("TAPPILOT_KEYSTORE_PASS")?.takeIf { it.isNotBlank() }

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

    signingConfigs {
        if (signKeystore != null && signPass != null) {
            create("tappilot") {
                storeFile = file(signKeystore)
                storeType = "PKCS12"
                storePassword = signPass
                keyAlias = "tappilot"
                keyPassword = signPass
            }
        }
    }

    buildFeatures {
        buildConfig = true
    }

    buildTypes {
        debug {
            if (signKeystore != null && signPass != null) signingConfig = signingConfigs.getByName("tappilot")
        }
        release {
            isMinifyEnabled = false
            if (signKeystore != null && signPass != null) signingConfig = signingConfigs.getByName("tappilot")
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
