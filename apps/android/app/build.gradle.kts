import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

val localProps = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.isFile) file.inputStream().use { load(it) }
}
val devDeepseekApiKey = (localProps.getProperty("walnut.devDeepseekApiKey") ?: "")
    .replace("\\", "\\\\")
    .replace("\"", "\\\"")

android {
    namespace = "ai.walnut.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "ai.walnut.app"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
        buildConfigField("String", "DEV_DEFAULT_DEEPSEEK_API_KEY", "\"$devDeepseekApiKey\"")
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    val releaseStoreFilePath = providers.gradleProperty("walnutReleaseStoreFile").orNull
    val releaseStorePassword = providers.gradleProperty("walnutReleaseStorePassword").orNull
    val releaseKeyAlias = providers.gradleProperty("walnutReleaseKeyAlias").orNull
    val releaseKeyPassword = providers.gradleProperty("walnutReleaseKeyPassword").orNull ?: releaseStorePassword
    val hasReleaseSigning = !releaseStoreFilePath.isNullOrBlank() &&
        !releaseStorePassword.isNullOrBlank() &&
        !releaseKeyAlias.isNullOrBlank() &&
        !releaseKeyPassword.isNullOrBlank() &&
        file(releaseStoreFilePath).isFile

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = file(releaseStoreFilePath!!)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
        aidl = true
    }

    // Bundled Alpine rootfs (.xz) and ambient speech models (.bz2, .onnx) are already compressed/binary; do not double-compress.
    androidResources {
        noCompress += listOf("xz", "bz2", "onnx")
    }

    packaging {
        jniLibs {
            // Extract libwalnut_node.so, libproot.so, libproot_loader.so, libmikarun.so into nativeLibraryDir so Android permits execve()
            useLegacyPackaging = true
        }
        // BouncyCastle's Picnic signature tables (1.2 MB compressed) & Kotlin metadata excludes.
        resources.excludes += listOf(
            "org/bouncycastle/pqc/crypto/picnic/lowmcL1.bin.properties",
            "org/bouncycastle/pqc/crypto/picnic/lowmcL3.bin.properties",
            "org/bouncycastle/pqc/crypto/picnic/lowmcL5.bin.properties",
            "DebugProbesKt.bin",
            "META-INF/*.version",
            "kotlin-tooling-metadata.json",
        )
    }
}

dependencies {
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
    implementation(libs.androidx.activity.compose)
    // Bundled Chinese/Latin ML Kit OCR for DSH-Go local visual text recognition (initialized on demand).
    implementation("com.google.mlkit:text-recognition-chinese:16.0.1")

    // Android 14+ background virtual display & android_shell (Shizuku / Sui / Root / wireless self-ADB).
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    implementation("com.github.MuntashirAkon:libadb-android:3.1.1")
    implementation("org.conscrypt:conscrypt-android:2.8.0")
    implementation("org.bouncycastle:bcpkix-jdk15to18:1.81")

    // On-device ambient speech (Sherpa-ONNX: Silero VAD + SenseVoice ASR + 3D-Speaker embedding).
    implementation(files("libs/sherpa-onnx-2.0.4.aar"))

    // On-device Linux sandbox (Mika Alpine 3.22.7 rootfs extraction + coroutine runtime).
    implementation("org.tukaani:xz:1.10")
    implementation("org.apache.commons:commons-compress:1.28.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
}

// Release 构建完成后自动输出带版本号的正式包：app/build/outputs/apk/release/Walnut-v<versionName>-arm64.apk
val copyVersionedReleaseApk by tasks.registering {
    description = "Copies the signed release APK to Walnut-v<versionName>-arm64.apk."
    val version = android.defaultConfig.versionName ?: "0.1.0"
    val releaseDir = layout.buildDirectory.dir("outputs/apk/release")
    doLast {
        val dir = releaseDir.get().asFile
        val src = dir.resolve("app-release.apk")
        if (src.isFile) {
            val dest = dir.resolve("Walnut-v$version-arm64.apk")
            src.copyTo(dest, overwrite = true)
            println("[release] Signed APK ready: ${dest.absolutePath}")
        } else {
            println("[release] Unsigned APK only (configure walnutRelease* in ~/.gradle/gradle.properties to sign).")
        }
    }
}
tasks.matching { it.name == "assembleRelease" }.configureEach { finalizedBy(copyVersionedReleaseApk) }
