import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

// Release signing (docs/ANDROID_AGENT.md, "Signing and releases"): CI decodes the key from the
// repository's secrets into a file and passes its path and passwords in these variables. Without
// them the release APK is unsigned (pull requests build and test it all the same).
val keystore = System.getenv("BENCHLINK_KEYSTORE")?.takeIf { it.isNotEmpty() }

android {
    namespace = "io.github.angeeinstein.benchlink"
    compileSdk = 35

    defaultConfig {
        applicationId = "io.github.angeeinstein.benchlink"
        minSdk = 21
        targetSdk = 35
        versionCode = (System.getenv("BENCHLINK_VERSION_CODE") ?: "1").toInt()
        versionName = System.getenv("BENCHLINK_VERSION_NAME") ?: "0.1.0-dev"
    }

    signingConfigs {
        if (keystore != null) {
            create("release") {
                storeFile = file(keystore)
                storePassword = System.getenv("BENCHLINK_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("BENCHLINK_KEY_ALIAS") ?: "benchlink"
                keyPassword = System.getenv("BENCHLINK_KEY_PASSWORD") ?: System.getenv("BENCHLINK_KEYSTORE_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false // small app; keeps stack traces in the log readable
            if (keystore != null) signingConfig = signingConfigs.getByName("release")
        }
    }

    buildFeatures { buildConfig = true }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true // java.time and friends on Android 7 (the MHO900)
    }
    kotlin {
        compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
    }
    packaging {
        resources.excludes += setOf("META-INF/*.kotlin_module", "META-INF/versions/**", "META-INF/LICENSE*", "META-INF/NOTICE*")
    }
    lint {
        abortOnError = true
        checkDependencies = true
        checkReleaseBuilds = true
        disable += setOf("GradleDependency", "NewerVersionAvailable", "AndroidGradlePluginVersion", "OldTargetApi", "SetTextI18n") // English only
        // android.media.ExifInterface only reads the orientation of the app's own test picture
        disable += "ExifInterface"
    }
}

dependencies {
    implementation(project(":core"))
    // Dispatchers.Main (the app screen's coroutines): without it the first launch on it crashes the app
    implementation(libs.coroutines.android)
    coreLibraryDesugaring(libs.desugar)
}
