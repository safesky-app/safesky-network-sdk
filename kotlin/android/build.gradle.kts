plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
    `maven-publish`
}

// One version for the core and the Android library: the root build.gradle.kts holds it.
group = rootProject.group
version = rootProject.version
description = "Android layer of the SafeSky Network API client: the system's network callback as the platform signal, " +
    "and a UDP socket bound to the cellular network when the default route has no internet."

repositories {
    google()
    mavenCentral()
}

android {
    namespace = "app.safesky.network.android"
    compileSdk = 35

    defaultConfig {
        // Network.bindSocket, Network.getNetworkHandle, NET_CAPABILITY_VALIDATED (API 23) and
        // registerDefaultNetworkCallback (API 24).
        minSdk = 24
        // The device check (src/androidTest, `gradle :android:connectedDebugAndroidTest` with a phone or an emulator).
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }

    kotlinOptions {
        jvmTarget = "1.8"
    }

    publishing {
        singleVariant("release") {
            withSourcesJar()
        }
    }

    testOptions {
        // The tests run on the JVM against fakes of the system's routes; no Android class is executed.
        unitTests.isReturnDefaultValues = true
        unitTests.all { it.useJUnitPlatform() }
    }
}

dependencies {
    // The core, app.safesky:safesky-network-kotlin, is the only dependency besides the Android framework.
    api(project(":"))
    testImplementation("org.junit.jupiter:junit-jupiter:5.10.1")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:1.10.1")
    // The device check only; nothing of this reaches the published library.
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
}

// Maven Central wants a javadoc jar beside every library: the README of the Android library and a page that points
// to the documentation, as in the root build.
val javadocPage = layout.buildDirectory.dir("javadoc-page")
val javadocJar by tasks.registering(Jar::class) {
    archiveClassifier.set("javadoc")
    val page = javadocPage
    val docs = "https://developers.safesky-network.com/docs/libraries/kotlin"
    inputs.property("docs", docs)
    doFirst {
        val dir = page.get().asFile
        dir.mkdirs()
        dir.resolve("index.html").writeText(
            "<!DOCTYPE html><html lang=\"en\"><head><meta charset=\"utf-8\"><title>SafeSky Network API for Android</title></head>" +
                "<body><h1>SafeSky Network API for Android</h1><p>The documentation of this library is the README of the Kotlin " +
                "library (its Android section), also published on the SafeSky Network Developer Portal: <a href=\"$docs\">$docs</a>.</p></body></html>\n"
        )
    }
    from(page)
    from("README.md")
}

publishing {
    // A local Maven repository for a preview zip (sdk/tools/preview-zips.sh): gradle publishAllPublicationsToPreviewRepository.
    repositories {
        maven {
            name = "preview"
            url = uri(rootProject.layout.buildDirectory.dir("safesky-maven"))
        }
        // The release folder, as in the root build: gradle publishAllPublicationsToBundleRepository -PbundleDir=<folder>
        maven {
            name = "bundle"
            url = uri(providers.gradleProperty("bundleDir").orElse(rootProject.layout.buildDirectory.dir("bundle").map { it.asFile.path }))
        }
    }
    publications {
        register<MavenPublication>("release") {
            groupId = "app.safesky"
            artifactId = "safesky-network-android"
            version = rootProject.version.toString()
            afterEvaluate { from(components["release"]) }
            artifact(javadocJar)
            pom {
                name.set("SafeSky Network API for Android")
                description.set(project.description)
                url.set("https://developers.safesky-network.com/docs/libraries/kotlin")
                licenses {
                    license {
                        name.set("Apache License, Version 2.0")
                        url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
                    }
                }
                organization {
                    name.set("SafeSky SRL")
                    url.set("https://www.safesky.app")
                }
                developers {
                    developer {
                        name.set("The SafeSky Team")
                        email.set("support@safesky.app")
                        organization.set("SafeSky SRL")
                        organizationUrl.set("https://www.safesky.app")
                    }
                }
                scm {
                    url.set("https://github.com/safesky-app/safesky-network-sdk/tree/main/kotlin/android")
                    connection.set("scm:git:https://github.com/safesky-app/safesky-network-sdk.git")
                    developerConnection.set("scm:git:ssh://git@github.com/safesky-app/safesky-network-sdk.git")
                }
            }
        }
    }
}
