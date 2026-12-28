pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement {
    // Still @Incubating in Gradle, but the standard way to declare the repositories of all projects.
    @Suppress("UnstableApiUsage")
    repositories { google(); mavenCentral() }
}
rootProject.name = "BeamOver"
include(":shared", ":androidApp", ":baselineprofile")
