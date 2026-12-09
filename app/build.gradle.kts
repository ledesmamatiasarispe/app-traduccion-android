import java.util.Properties

plugins {
    id("com.android.application")
}

// Clave permanente de firma: vive FUERA del repositorio (~/.android-keys). Sin ella no se pueden
// publicar actualizaciones que el teléfono acepte (tiene que ser siempre la misma).
val firma = Properties().apply {
    val f = file(System.getProperty("user.home") + "/.android-keys/traductorpantalla.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

android {
    namespace = "com.matias.traductorpantalla"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.matias.traductorpantalla"
        minSdk = 30          // Android 11+
        targetSdk = 36
        versionCode = 7
        versionName = "1.6"
        // Solo teléfonos de 64 bits (todos los de los últimos años): saca las versiones de 32 bits
        // y las x86 del emulador, para que el APK baje rápido.
        // (compilar con -Pemulador para incluir x86_64 y probar en el emulador)
        if (!project.hasProperty("emulador")) ndk { abiFilters += listOf("arm64-v8a") }
    }
    signingConfigs {
        create("permanente") {
            if (firma.isNotEmpty()) {
                storeFile = file(firma.getProperty("storeFile"))
                storePassword = firma.getProperty("storePassword")
                keyAlias = firma.getProperty("keyAlias")
                keyPassword = firma.getProperty("keyPassword")
            }
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName(if (firma.isNotEmpty()) "permanente" else "debug")
        }
    }
    // Librerías nativas comprimidas dentro del APK: la descarga pesa mucho menos
    // (Android las descomprime al instalar).
    packaging { jniLibs { useLegacyPackaging = true } }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.activity:activity-ktx:1.11.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.9.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.10.2")

    // OCR en el dispositivo (latino + japonés, chino y coreano)
    implementation("com.google.mlkit:text-recognition:16.0.1")
    implementation("com.google.mlkit:text-recognition-japanese:16.0.1")
    implementation("com.google.mlkit:text-recognition-chinese:16.0.1")
    implementation("com.google.mlkit:text-recognition-korean:16.0.1")

    // Detección de idioma (modo automático) y traducción sin internet
    implementation("com.google.mlkit:language-id:17.0.6")
    implementation("com.google.mlkit:translate:17.0.3")
}
