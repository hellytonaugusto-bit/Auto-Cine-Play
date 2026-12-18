plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val appVersionCode = (project.findProperty("versionCode") as String?)?.toIntOrNull()
    ?: System.getenv("VIDEON_VERSION_CODE")?.toIntOrNull()
    ?: 200
val appVersionName = (project.findProperty("versionName") as String?)
    ?: System.getenv("VIDEON_VERSION_NAME")
    ?: "2.0.0"

android {
    namespace = "com.autocine.player"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.videon.player"
        minSdk = 24
        targetSdk = 35
        versionCode = appVersionCode
        versionName = appVersionName

        buildConfigField(
            "String",
            "UPDATE_MANIFEST_URL",
            "\"https://github.com/hellytonaugusto-bit/Auto-Cine-Play/releases/latest/download/update-manifest.json\""
        )

        vectorDrawables {
            useSupportLibrary = true
        }
    }

    signingConfigs {
        getByName("debug") {
            enableV1Signing = true
            enableV2Signing = true
        }
        create("release") {
            enableV1Signing = true
            enableV2Signing = true
            val keystorePath = System.getenv("VIDEON_KEYSTORE_PATH")
            if (!keystorePath.isNullOrBlank() && file(keystorePath).exists()) {
                storeFile = file(keystorePath)
                storePassword = System.getenv("VIDEON_KEYSTORE_PASSWORD") ?: ""
                keyAlias = System.getenv("VIDEON_KEY_ALIAS") ?: "videon"
                keyPassword = System.getenv("VIDEON_KEY_PASSWORD") ?: ""
            }
        }
    }

    splits {
        abi {
            isEnable = true
            reset()
            include("armeabi-v7a", "arm64-v8a", "x86_64")
            isUniversalApk = false
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            isDebuggable = false
            val releaseConfig = signingConfigs.getByName("release")
            signingConfig = if (releaseConfig.storeFile != null) {
                releaseConfig
            } else {
                signingConfigs.getByName("debug")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            isDebuggable = true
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

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }

    packaging {
        jniLibs {
            // Compacta libvlc.so dentro do APK (~42 MB -> ~19 MB): download 2x mais rápido
            // e instalação imediata sem engasgar em ROMs de centrais multimídia 32-bit.
            useLegacyPackaging = true
        }
        resources {
            excludes += listOf(
                "/META-INF/{AL2.0,LGPL2.1}",
                "assets/dexopt/baseline.prof",
                "assets/dexopt/baseline.profm",
                "META-INF/androidx.profileinstaller_profileinstaller.version"
            )
        }
    }
}

configurations.configureEach {
    // Evita bundling de baseline.prof / ProfileInstaller que trava o dex2oat na tela "Instalando..."
    // em centrais multimídia 32-bit com CPU/eMMC modestos (ex: Essgoo).
    exclude(group = "androidx.profileinstaller", module = "profileinstaller")
}

// Desabilita a geração de assets/dexopt/baseline.prof no Release para que o PackageInstaller
// da central multimídia conclua a instalação em poucos segundos sem travar em dex2oat síncrono.
tasks.configureEach {
    if (name == "compileReleaseArtProfile" || name == "mergeReleaseArtProfile") {
        enabled = false
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.10.01")
    implementation(composeBom)

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.activity:activity-compose:1.9.3")

    // Jetpack Compose UI ultraleve (sem material-icons-extended para economizar ~25 MB de DEX/RAM)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.material3:material3")

    // libVLC completa (H.264, H.265/HEVC, VP9, MPEG-4, AC3, DTS, AAC, MP3, MKV, AVI, MOV, WMV, FLV, TS, 3GP)
    implementation("org.videolan.android:libvlc-all:3.6.0")

    // MediaSession & Notification controls para Foreground Service automotivo
    implementation("androidx.media:media:1.7.0")

    // Storage Access Framework (USB OTG / SD Card) e persistência de pasta
    implementation("androidx.documentfile:documentfile:1.0.1")
    implementation("androidx.datastore:datastore-preferences:1.1.1")

    // Coroutines para varredura assíncrona sem travar a UI
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
}
