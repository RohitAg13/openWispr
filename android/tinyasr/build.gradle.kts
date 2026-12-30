plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

// On-device STT via tinyasr (Apache-2.0, github.com/dkaraush/tinyasr).
//
// Unlike :lib (whisper.cpp) and :llm (llama.cpp), there is no externalNativeBuild here.
// tinyasr is Rust, so the .so is produced by ./build-native.sh (cargo + NDK clang) and
// picked up from src/main/jniLibs. Gradle cannot drive cargo without adding a plugin, and
// the native surface is four functions that change only when the pinned rev changes — so
// the build step is explicit and documented in README.md rather than wired into every
// assemble. CI calls build-native.sh before the Gradle build.
android {
    namespace = "com.tinyasr"
    compileSdk = 36

    defaultConfig {
        minSdk = 24
        // Instrumented tests here exercise the JNI boundary on real hardware. They live in
        // this module rather than :app on purpose: connectedAndroidTest uninstalls the
        // package under test, which for :app would wipe real dictation history.
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk {
            // Matches the app's abiFilters; the .so is built for arm64 only.
            abiFilters += "arm64-v8a"
        }
    }

    ndkVersion = "29.0.13113456"

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
}
