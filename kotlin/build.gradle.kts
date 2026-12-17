import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm") version "1.9.24"
    `java-library`
    `maven-publish`
    // Loaded here, next to the Kotlin plugin, so the Android library (android/) can apply both; applied there only.
    id("com.android.library") apply false
}

group = "app.safesky"
version = "0.3.0"
description = "Client for the SafeSky Network API: your app or device publishes its position to the SafeSky Network and shows the traffic around it."

repositories {
    mavenCentral()
}

dependencies {
    // The Kotlin standard library is the only runtime dependency.
    implementation(kotlin("stdlib", "1.9.24"))
    testImplementation("org.junit.jupiter:junit-jupiter:5.10.1")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:1.10.1")
}

java {
    sourceCompatibility = JavaVersion.VERSION_1_8
    targetCompatibility = JavaVersion.VERSION_1_8
    withSourcesJar()
}

kotlin {
    compilerOptions {
        // Java 8 bytecode, compiled against the Java 8 API only, so the library also runs on Android.
        jvmTarget.set(JvmTarget.JVM_1_8)
        freeCompilerArgs.add("-Xjdk-release=1.8")
    }
}

// The example programs: a separate source set that uses the library, run with Gradle tasks.
val examples: SourceSet by sourceSets.creating {
    kotlin.srcDir("examples")
    compileClasspath += sourceSets.main.get().output + configurations.runtimeClasspath.get()
    runtimeClasspath += output + compileClasspath
}

tasks.register<JavaExec>("demoCircuit") {
    group = "examples"
    description = "Flies a demo circuit against the sandbox. Arguments with --args=\"...\"."
    classpath = examples.runtimeClasspath
    mainClass.set("app.safesky.network.examples.democircuit.DemoCircuitKt")
    standardInput = System.`in`
}

tasks.register<JavaExec>("liveCheck") {
    group = "examples"
    description = "Checks the library against the sandbox. The key with --args=\"ssn_test_...\" or SAFESKY_NETWORK_KEY."
    classpath = examples.runtimeClasspath
    mainClass.set("app.safesky.network.examples.livecheck.LiveCheckKt")
}

tasks.test {
    useJUnitPlatform()
    systemProperty("safesky.vectors", file("../test-vectors/network-api-vectors.json").absolutePath)
    testLogging {
        events("passed", "skipped", "failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

tasks.jar {
    manifest {
        attributes("Implementation-Title" to "safesky-network-kotlin", "Implementation-Version" to project.version)
    }
    from(listOf("LICENSE", "NOTICE")) { into("META-INF") }
}

// Maven Central wants a javadoc jar beside every library. The documentation of this library is its README and
// the SafeSky Network Developer Portal, so the jar carries the README and a page that points there.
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
            "<!DOCTYPE html><html lang=\"en\"><head><meta charset=\"utf-8\"><title>SafeSky Network API for Kotlin</title></head>" +
                "<body><h1>SafeSky Network API for Kotlin</h1><p>The documentation of this library is its README, also published " +
                "on the SafeSky Network Developer Portal: <a href=\"$docs\">$docs</a>.</p></body></html>\n"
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
        // The release: a folder in the Maven repository layout (-PbundleDir=...), signed and sent to Maven Central
        // by tools/publish-maven-central.sh. gradle publishAllPublicationsToBundleRepository -PbundleDir=<folder>
        maven {
            name = "bundle"
            url = uri(providers.gradleProperty("bundleDir").orElse(rootProject.layout.buildDirectory.dir("bundle").map { it.asFile.path }))
        }
    }
    publications {
        create<MavenPublication>("maven") {
            artifactId = "safesky-network-kotlin"
            from(components["java"])
            artifact(javadocJar)
            pom {
                name.set("SafeSky Network API for Kotlin")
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
                    url.set("https://github.com/safesky-app/safesky-network-sdk/tree/main/kotlin")
                    connection.set("scm:git:https://github.com/safesky-app/safesky-network-sdk.git")
                    developerConnection.set("scm:git:ssh://git@github.com/safesky-app/safesky-network-sdk.git")
                }
            }
        }
    }
}
