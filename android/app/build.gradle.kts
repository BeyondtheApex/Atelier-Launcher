import groovy.json.JsonSlurper

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("dev.flutter.flutter-gradle-plugin")
}

android {
    sourceSets.getByName("main").res.srcDir("../../default-project/android-res")
    buildFeatures { compose = true; aidl = true; resValues = true }
    namespace = "dev.atelier.launcher"
    compileSdk { version = release(37) { minorApiLevel = 0 } }
    ndkVersion = flutter.ndkVersion
    externalNativeBuild.cmake {
        path = file("src/main/cpp/CMakeLists.txt")
        version = "3.22.1"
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

    defaultConfig {
        val manifest = JsonSlurper().parse(file("../../launcher.json"), "UTF-8") as Map<*, *>
        val projectName = (manifest["name"] as String).trim()
        buildConfigField("boolean", "ALLOW_OTHER_WALLPAPERS", (manifest["allowOtherWallpapers"] != false).toString())
        buildConfigField("boolean", "STANDALONE_WALLPAPER", (manifest["standaloneWallpaper"] != false).toString())
        val support = manifest["wallpaperSupport"] as? Map<*, *>
        buildConfigField("boolean", "PAPER_HOME", (support?.get("home") != false).toString())
        buildConfigField("boolean", "PAPER_LOCK", (support?.get("lock") == true).toString())
        val themeName = (manifest["themeName"] as? String)?.trim()
            ?.takeIf { it.length in 1..128 && it.none(Char::isISOControl) }
        fun resourceText(text: String) = "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
        resValue("string", "builtin_project_name", resourceText(projectName))
        resValue("string", "folio_wallpaper", resourceText(themeName ?: projectName))
        val githubClientId = providers.gradleProperty("launcher.githubClientId")
            .orElse(providers.environmentVariable("LAUNCHER_GITHUB_CLIENT_ID")).orNull.orEmpty().trim()
        require(githubClientId.matches(Regex("[a-zA-Z0-9_-]*")))
        buildConfigField("String", "GITHUB_CLIENT_ID", "\"${githubClientId}\"")
        applicationId = "dev.atelier.launcher"
        // You can update the following values to match your application needs.
        // For more information, see: https://flutter.dev/to/review-gradle-config.
        minSdk = 26
        targetSdk = 37
        testInstrumentationRunner = "dev.atelier.launcher.checks.ChecklistProbe"
        // Uses the version code from pubspec.yaml. When using split APKs, 1000 * ABI_VERSION
        // is added automatically by Flutter. (https://developer.android.com/studio/build/configure-apk-splits#configure-APK-versions)
        // You can force using the value of versionCode by specifying the `-P force-version-code-ignoring-abi=true`
        // flag during build.
        versionCode = flutter.versionCode
        versionName = flutter.versionName
    }

    buildTypes {
        release {
            proguardFiles("proguard-rules.pro")
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
    }
}

dependencies {
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.4")
    implementation(project(":runner-contract"))
    implementation(project(":workspace"))
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    implementation("androidx.activity:activity-compose:1.11.0")
    implementation("androidx.compose.material3:material3:1.4.0")
    implementation("com.mikepenz:multiplatform-markdown-renderer-m3:0.38.0")
    implementation("androidx.exifinterface:exifinterface:1.4.1")
    implementation("org.yaml:snakeyaml:2.4")
    implementation("org.jsoup:jsoup:1.21.2")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.apache.sshd:sshd-sftp:2.16.0")
    implementation("ai.koog:http-client-ktor:1.3.0")
    implementation("io.ktor:ktor-client-android:3.3.3")
    implementation("ai.koog:agents-features-event-handler:1.3.0")
    implementation("ai.koog:agents-features-snapshot:1.3.0")
    testImplementation("ai.koog:agents-test:1.3.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")
    implementation("ai.koog:agents-core:1.3.0")
    implementation("ai.koog:prompt-executor-openai-client:1.3.0")
    implementation("ai.koog:prompt-tokenizer:1.3.0")
    implementation("com.knuddels:jtokkit:1.1.0")
}

flutter {
    source = "../.."
}

apply(from = rootProject.file("pair-signing.gradle"))
apply(from = "linked-plugins.gradle")
apply(from = "builtin-project.gradle")
apply(from = "compiler-tools.gradle")
apply(from = "host-contract.gradle")
apply(from = "candidate.gradle")
apply(from = "agent-reference.gradle")
