plugins {
    kotlin("jvm") version "2.1.0"
    application
}

group = "app.nearbox"
version = "0.3.0"

repositories { mavenCentral() }

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

dependencies {
    testImplementation(kotlin("test"))
}

application {
    mainClass.set("app.nearbox.core.cli.MainKt")
    applicationName = "nearbox-jvm"
}

tasks.test {
    useJUnitPlatform()
    systemProperty("nearbox.vectors", rootDir.resolve("../../protocol/test-vectors").absolutePath)
    maxHeapSize = "512m"
    testLogging { events("passed", "failed", "skipped"); showStandardStreams = false; exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}
