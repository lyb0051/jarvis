plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// 자동 업데이트(Obtainium)를 위해 항상 같은 키로 서명한다.
// CI가 고정 keystore 경로를 JARVIS_KEYSTORE_PATH로 넘겨 주면 그 키로 서명하고,
// 없으면(로컬 빌드 등) 예전처럼 기본 debug 서명으로 돈다.
val fixedKeystorePath: String = System.getenv("JARVIS_KEYSTORE_PATH").orEmpty()

android {
    namespace = "com.jarvis.companion"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.jarvis.companion"
        minSdk = 26
        targetSdk = 35
        versionCode = 24
        versionName = "0.5.1"
    }

    signingConfigs {
        if (fixedKeystorePath.isNotBlank()) {
            create("jarvisFixed") {
                storeFile = file(fixedKeystorePath)
                storePassword = System.getenv("JARVIS_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("JARVIS_KEY_ALIAS") ?: "jarvis"
                keyPassword = System.getenv("JARVIS_KEY_PASSWORD")
                    ?: System.getenv("JARVIS_KEYSTORE_PASSWORD")
            }
        }
    }

    buildTypes {
        getByName("debug") {
            if (fixedKeystorePath.isNotBlank()) {
                signingConfig = signingConfigs.getByName("jarvisFixed")
            }
        }
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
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
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.alphacephei:vosk-android:0.3.75")
    // 0.5.1: 무료 Gemini Transcribe Live 1(gemini-transcribe-live-1) 실시간 음성 인식 — WebSocket(BidiGenerateContent) 클라이언트
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // 자비스의 눈: 폰 카메라 실시간 미리보기와 프레임 캡처 (나중에 안경 스트림도 같은 자리에 붙는다)
    implementation("androidx.camera:camera-core:1.4.1")
    implementation("androidx.camera:camera-camera2:1.4.1")
    implementation("androidx.camera:camera-lifecycle:1.4.1")
    implementation("androidx.camera:camera-view:1.4.1")
}
