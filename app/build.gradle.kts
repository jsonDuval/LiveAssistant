plugins {
    id("com.android.application")
}

android {
    namespace = "com.liveassistant.app"
    compileSdk = 36
    ndkVersion = "26.3.11579264"

    defaultConfig {
        applicationId = "com.liveassistant.app"
        minSdk = 31
        targetSdk = 34
        versionCode = 1
        versionName = "0.2"

        // chi giu native lib arm64 (sherpa-onnx + litertlm co san .so nhieu ABI) — APK nho hon
        ndk {
            abiFilters += "arm64-v8a"
        }
        externalNativeBuild {
            cmake {
                cppFlags += "-std=c++17"
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        freeCompilerArgs.addAll("-Xskip-metadata-version-check")
    }
}

tasks.withType<JavaCompile> {
    options.encoding = "UTF-8"
}

// CameraX nhu Gemini Live: PreviewView tu xu ly aspect/scale, ImageAnalysis lay frame cho vision
dependencies {
    val camerax = "1.3.4"
    implementation("androidx.camera:camera-core:$camerax")
    implementation("androidx.camera:camera-camera2:$camerax")
    implementation("androidx.camera:camera-lifecycle:$camerax")
    implementation("androidx.camera:camera-view:$camerax")
    // LiteRT-LM — dung bo cua Google AI Edge Gallery de chay Gemma .litertlm
    implementation("com.google.ai.edge.litertlm:litertlm-android:0.21.0")
    // sherpa-onnx: ASR streaming on-device mien phi (thay SpeechRecognizer cho nhanh)
    implementation(files("libs/sherpa-onnx-2.0.4.aar"))
}
