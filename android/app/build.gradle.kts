import java.io.File
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.tomas.phonebox"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.tomas.deckito"
        minSdk = 21 // Android 5.0: sirve para celulares viejos
        targetSdk = 35
        versionCode = 2
        versionName = "0.2.0"
    }

    // Clave de las versiones publicadas: FUERA del repo, en %USERPROFILE%\.deckito\release.properties
    // (storeFile, storePassword, keyAlias, keyPassword). Sin ese archivo el APK de release sale sin firmar.
    val releaseProps = File(System.getProperty("user.home"), ".deckito/release.properties")
    val releaseSigning = if (releaseProps.isFile) {
        val p = Properties().apply { releaseProps.inputStream().use { load(it) } }
        signingConfigs.create("release") {
            storeFile = file(p.getProperty("storeFile"))
            storePassword = p.getProperty("storePassword")
            keyAlias = p.getProperty("keyAlias")
            keyPassword = p.getProperty("keyPassword")
        }
    } else null

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = releaseSigning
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
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    // Escáner de QR para vincular por Wi-Fi. zxing core 3.3.0 es la última que anda con minSdk < 24.
    implementation("com.journeyapps:zxing-android-embedded:4.3.0") { isTransitive = false }
    implementation("com.google.zxing:core:3.3.0")
}
