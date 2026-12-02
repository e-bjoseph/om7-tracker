import java.io.File
import java.net.URI

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.lochan.omtracker"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.lochan.omtracker"
        minSdk = 29
        targetSdk = 35
        versionCode = 36
        versionName = "0.10.0"
        ndk { abiFilters += listOf("arm64-v8a") }
        externalNativeBuild { cmake { arguments += listOf("-DANDROID_STL=c++_shared") } }
    }

    // Mirage (Cactus engine): a small JNI library around the prebuilt libcactus.a (see app/src/main/cpp).
    ndkVersion = "28.2.13676358"
    // Building without the NDK: drop a prebuilt libmirage_jni.so (e.g. from a release APK) into src/main/jniLibs/arm64-v8a.
    if (!file("src/main/jniLibs/arm64-v8a/libmirage_jni.so").exists()) {
        externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt") } }
    }

    // A fixed debug key, so every GitHub build can install over the previous one.
    signingConfigs {
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
        // LiteRT 2.3 ships Kotlin 2.4 metadata; its API is plain enough for this compiler to use as is.
        freeCompilerArgs += "-Xskip-metadata-version-check"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    androidResources { noCompress.addAll(listOf("tflite", "task", "onnx", "cact")) }

    packaging {
        jniLibs {
            useLegacyPackaging = true
            pickFirsts += "**/libc++_shared.so"
        }
    }

    testOptions { unitTests.isReturnDefaultValues = true }
}

dependencies {
    val camerax = "1.4.1"
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")

    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")

    implementation("androidx.camera:camera-core:$camerax")
    implementation("androidx.camera:camera-camera2:$camerax")
    implementation("androidx.camera:camera-lifecycle:$camerax")
    implementation("androidx.camera:camera-video:$camerax")
    implementation("androidx.camera:camera-view:$camerax")
    implementation("androidx.camera:camera-extensions:$camerax")

    implementation("com.google.mediapipe:tasks-vision:0.10.14")
    implementation("com.google.ai.edge.litert:litert:2.3.0")
    implementation("com.google.ai.edge.litert:litert-gpu:2.3.0")
    implementation("io.getstream:stream-webrtc-android:1.3.9")
    implementation("com.google.zxing:core:3.5.3")
    implementation("org.opencv:opencv:4.10.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    testImplementation("junit:junit:4.13.2")
}

// MediaPipe models are downloaded at build time (Google's storage isn't mirrored in the repo).
// The NanoTrack models are small and live in the repo already.
val mediapipeModels = mapOf(
    "efficientdet_lite0.tflite" to
        "https://storage.googleapis.com/mediapipe-models/object_detector/efficientdet_lite0/int8/latest/efficientdet_lite0.tflite",
    "blaze_face_short_range.tflite" to
        "https://storage.googleapis.com/mediapipe-models/face_detector/blaze_face_short_range/float16/latest/blaze_face_short_range.tflite",
    "gesture_recognizer.task" to
        "https://storage.googleapis.com/mediapipe-models/gesture_recognizer/gesture_recognizer/float16/latest/gesture_recognizer.task",
)

// Extras: the app works without them (each feature switches itself off), so a failed download only warns.
val optionalModels = mapOf(
    "mobilenet_v3_small.tflite" to
        "https://storage.googleapis.com/mediapipe-models/image_embedder/mobilenet_v3_small/float32/latest/mobilenet_v3_small.tflite",
    "pose_landmarker_lite.task" to
        "https://storage.googleapis.com/mediapipe-models/pose_landmarker/pose_landmarker_lite/float16/latest/pose_landmarker_lite.task",
)

val downloadModels = tasks.register("downloadModels") {
    val dir = file("src/main/assets/models")
    doLast {
        dir.mkdirs()
        val ci = System.getenv("CI") == "true"
        (mediapipeModels.map { Triple(it.key, it.value, true) } + optionalModels.map { Triple(it.key, it.value, false) }).forEach { (name, url, required) ->
            val target = File(dir, name)
            if (target.exists() && target.length() > 0) return@forEach
            try {
                logger.lifecycle("Downloading model $name")
                URI(url).toURL().openStream().use { input -> target.outputStream().use { input.copyTo(it) } }
                logger.lifecycle("Downloaded model $name (${target.length() / 1024} KB)")
            } catch (e: Exception) {
                target.delete()
                if (ci && required) throw GradleException("Could not download $name from $url", e)
                logger.warn("MODEL MISSING: could not download $name ($e). That feature stays off.")
            }
        }
    }
}

tasks.named("preBuild") { dependsOn(downloadModels) }
