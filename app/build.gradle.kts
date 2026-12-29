plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.rodrigohaynan.meucftv"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.rodrigohaynan.meucftv"
        minSdk = 26
        targetSdk = 36
        versionCode = 52
        versionName = "0.20.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // Só celulares ARM (todos os atuais): deixa o APK menor com o WebRTC.
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    // Assinatura fixa: o GitHub Actions cria este arquivo a partir do segredo
    // MEUCFTV_KEYSTORE_B64. Sem o segredo, usa a assinatura debug temporária.
    val fixedKeystore = System.getenv("MEUCFTV_KEYSTORE_FILE")
        ?.let { file(it) }
        ?.takeIf { it.exists() }

    signingConfigs {
        if (fixedKeystore != null) {
            create("fixa") {
                storeFile = fixedKeystore
                storePassword = System.getenv("MEUCFTV_KEYSTORE_PASSWORD")
                keyAlias = "meucftv"
                keyPassword = System.getenv("MEUCFTV_KEYSTORE_PASSWORD")
            }
        }
    }

    buildTypes {
        getByName("debug") {
            if (fixedKeystore != null) {
                signingConfig = signingConfigs.getByName("fixa")
            }
        }
        // Versão entregue: não depurável (os dados do app não podem ser lidos por USB),
        // menor e mais rápida.
        getByName("release") {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName(if (fixedKeystore != null) "fixa" else "debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    // Acesso remoto (conexão direta entre os celulares, como chamada de vídeo).
    implementation("io.getstream:stream-webrtc-android:1.3.8")
    // Player das gravações (velocidade 0,5x a 16x, arquivos do celular e da nuvem).
    implementation("androidx.media3:media3-exoplayer:1.8.0")
    implementation("androidx.media3:media3-ui:1.8.0")

    val composeBom = platform("androidx.compose:compose-bom:2026.02.01")

    implementation(composeBom)
    implementation("androidx.activity:activity-compose:1.12.4")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("com.google.android.gms:play-services-auth:21.6.0")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")

    implementation("com.github.alexeyvasilyev:rtsp-client-android:5.5.0")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")

    debugImplementation("androidx.compose.ui:ui-tooling")

    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:rules:1.6.1")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
}
