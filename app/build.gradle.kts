plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Signing.
//  - debug.keystore is committed to the repository: it is the well-known Android debug key, and
//    keeping one fixed file (instead of letting each CI run generate a new random debug key) is what
//    makes every build installable over the previous one, including in-app updates.
//  - If the KEYSTORE_* secrets are ever added, the release build uses that real key instead.
val keystoreFile: String? = System.getenv("KEYSTORE_FILE")
val hasReleaseKeystore = keystoreFile != null && File(keystoreFile).exists()

android {
    namespace = "com.fastshare.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.fastshare.app"
        minSdk = 24
        targetSdk = 35
        // The CI run number keeps versionCode increasing so new builds install over old ones.
        val run = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 1
        versionCode = run
        versionName = "2.0.$run"
    }

    signingConfigs {
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "fastshare"
            keyPassword = "android"
        }
        if (hasReleaseKeystore) {
            create("release") {
                storeFile = File(keystoreFile!!)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = if (hasReleaseKeystore) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("com.google.zxing:core:3.5.3") // drawing the QR code
    implementation("com.google.android.gms:play-services-code-scanner:16.1.0") // reading it
}
