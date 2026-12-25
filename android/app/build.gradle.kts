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
        versionName = System.getenv("NEARBOX_VERSION_NAME") ?: "0.2.0"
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
}
