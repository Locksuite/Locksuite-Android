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
        versionCode = 176
        versionName = "0.7.13"

        ndk {
            // Antes solo arm64-v8a: la app no se podÃƒÆ’Ã‚Â­a instalar en NINGÃƒÆ’Ã…Â¡N equipo de 32
            // bits (armeabi-v7a), que sigue siendo comÃƒÆ’Ã‚Âºn en celulares Android mÃƒÆ’Ã‚Â¡s
            // viejos/econÃƒÆ’Ã‚Â³micos ÃƒÂ¢Ã¢â€šÂ¬Ã¢â‚¬Â justo el perfil que muchas veces se reutiliza como
            // "celular kosher". Restaurado armeabi-v7a.
            abiFilters.addAll(setOf("arm64-v8a", "armeabi-v7a"))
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
            // ÃƒÂ°Ã…Â¸Ã¢â‚¬ÂºÃ¢â‚¬Ëœ Antes false: sin R8, decompilar el .apk devuelve nombres de clases,
            // mÃƒÆ’Ã‚Â©todos y campos EXACTAMENTE como en el cÃƒÆ’Ã‚Â³digo fuente (asÃƒÆ’Ã‚Â­ se encontrÃƒÆ’Ã‚Â³
            // en segundos el problema de la contraseÃƒÆ’Ã‚Â±a maestra, ver informe de
            // auditorÃƒÆ’Ã‚Â­a Ãƒâ€šÃ‚Â§1.1/Ãƒâ€šÃ‚Â§1.6). Activado junto con reglas conservadoras en
            // proguard-rules.pro. IMPORTANTE: no se pudo compilar/probar un build de
            // Android en el entorno donde se hizo este cambio ÃƒÂ¢Ã¢â€šÂ¬Ã¢â‚¬Â antes de publicar,
            // generÃƒÆ’Ã‚Â¡ un build de release real y probÃƒÆ’Ã‚Â¡ TODAS las funciones a mano
            // (VPN, accesibilidad, FCM, actualizaciÃƒÆ’Ã‚Â³n OTA, exportar/importar
            // presets), no solo que compile.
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
        buildConfig = false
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

    // EscÃƒÆ’Ã‚Â¡ner de QR del microvisor de verificaciones de Google (B.92, 22/10/2026).
    // CameraX para la vista previa y los cuadros; ZXing (solo Java, sin servicios de
    // Google ni red) para leer el QR. Ver ui/verification/GoogleQrScanner.kt.
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)
    implementation(libs.zxing.core)
    implementation(libs.androidx.webkit)
}

















































































































