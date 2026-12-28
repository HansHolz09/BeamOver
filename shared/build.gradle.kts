import org.jetbrains.kotlin.gradle.plugin.mpp.NativeBuildType

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.android.kmp)
}

kotlin {
    // `Compression` is an expect/actual object (java.util.zip on JVM and Android, zlib on Apple platforms).
    compilerOptions { freeCompilerArgs.add("-Xexpect-actual-classes") }
    android {
        namespace = "dev.hansholz.beamover.core"
        compileSdk = 37
        minSdk = 29
        withHostTest {}
    }
    jvm() // host-only target for fast unit tests
    // The iOS app and the macOS app link the same static BeamOverCore framework; the code that only Swift
    // needs (NSData bridges, zlib) lives in appleMain, which the default hierarchy shares between them.
    listOf(iosArm64(), iosSimulatorArm64(), macosArm64(), macosX64()).forEach { target ->
        target.binaries.framework {
            baseName = "BeamOverCore"
            isStatic = true
            // Release frameworks for size: a fifth less code. What runs in Kotlin gets a tenth to a third
            // slower, but that is a few ms once per message; file bytes stay in Swift (docs, "App size").
            if (buildType == NativeBuildType.RELEASE) binaryOption("smallBinary", "true")
        }
    }
    // Explicit, because the dependsOn below switches the automatic template (appleMain …) off.
    applyDefaultHierarchyTemplate()
    sourceSets {
        all { languageSettings.optIn("kotlin.experimental.ExperimentalObjCRefinement") }
        commonMain.dependencies { api(libs.serialization.json) }
        commonTest.dependencies { implementation(kotlin("test")) }
        // What the JVM and Android have in common: java.util.zip, JCA.
        val jvmSharedMain by creating { dependsOn(commonMain.get()) }
        val jvmSharedTest by creating { dependsOn(commonTest.get()) }
        jvmMain { dependsOn(jvmSharedMain) }
        androidMain { dependsOn(jvmSharedMain) }
        jvmTest { dependsOn(jvmSharedTest) }
        getByName("androidHostTest") { dependsOn(jvmSharedTest) }
    }
}
