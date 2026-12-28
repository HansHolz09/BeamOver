import com.android.build.api.dsl.ManagedVirtualDevice

// Generates the performance profiles of :androidApp and measures it: docs/TECHNICAL.md.
plugins {
    alias(libs.plugins.android.test)
    alias(libs.plugins.baselineprofile)
}

android {
    namespace = "dev.hansholz.beamover.baselineprofile"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    defaultConfig {
        minSdk = 29
        targetSdk = 37
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // Emulators are good enough to compare two builds with each other.
        testInstrumentationRunnerArguments["androidx.benchmark.suppressErrors"] = "EMULATOR"
    }
    targetProjectPath = ":androidApp"
    // An emulator of its own: on a connected phone this would replace the installed BeamOver and delete its data.
    @Suppress("UnstableApiUsage") // pageAlignment; left out, every build prints a warning
    testOptions.managedDevices.allDevices.create<ManagedVirtualDevice>("profilePhone") {
        device = "Pixel 9"
        sdkVersion = 37
        systemImageSource = "google_apis_playstore"
        pageAlignment = ManagedVirtualDevice.PageAlignment.FORCE_4KB_PAGES
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

baselineProfile {
    managedDevices += "profilePhone"
    useConnectedDevices = false
    skipBenchmarksOnEmulator = false
}

dependencies {
    implementation(libs.benchmark.macro.junit4)
    implementation(libs.test.ext.junit)
    implementation(libs.uiautomator)
}
