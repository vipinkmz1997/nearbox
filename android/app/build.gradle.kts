import java.net.URI
import java.security.MessageDigest

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "app.nearbox"
    compileSdk = 35

    defaultConfig {
        applicationId = "app.nearbox"
        minSdk = 29
        targetSdk = 35
        versionCode = (System.getenv("NEARBOX_VERSION_CODE") ?: "1").toInt()
        versionName = System.getenv("NEARBOX_VERSION_NAME") ?: "0.5.2"
        // MediaPipe's hand tracker is large per processor type; 32-bit Intel phones practically don't exist,
        // and x86_64 stays only so the emulator tests run (MediaPipe has no x86_64 build: gestures are off there).
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64") }
        // Shown in Settings next to the version.
        buildConfigField("long", "BUILD_TIME", "${System.currentTimeMillis()}L")
    }

    signingConfigs {
        create("release") {
            // CI provides a keystore through environment variables (see .github/workflows/build.yml).
            val ks = System.getenv("NEARBOX_KEYSTORE")
            if (ks != null && file(ks).exists()) {
                storeFile = file(ks)
                storePassword = System.getenv("NEARBOX_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("NEARBOX_KEY_ALIAS") ?: "nearbox"
                keyPassword = System.getenv("NEARBOX_KEY_PASSWORD") ?: System.getenv("NEARBOX_KEYSTORE_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            val rel = signingConfigs.getByName("release")
            signingConfig = if (rel.storeFile != null) rel else signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true; buildConfig = true }
    // MediaPipe reads its hand model straight from the APK, which needs it stored uncompressed.
    androidResources { noCompress += listOf("task") }
    sourceSets["main"].assets.srcDir(layout.buildDirectory.dir("generated/handModel"))
    packaging { resources { excludes += setOf("/META-INF/{AL2.0,LGPL2.1}", "/META-INF/versions/9/OSGI-INF/MANIFEST.MF") } }
    dependenciesInfo { includeInApk = false; includeInBundle = false }
}

dependencies {
    implementation("app.nearbox:core")

    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    // QR scanning: CameraX for the preview, ZXing core (pure Java) to decode and draw codes.
    implementation("androidx.camera:camera-camera2:1.4.1")
    implementation("androidx.camera:camera-lifecycle:1.4.1")
    implementation("androidx.camera:camera-view:1.4.1")
    implementation("com.google.zxing:core:3.5.3")

    // Gesture sharing: on-device hand tracking (no internet at run time).
    implementation("com.google.mediapipe:tasks-vision:0.10.20")
}

// MediaPipe's hand model (Apache 2.0), fetched once at build time and checked, not kept in the repo.
val handModel = tasks.register("handModel") {
    val out = layout.buildDirectory.file("generated/handModel/hand_landmarker.task")
    outputs.file(out)
    doLast {
        val f = out.get().asFile
        val want = "fbc2a30080c3c557093b5ddfc334698132eb341044ccee322ccf8bcf3607cde1"
        fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
        if (f.isFile && sha(f.readBytes()) == want) return@doLast
        f.parentFile.mkdirs()
        val url = "https://storage.googleapis.com/mediapipe-models/hand_landmarker/hand_landmarker/float16/1/hand_landmarker.task"
        val bytes = URI(url).toURL().openStream().use { input -> input.readBytes() }
        check(sha(bytes) == want) { "hand model download doesn't match its checksum" }
        f.writeBytes(bytes)
    }
}
tasks.named("preBuild") { dependsOn(handModel) }
