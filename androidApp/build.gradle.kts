import com.android.build.api.variant.BuildConfigField

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.baselineprofile)
}

android {
    namespace = "dev.hansholz.beamover"
    // The Compose libraries need 37.1 or newer.
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    defaultConfig {
        applicationId = "dev.hansholz.beamover"
        minSdk = 29
        targetSdk = 37
        versionCode = 1
        versionName = "1.0"
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles("proguard-rules.pro")
            // Its only rule keeps the whole HTML parser; proguard-rules.pro has a narrower one.
            optimization { keepRules { ignoreFrom("com.mohamedrejeb.richeditor:richeditor-compose-android") } }
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    @Suppress("UnstableApiUsage") // localeFilters
    androidResources {
        // Strips the other translations of the libraries. Keep in sync with res/xml/locales_config.xml.
        localeFilters += listOf(
            "en", "de", "fr", "es", "it", "nl", "pt-rBR", "pl", "tr", "ru", "uk", "ja", "ko", "b+zh+Hans", "b+zh+Hant",
        )
    }
    // Compressed: stored, each of the four copies of a 10 KB library needs its own 16 KB page.
    packaging { jniLibs.useLegacyPackaging = true }
    // Only Google Play can read it.
    dependenciesInfo { includeInApk = false }
    // android.util.Log does nothing in the JVM tests.
    testOptions { unitTests.isReturnDefaultValues = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

/** The settings show the notices of the repository. */
abstract class CopyNotices : DefaultTask() {
    @get:InputFile @get:PathSensitive(PathSensitivity.NONE) abstract val notices: RegularFileProperty
    @get:OutputDirectory abstract val assets: DirectoryProperty

    @TaskAction fun copy() {
        notices.get().asFile.let { it.copyTo(assets.file(it.name).get().asFile, overwrite = true) }
    }
}

val copyNotices by tasks.registering(CopyNotices::class) {
    notices = rootProject.layout.projectDirectory.file("THIRD_PARTY_NOTICES.md")
}
androidComponents.onVariants { it.sources.assets?.addGeneratedSourceDirectory(copyNotices, CopyNotices::assets) }

// Nothing reads these at run time, but Android Studio's inspectors need some of them in debug builds.
androidComponents.onVariants(androidComponents.selector().withBuildType("release")) { variant ->
    variant.packaging.resources.excludes.addAll("META-INF/**/LICENSE.txt", "META-INF/*.version", "**/*.kotlin_builtins", "DebugProbesKt.bin")
}

// Also on in the builds that generate and measure the profiles (nonMinifiedRelease, benchmarkRelease).
androidComponents.onVariants { variant ->
    val hooks = (variant.buildType != "release").toString()
    variant.buildConfigFields?.put("TEST_HOOKS", BuildConfigField("boolean", hooks, null))
}

// The profile is checked in, so a normal build needs no device. To regenerate it: docs/TECHNICAL.md.
baselineProfile {
    saveInSrc = true
    automaticGenerationDuringBuild = false
}

dependencies {
    baselineProfile(project(":baselineprofile"))
    // Installs the profile where no store does it.
    implementation(libs.profileinstaller)
    implementation(project(":shared"))
    implementation(libs.coroutines.android)
    implementation(platform(libs.compose.bom))
    implementation(libs.material3)
    implementation(libs.activity.compose)
    implementation(libs.lifecycle.viewmodel.compose)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.richeditor) {
        // Replaced by the small KsoupEntities of this module.
        listOf("ksoup-entities", "ksoup-entities-jvm").forEach { exclude("com.mohamedrejeb.ksoup", it) }
    }
    testImplementation(libs.kotlin.test.junit)
}
