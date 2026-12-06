// The Android Gradle plugin of the android module is on the classpath of the root build, where the Kotlin plugin is, because the Kotlin plugin
// has to see its classes. It is added only with -Pandroid, so the build of the JVM library resolves nothing from the Google repository
buildscript {
    repositories {
        google()
        mavenCentral()
    }
    dependencies {
        if (project.hasProperty("android")) {
            classpath("com.android.tools.build:gradle:8.13.0")
        }
    }
}

plugins {
    kotlin("jvm") version "2.1.20"
    `java-library`
    `maven-publish`
    `signing`
    jacoco
}

group = "org.libmonero"
version = "0.1.0-SNAPSHOT"

repositories {
    mavenCentral()
}

val jacocoCli by configurations.creating

dependencies {
    api("com.fasterxml.jackson.core:jackson-databind:2.17.2")
    implementation("net.java.dev.jna:jna:5.15.0")

    // the post-quantum half of the hybrid envelope: ML-KEM-768 of FIPS 203. the classical half is the
    // X25519 of the jdk itself, which needs no library here
    implementation("org.bouncycastle:bcprov-jdk18on:1.80")

    testImplementation(kotlin("test"))

    // runs the tests from the files of unitTests, without Gradle. It is the version of the launcher that kotlin-test brings
    testRuntimeOnly("org.junit.platform:junit-platform-console:1.10.1")

    // makes the report of the coverage from what the agent of JaCoCo wrote, for the tests that run from the files of unitTests. The jar with the
    // classifier nodeps has its libraries inside
    jacocoCli("org.jacoco:org.jacoco.cli:${jacoco.toolVersion}:nodeps") { isTransitive = false }
}

kotlin {
    jvmToolchain(21)
}

// the differential proof of the two ML-KEM implementations needs the jdk's own one, which java 24
// brought: the task runs the tagged tests of the same sources on the toolchain of 24, where they
// live, while the suite of the library keeps the floor of 21 that the library builds for
val interopTest by tasks.registering(Test::class) {
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform {
        includeTags("interop")
    }
    javaLauncher.set(javaToolchains.launcherFor {
        languageVersion.set(JavaLanguageVersion.of((findProperty("interopJavaVersion") as String?)?.toInt() ?: 24))
    })
}

// publishToMavenLocal puts the library in the local repository of Maven, which a Gradle project reads with mavenLocal().
// With the Central credentials and the signing key in the environment, publish publishes to Maven Central instead: see PUBLISHING.md
publishing {
    repositories {
        maven {
            name = "CentralBundle"
            url = uri(layout.buildDirectory.dir("central-bundle"))
        }
    }
    publications {
        create<MavenPublication>("maven") {
            from(components["java"])
            pom {
                name.set("monero-kotlin")
                description.set("Kotlin bindings for monero, over the C ABI of monero-c")
                url.set("https://github.com/libmonero/monero-kotlin")
                licenses {
                    license {
                        name.set("The MIT License")
                        url.set("https://opensource.org/license/mit")
                    }
                }
                developers {
                    developer {
                        id.set("everoddandeven")
                        name.set("everoddandeven")
                    }
                    developer {
                        id.set("mycomputercrashsalot")
                        name.set("mycomputercrashsalot")
                    }
                }
                scm {
                    connection.set("scm:git:https://github.com/libmonero/monero-kotlin.git")
                    developerConnection.set("scm:git:https://github.com/libmonero/monero-kotlin.git")
                    url.set("https://github.com/libmonero/monero-kotlin")
                }
            }
        }
    }
}

// The artifacts of Maven Central are signed. The key comes from the environment, never from the repository:
// SIGNING_KEY is the ASCII-armored private key, SIGNING_PASSWORD the passphrase of that key
signing {
    val signingKey: String? by project
    val signingPassword: String? by project
    if (signingKey != null) {
        useInMemoryPgpKeys(signingKey, signingPassword)
        sign(publishing.publications["maven"])
    }
}

// The Central Portal takes a zip of a maven repository layout: the CentralBundle repository below
// collects the signed artifacts of the maven publication into build/central-bundle, and the
// centralBundle task zips them into the bundle that the portal's upload API takes
tasks.register<Zip>("centralBundle") {
    description = "Builds the bundle that the Central Portal uploads: the signed publication as a zip"
    group = "publishing"
    dependsOn("publishMavenPublicationToCentralBundleRepository")
    archiveFileName.set("central-bundle.zip")
    destinationDirectory.set(layout.buildDirectory)
    from(layout.buildDirectory.dir("central-bundle"))
}

// What the tests ran and how it ended, on the console as they go: TestLogExtension logs each one, and these show their results and what they print
tasks.withType<Test>().configureEach {
    testLogging {
        events("passed", "skipped", "failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        showStandardStreams = true
    }
}

// The tests that need a node are tagged integration: they are not run by test, but by integrationTest, which needs the node of
// integration-tests.yml
tasks.test {
    useJUnitPlatform {
        excludeTags("integration")
    }
    maxParallelForks = 1
    maxHeapSize = "512m"
}

val integrationTest by tasks.registering(Test::class) {
    description = "Runs the integration tests, which need monero-c and a regtest node"
    group = "verification"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform {
        includeTags("integration")
    }
    maxParallelForks = 1
    maxHeapSize = "512m"
    shouldRunAfter(tasks.test)
}

// The tests, and the files they need to run without building anything: the classes, the resources and the libraries, as unit-tests.yml of
// GitHub runs them on every platform. The classes stay as directories, since the tests look for the classes of the model there. The agent
// of JaCoCo and its command line are there too, for integration-tests.yml to run the tests with them and make the report of the coverage
val unitTests by tasks.registering(Sync::class) {
    dependsOn(tasks.testClasses)
    into(layout.buildDirectory.dir("unit-tests"))
    from(sourceSets.main.get().output.classesDirs) { into("classes/main") }
    from(sourceSets.test.get().output.classesDirs) { into("classes/test") }
    from(layout.buildDirectory.dir("resources/main")) { into("resources/main") }
    from(layout.buildDirectory.dir("resources/test")) { into("resources/test") }
    from(configurations.testRuntimeClasspath.map { classpath -> classpath.filter { it.isFile } }) { into("lib") }
    // the agent is a jar inside the jar of the dependency
    from(provider { zipTree(configurations["jacocoAgent"].singleFile) }) {
        include("jacocoagent.jar")
        into("jacoco")
    }
    from(jacocoCli) {
        into("jacoco")
        rename { "jacococli.jar" }
    }
}

// The coverage of the library, which the tests make: ./gradlew test jacocoTestReport. The XML is the one that Codacy reads
tasks.jacocoTestReport {
    dependsOn(tasks.test)
    reports {
        xml.required = true
        html.required = true
    }
}
