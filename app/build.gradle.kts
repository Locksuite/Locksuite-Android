import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.google.services)
}

android {
    namespace = "com.ejemplo.locksuite"
    compileSdk = 36
    defaultConfig {
        applicationId = "com.ejemplo.locksuite"
        minSdk = 24
        targetSdk = 34
        versionCode = 201
        versionName = "0.7.38"

        ndk {
            // Soportar tanto 64 bits (arm64-v8a) como equipos de 32 bits (armeabi-v7a)
            // que se reutilizan frecuentemente como celular kosher.
            abiFilters.addAll(setOf("arm64-v8a", "armeabi-v7a"))
        }

        // Clave pública Ed25519 (base64 de 32 bytes crudos) para liberación SOS sin conexión.
        // La semilla privada vive únicamente fuera del repo (admin-backend/support/sos-signer.html).
        run {
            val props = Properties()
            val f = project.rootProject.file("local.properties")
            if (f.exists()) f.inputStream().use { props.load(it) }
            val defaultSosPubKey = "us6o/uoB46mJYeJHGjgWOU6q7dqY9T8TFhUjbc65k5w="
            val sosPubKey = props.getProperty("SOS_RELEASE_PUBKEY", defaultSosPubKey).ifBlank { defaultSosPubKey }
            buildConfigField("String", "SOS_RELEASE_PUBKEY", "\"$sosPubKey\"")
        }
    }

    signingConfigs {
        create("release") {
            val properties = Properties()
            val localPropertiesFile = project.rootProject.file("local.properties")
            if (localPropertiesFile.exists()) {
                localPropertiesFile.inputStream().use { properties.load(it) }
            }
            keyAlias = properties.getProperty("RELEASE_KEY_ALIAS")
            keyPassword = properties.getProperty("RELEASE_KEY_PASSWORD")
            val storeFilePath = properties.getProperty("RELEASE_STORE_FILE")
                ?: throw GradleException("RELEASE_STORE_FILE debe configurarse en local.properties para compilar release")
            storeFile = file(storeFilePath)
            storePassword = properties.getProperty("RELEASE_STORE_PASSWORD")
        }
    }

    buildTypes {
        release {
            // Ofuscación y shrinking R8 activados con reglas conservadoras en proguard-rules.pro.
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.getByName("release")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        debug {
            signingConfig = signingConfigs.getByName("release")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
        aidl = false
        buildConfig = true
        shaders = false
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    val composeBom = platform(libs.androidx.compose.bom)
    implementation(composeBom)
    androidTestImplementation(composeBom)

    // Core Android dependencies
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.activity.compose)

    // Arch Components
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)

    // Compose
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.core)
    implementation("androidx.compose.material:material-icons-extended")
    // Tooling
    debugImplementation(libs.androidx.compose.ui.tooling)
    // Instrumented tests
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    debugImplementation(libs.androidx.compose.ui.test.manifest)

    // Local tests: jUnit, coroutines, Android runner
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)

    // Instrumented tests: jUnit rules and runners
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.espresso.core)

    // Navigation
    implementation(libs.androidx.navigation3.ui)
    implementation(libs.androidx.navigation3.runtime)
    implementation(libs.androidx.lifecycle.viewmodel.navigation3)

    // Firebase (BoM)
    implementation(platform(libs.firebase.bom))
    implementation(libs.firebase.database)
    implementation(libs.firebase.messaging)
    implementation("com.google.firebase:firebase-auth")

    // Security (EncryptedSharedPreferences)
    implementation(libs.androidx.security.crypto)

    // WorkManager (Watchdog)
    implementation(libs.androidx.work.runtime.ktx)

    // Escáner QR para el microvisor de verificaciones de Google (B.92, 22/10/2026).
    // CameraX para la vista previa y los cuadros; ZXing (solo Java, sin servicios de
    // Google ni red) para leer el QR. Ver ui/verification/GoogleQrScanner.kt.
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)
    implementation(libs.zxing.core)
    implementation(libs.androidx.webkit)
    // ADB inalámbrico (TLS 1.3 + exportKeyingMaterial + cert X.509 compatible API 30+) y Ed25519 SOS
    implementation(libs.bouncycastle.bcprov)
    implementation(libs.bouncycastle.bcpkix)
    implementation(libs.bouncycastle.bctls)
    // Fijada a mano: las dos de arriba la piden como «1.80 o lo que haya», y averiguar qué hay era un pedido
    // más a Maven Central en cada despliegue, que falla cuando Maven rechaza por demasiados pedidos (429).
    implementation(libs.bouncycastle.bcutil)
    implementation(libs.litert)
}
