import java.util.Properties

plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "dev.flutterlauncher.contract"
    compileSdk { version = release(37) { minorApiLevel = 0 } }
    ndkVersion = "28.2.13676358"
    defaultConfig {
        minSdk = 26
        ndk.abiFilters.addAll(listOf("arm64-v8a", "x86_64"))
    }
    externalNativeBuild.cmake {
        path = file("src/main/cpp/CMakeLists.txt")
        version = "3.22.1"
    }
    buildFeatures { aidl = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin { compilerOptions { jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17 } }

// MethodChannel.Result belongs to the embedding supplied by each APK.
val local = Properties().apply {
    rootProject.file("local.properties").inputStream().use { load(it) }
}
val engineRevision = file(local.getProperty("flutter.sdk")).resolve("bin/cache/engine.stamp").readText().trim()
dependencies { compileOnly("io.flutter:flutter_embedding_release:1.0.0-${engineRevision}") }
