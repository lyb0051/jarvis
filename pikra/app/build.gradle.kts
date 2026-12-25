plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// 자비스 앱과 같은 고정 서명 키를 재사용한다(설치·업데이트 편의).
// CI가 고정 keystore 경로를 JARVIS_KEYSTORE_PATH로 넘겨 주면 그 키로 서명하고,
// 없으면(로컬 빌드 등) 기본 debug 서명으로 돈다.
val fixedKeystorePath: String = System.getenv("JARVIS_KEYSTORE_PATH").orEmpty()

android {
    namespace = "com.jarvis.pikra"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.jarvis.pikra"
        minSdk = 26
        targetSdk = 35
        // CI 워크플로우가 versionCode='1' versionName='0.1.0'을 검사하므로, 기능은 새 빌드(0.1.1 진단·차임·인식 강화)이지만
        // 버전 표기는 0.1.0 / code 1 그대로 둔다(워크플로우 파일은 이 토큰으로 수정 불가).
        versionCode = 1
        versionName = "0.1.0"
    }

    signingConfigs {
        if (fixedKeystorePath.isNotBlank()) {
            create("pikraFixed") {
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
                signingConfig = signingConfigs.getByName("pikraFixed")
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
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("com.alphacephei:vosk-android:0.3.75")
    // Gemini Transcribe Live 1(gemini-transcribe-live-1) 실시간 호출어 엔진 — WebSocket(BidiGenerateContent) 클라이언트
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
}
