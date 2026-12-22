plugins {
    id("com.android.application")
}

android {
    namespace = "com.smartmirror.sender"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.github.eful97.peekwall"
        // AudioPlaybackCapture (used for the audio track) is Android 10 / API 29.
        minSdk = 29
        targetSdk = 36
        // Set by the release workflow.
        versionCode = System.getenv("PEEKWALL_VERSION_CODE")?.toInt() ?: 1
        versionName = System.getenv("PEEKWALL_VERSION_NAME") ?: "0.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    signingConfigs {
        System.getenv("PEEKWALL_KEYSTORE")?.let { path ->
            create("release") {
                storeFile = file(path)
                storePassword = System.getenv("PEEKWALL_KEYSTORE_PASSWORD")
                keyAlias = "peekwall"
                keyPassword = storePassword
            }
        }
    }

    buildTypes {
        release {
            signingConfig = signingConfigs.findByName("release")
            isMinifyEnabled = true
            isShrinkResources = true
            // Real phones only; debug builds keep the emulator ABIs.
            ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    androidResources {
        generateLocaleConfig = true
    }

    packaging {
        // Compressed in the APK: people download it by hand from GitHub.
        jniLibs.useLegacyPackaging = true
        resources.excludes += setOf(
            "META-INF/DEPENDENCIES",
            "META-INF/LICENSE*",
            "META-INF/NOTICE*",
        )
    }
}

dependencies {
    // UI + lifecycle plumbing
    implementation("androidx.core:core-ktx:1.13.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")

    // Signaling transport (WebSocket) and coroutines
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")

    // QR pairing: ZXing embedded scanner activity (CameraX-free, no Play Services)
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")

    // WebRTC prebuilt (org.webrtc). Ships Java/Kotlin API + JNI libs for all ABIs.
    implementation("io.github.webrtc-sdk:android:137.7151.05")

    // Pure-JVM unit tests: no device, no emulator, no Android framework
    testImplementation("junit:junit:4.13.2")
    // Android's org.json is a stub on the JVM test classpath; use the real one there.
    testImplementation("org.json:json:20250517")
}
