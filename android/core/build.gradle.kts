plugins {
    kotlin("jvm") version "2.1.0"
    application
}

group = "app.nearbox"
version = "0.5.0"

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

// The room page is shared with the Windows app: protocol/room/index.html.
val roomPage = tasks.register<Copy>("roomPage") {
    from(rootDir.resolve("../../protocol/room/index.html"))
    into(layout.buildDirectory.dir("generated/room/app/nearbox/core"))
    rename { "room.html" }
}
sourceSets.main { resources.srcDir(layout.buildDirectory.dir("generated/room")) }
tasks.processResources { dependsOn(roomPage) }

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
