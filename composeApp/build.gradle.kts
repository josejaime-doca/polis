import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.kotlinSerialization)
    alias(libs.plugins.androidApplication)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
}

kotlin {
    androidTarget {
        compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
    }
    // iOS se añadirá aquí (iosArm64, iosSimulatorArm64) cuando haya un Mac para compilar.

    sourceSets {
        commonMain.dependencies {
            implementation(project(":core"))
            implementation(compose.runtime)
            implementation(compose.foundation)
            implementation(compose.material3)
            implementation(compose.materialIconsExtended)
            implementation(compose.ui)
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.serialization.json)
        }
        androidMain.dependencies {
            implementation(libs.androidx.activity.compose)
            implementation(libs.androidx.core)
            implementation(libs.kotlinx.coroutines.android)
            implementation(libs.kotlinx.coroutines.play)
            implementation(libs.mlkit.docscanner)
            implementation(libs.mlkit.text)
            implementation(libs.code.scanner)
            implementation(libs.zxing.core)
            implementation(libs.tor.android)
            implementation(libs.jtorctl)
            implementation(libs.androidx.biometric)
            implementation(libs.androidx.fragment)
        }
    }
}

android {
    namespace = "net.polis.app"
    compileSdk = 35
    defaultConfig {
        applicationId = "net.polis.app"
        minSdk = 26
        targetSdk = 35
        versionCode = (findProperty("polis.versionCode") as String?)?.toInt() ?: 1
        versionName = (findProperty("polis.versionName") as String?) ?: "0.1.0"
        // Móviles reales (ARM). Reduce el tamaño del APK: Tor y el OCR llevan librerías nativas.
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
    }
    // Clave de PRUEBAS fija (no apta para publicar en tiendas): permite actualizar
    // la app sin desinstalar y sin perder la identidad.
    signingConfigs {
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }
    packaging {
        resources {
            excludes += setOf("/META-INF/{AL2.0,LGPL2.1}", "META-INF/versions/9/OSGI-INF/MANIFEST.MF")
        }
    }
    buildTypes {
        getByName("release") { isMinifyEnabled = false }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
