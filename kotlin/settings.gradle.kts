pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
    resolutionStrategy {
        eachPlugin {
            // Resolves the Kotlin plugins from their Maven coordinates, so no plugin marker is needed.
            if (requested.id.id.startsWith("org.jetbrains.kotlin.") && requested.version != null) {
                useModule("org.jetbrains.kotlin:kotlin-gradle-plugin:${requested.version}")
            }
        }
    }
    plugins {
        // The Android library (android/) only. Building it needs the Android SDK (ANDROID_HOME or local.properties).
        id("com.android.library") version "8.7.3"
    }
}

rootProject.name = "safesky-network-kotlin"

// The Android library, app.safesky:safesky-network-android, on top of the core: the system's network callback
// as the platform signal and a UDP socket bound to the cellular network when the default route has no internet.
// It is part of the build only where the Android SDK is (ANDROID_HOME, ANDROID_SDK_ROOT or local.properties),
// so the core still builds and tests on a machine without it.
// The release and its CI pass -PrequireAndroid: there the Android library is never left out in silence.
val androidSdk = System.getenv("ANDROID_HOME") ?: System.getenv("ANDROID_SDK_ROOT")
if (androidSdk != null || file("local.properties").exists()) {
    include(":android")
} else if (providers.gradleProperty("requireAndroid").isPresent) {
    throw GradleException("safesky-network-android needs the Android SDK: set ANDROID_HOME (the build was asked for it with -PrequireAndroid)")
} else {
    logger.lifecycle("safesky-network-android skipped: no Android SDK (set ANDROID_HOME to build it)")
}
