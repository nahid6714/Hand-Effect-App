import java.net.URL

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// MediaPipe hand model: downloaded at build time from Google's official
// storage (pinned version), so the repo stays small and no binary is pushed.
val handModelDir = layout.buildDirectory.dir("generated/handmodel").get().asFile
val downloadHandModel by tasks.registering {
    val outFile = File(handModelDir, "hand_landmarker.task")
    outputs.file(outFile)
    doLast {
        if (!outFile.exists() || outFile.length() < 1_000_000L) {
            handModelDir.mkdirs()
            val url = URL(
                "https://storage.googleapis.com/mediapipe-models/hand_landmarker/" +
                    "hand_landmarker/float16/1/hand_landmarker.task"
            )
            url.openStream().use { input ->
                outFile.outputStream().use { output -> input.copyTo(output) }
            }
        }
        check(outFile.length() > 1_000_000L) { "hand_landmarker.task download failed" }
    }
}
val downloadFaceModel by tasks.registering {
    val outFile = File(handModelDir, "face_landmarker.task")
    outputs.file(outFile)
    doLast {
        if (!outFile.exists() || outFile.length() < 1_000_000L) {
            handModelDir.mkdirs()
            val url = URL(
                "https://storage.googleapis.com/mediapipe-models/face_landmarker/" +
                    "face_landmarker/float16/1/face_landmarker.task"
            )
            url.openStream().use { input ->
                outFile.outputStream().use { output -> input.copyTo(output) }
            }
        }
        check(outFile.length() > 1_000_000L) { "face_landmarker.task download failed" }
    }
}
tasks.named("preBuild") { dependsOn(downloadHandModel, downloadFaceModel) }

// Release signing comes from CI secrets (env vars). Without them the release
// build falls back to the debug key so local/CI builds still succeed.
val keystorePath: String? = System.getenv("KEYSTORE_PATH")
val hasReleaseKey = !keystorePath.isNullOrEmpty() && File(keystorePath).exists()

android {
    namespace = "com.nahid.handeffect"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.nahid.handeffect"
        minSdk = 28
        targetSdk = 35
        versionCode = 5
        versionName = "1.2.2"
    }

    if (hasReleaseKey) {
        signingConfigs {
            create("release") {
                storeFile = file(keystorePath!!)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
                storeType = "PKCS12"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = if (hasReleaseKey) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
        }
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    sourceSets {
        getByName("main") {
            assets.srcDir(handModelDir.absolutePath)
        }
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-ktx:1.9.2")

    val cameraX = "1.3.4"
    implementation("androidx.camera:camera-core:$cameraX")
    implementation("androidx.camera:camera-camera2:$cameraX")
    implementation("androidx.camera:camera-lifecycle:$cameraX")
    implementation("androidx.camera:camera-view:$cameraX")

    implementation("com.google.mediapipe:tasks-vision:0.10.14")

    // ARCore (Google Play Services for AR) for world-anchored AR drawing.
    // Pinned to a version that builds with compileSdk 35 / AGP 8.5.
    implementation("com.google.ar:core:1.45.0")
}
