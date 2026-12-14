plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "ai.pieto.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "ai.pieto.app"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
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

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    // Bundled Alpine 3.22.7 rootfs (assets/runtime/rootfs.tar.xz) is already xz-compressed; do not double-compress.
    androidResources {
        noCompress += "xz"
    }

    packaging {
        jniLibs {
            // Extract libpieto_node.so, libproot.so, libproot_loader.so, libmikarun.so into nativeLibraryDir so Android permits execve()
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

    // On-device Linux sandbox (Mika Alpine 3.22.7 rootfs extraction + coroutine runtime).
    implementation("org.tukaani:xz:1.10")
    implementation("org.apache.commons:commons-compress:1.28.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
}
