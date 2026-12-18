plugins { id("com.android.application") }

android {
    namespace = "inc.fun.joyride"
    compileSdk = 37
    // F-Droid requires the APK signature block to omit Play dependency metadata.
    dependenciesInfo { includeInApk = false }
    defaultConfig {
        applicationId = "inc.fun.joyride"
        minSdk = 33
        targetSdk = 37
        versionCode = 31
        versionName = "0.1.22"
        ndk { abiFilters += "arm64-v8a" }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    sourceSets.named("main") {
        java.directories.add("../kernel/service/src")
        kotlin.directories.add("../kernel/service/src")
        assets.directories.add("../kernel/runtime")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    val releaseStore = providers.environmentVariable("SKYDROID_STORE").orNull
    if (releaseStore != null) {
        signingConfigs.create("prototype") {
            storeFile = file(releaseStore)
            storePassword = providers.environmentVariable("SKYDROID_PASSWORD").get()
            keyAlias = "skydroid"
            keyPassword = storePassword
        }
    }
    // Phase 5: Rusty's own release identity. The keystore lives outside
    // the repo (~/workspace/joyride-signing/); CI injects it via secrets
    // as RUSTY_KEYSTORE_PATH et al. Absent the env vars there is no
    // "rusty" config and the release build type keeps its prior signing.
    val rustyStorePath = System.getenv("RUSTY_KEYSTORE_PATH")
    if (rustyStorePath != null) {
        signingConfigs.create("rusty") {
            storeFile = file(rustyStorePath)
            storePassword = System.getenv("RUSTY_KEYSTORE_PASSWORD")
            keyAlias = System.getenv("RUSTY_KEY_ALIAS") ?: "rusty"
            keyPassword = System.getenv("RUSTY_KEY_PASSWORD")
        }
    }
    // Fixed project debug key (signing/debug.keystore, committed on purpose:
    // it is the standard androiddebugkey credential). CI runners each mint
    // their own ephemeral ~/.android/debug.keystore, which made every CI
    // build uninstallable over the previous one; pinning one keystore here
    // keeps the debug signature stable across CI and local builds so
    // updates install in place.
    signingConfigs.create("debugFixed") {
        storeFile = rootProject.file("signing/debug.keystore")
        storePassword = "android"
        keyAlias = "androiddebugkey"
        keyPassword = "android"
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (releaseStore != null) signingConfig = signingConfigs.getByName("prototype")
            // Rusty's own release identity wins when CI provides it.
            if (System.getenv("RUSTY_KEYSTORE_PATH") != null) {
                signingConfig = signingConfigs.getByName("rusty")
            }
        }
        debug {
            applicationIdSuffix = ".debug"
            signingConfig = signingConfigs.getByName("debugFixed")
        }
    }
}

dependencies {
    implementation("androidx.activity:activity:1.13.0")
    implementation("androidx.browser:browser:1.10.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    // Phase 5 removed the cloud stack wholesale (peer, signaling, video,
    // QuickJS kernel): the quickjs and webrtc dependencies went with it.
    // Phase 2 on-device planner: llama.cpp behind a Kotlin API, core engine
    // module ONLY (Apache-2.0). The llamabro-server module (HTTP over Wi-Fi)
    // is deliberately excluded — the brain is phone-only and the planner
    // boundary stays in-process method calls, never sockets.
    implementation("io.github.whyisitworking:llamabro:2.4.0-alpha")
    // fix4 (GPU evaluation): the OpenCL backend artifact — the core
    // module above ships CPU native libraries only; this sibling
    // artifact (same version) registers the ggml-opencl backend via
    // manifest meta-data. It is used ONLY when the user turns on the
    // GPU acceleration planner setting (DevicePolicy.Auto); with the
    // setting off the planner pins DevicePolicy.Only(Cpu) and this
    // backend is never selected. The hexagon artifact is deliberately
    // NOT included: the Pixel's Tensor SoC has no Hexagon NPU, so it
    // could never load there.
    implementation("io.github.whyisitworking:llamabro-opencl:2.4.0-alpha")
    // Phase 4 voice: sherpa-onnx ships no Maven artifact; the official
    // release AAR is fetched in CI, pinned by SHA-256 (see the build
    // workflow), and placed in libs/. It is never committed.
    implementation(files("libs/sherpa-onnx-2.0.4.aar"))
    // Voice model archives arrive as .tar.bz2; commons-compress reads them.
    implementation("org.apache.commons:commons-compress:1.27.1")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")
}
