// benchlink Android agent (docs/ANDROID_AGENT.md): :core is plain Kotlin/JVM (protocol, link, SCPI,
// config, profiles; tested on a PC), :app is the Android app around it.
// Google's mirror of Maven Central first (Maven Central itself rate-limits busy networks), then
// Maven Central.
val centralMirror = "https://maven-central.storage-download.googleapis.com/maven2/"

pluginManagement {
    repositories {
        google()
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        maven(centralMirror)
        mavenCentral()
    }
}

rootProject.name = "benchlink-android"
include(":core")
// The app needs the Android SDK (CI has it). Without one, :core still builds and tests.
if (System.getenv("ANDROID_HOME") != null || System.getenv("ANDROID_SDK_ROOT") != null || file("local.properties").exists()) {
    include(":app")
}
