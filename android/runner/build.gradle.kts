import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val local = Properties().apply {
    rootProject.file("local.properties").inputStream().use { load(it) }
}

android {
    namespace = "dev.flutterlauncher.runner"
    compileSdk { version = release(37) { minorApiLevel = 0 } }
    testBuildType = "release"
    defaultConfig {
        applicationId = "dev.flutterlauncher.runner"
        minSdk = 26
        targetSdk = 37
        testInstrumentationRunner = "dev.flutterlauncher.runner.checks.VmTransportProbe"
        versionCode = local.getProperty("flutter.versionCode", "1").toInt()
        versionName = local.getProperty("flutter.versionName", "1.0")
    }
    buildTypes {
        create("profile") { initWith(getByName("release")); matchingFallbacks += "release" }
    }
    packaging.jniLibs.useLegacyPackaging = true
    packaging.resources.merges += "META-INF/DEPENDENCIES"
    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "x86_64")
            isUniversalApk = false
        }
    }
    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

// Android assigns a same-UID process by manifest component. These declarations cost no
// live processes until bound and leave all ordinary preview slots available.
val automationAssets = tasks.register<Sync>("automationAssets") {
    from(rootProject.file("../packages/launcher_sdk/lib/src/launcher_automation.dart"))
    into(layout.buildDirectory.dir("generated/automation-assets"))
}
android.sourceSets.getByName("main").assets.srcDir(layout.buildDirectory.dir("generated/automation-assets").get().asFile)
tasks.named("preBuild").configure { dependsOn(automationAssets) }
val experimentSlots = 64
val slotsDir = layout.buildDirectory.dir("generated/experiment-slots")
val generateExperimentSlots = tasks.register("generateExperimentSlots") {
    inputs.property("slots", experimentSlots)
    outputs.dir(slotsDir)
    doLast {
        val dir = slotsDir.get().asFile
        val java = dir.resolve("java/dev/flutterlauncher/runner/ExperimentSlots.java")
        java.parentFile.mkdirs()
        java.writeText(buildString {
            appendLine("package dev.flutterlauncher.runner;")
            appendLine("public final class ExperimentSlots {")
            appendLine("  public static final int COUNT = $experimentSlots;")
            for (i in 0 until experimentSlots) appendLine("  public static final class Slot$i extends ExperimentRenderer {}")
            appendLine("}")
        })
        dir.resolve("AndroidManifest.xml").writeText(buildString {
            appendLine("""<manifest xmlns:android="http://schemas.android.com/apk/res/android"><application>""")
            for (i in 0 until experimentSlots) {
                val component = "dev.flutterlauncher.runner.ExperimentSlots\$Slot$i"
                appendLine("""<service android:name="$component" android:process=":experiment$i" android:exported="false"/>""")
            }
            appendLine("</application></manifest>")
        })
    }
}
android.sourceSets.getByName("main").java.srcDir(slotsDir.get().dir("java").asFile)
android.buildTypes.configureEach {
    android.sourceSets.getByName(name).manifest.srcFile(slotsDir.get().file("AndroidManifest.xml").asFile)
}
tasks.named("preBuild").configure { dependsOn(generateExperimentSlots) }

kotlin { compilerOptions { jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17 } }
dependencies {
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.4")
    implementation(project(":runner-contract"))
    implementation(project(":workspace"))
    implementation("org.apache.sshd:sshd-sftp:2.16.0")
    implementation("org.slf4j:slf4j-api:2.0.17")
    testImplementation("junit:junit:4.13.2")
}
apply(from = rootProject.file("pair-signing.gradle"))
apply(from = rootProject.file("app/compiler-tools.gradle"))
apply(from = rootProject.file("app/builtin-project.gradle"))

apply(from = rootProject.file("app/linked-plugins.gradle"))
apply(from = "permissions.gradle")
