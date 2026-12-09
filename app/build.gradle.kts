plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Optional release signing, read from environment variables (set by the GitHub Actions release job from
// repository secrets). Nothing secret is stored in this repository.
val releaseKeystoreFile: String? = System.getenv("RELEASE_KEYSTORE_FILE")

android {
    namespace = "com.designstudio.smarthearpoc"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.designstudio.smarthearpoc"
        minSdk = 26          // AudioRouting listeners (24), AudioFocusRequest + LOW_LATENCY perf mode (26)
        targetSdk = 34       // Android 14: foreground service type "microphone" is enforced
        versionCode = 2
        versionName = "0.2.0-phase3"
    }

    signingConfigs {
        // Fixed, public debug key checked into the repo (standard Android debug credentials). Without this, every
        // GitHub runner would generate a NEW random debug key and Android would refuse to update the installed app
        // ("App not installed") because the signatures differ. NOT a release key and NOT secret.
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
        if (releaseKeystoreFile != null && file(releaseKeystoreFile).exists()) {
            create("release") {
                storeFile = file(releaseKeystoreFile)
                storePassword = System.getenv("RELEASE_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("RELEASE_KEY_ALIAS")
                keyPassword = System.getenv("RELEASE_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // With no keystore configured, fall back to the debug key so the release APK is still
            // installable for testing. Such a build is NOT suitable for Google Play.
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    lint { abortOnError = false }
}

// Intentionally NO third-party dependencies: framework APIs only.
