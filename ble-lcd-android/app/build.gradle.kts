plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// 서명 정보는 코드에 넣지 않고, 빌드할 때 환경변수(GitHub Secrets)로 받음
val keystorePath: String? = System.getenv("ANDROID_KEYSTORE_PATH")
val hasReleaseKey = keystorePath != null && file(keystorePath).exists()

android {
    namespace = "com.blelcd.remote"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.blelcd.remote"
        minSdk = 21          // Android 5.0 이상 (Android 7, 갤럭시 노트5 등 구형 기기 포함)
        targetSdk = 36       // Google Play 요구사항 (2026-08-31부터 API 36)
        // 빌드할 때마다 자동으로 올라감 (Play에 올릴 때마다 versionCode가 커야 함)
        versionCode = (System.getenv("VERSION_CODE") ?: "1").toInt()
        versionName = "1." + (System.getenv("VERSION_CODE") ?: "0")   // 예: 1.26 (뒤 숫자 = 빌드 번호)
    }

    signingConfigs {
        if (hasReleaseKey) {
            create("release") {
                storeFile = file(keystorePath!!)
                storePassword = System.getenv("ANDROID_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("ANDROID_KEY_ALIAS")
                keyPassword = System.getenv("ANDROID_KEY_PASSWORD")
                // 구형 안드로이드(7 이하)까지 설치되도록 옛 방식(v1)과 새 방식(v2) 서명을 모두 넣음
                enableV1Signing = true
                enableV2Signing = true
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            if (hasReleaseKey) signingConfig = signingConfigs.getByName("release")
        }
    }

    // 릴리스 빌드 때 경고성 검사(lint) 때문에 빌드가 멈추지 않게
    lint {
        checkReleaseBuilds = false
        abortOnError = false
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
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.appcompat:appcompat:1.7.1")
    implementation("androidx.webkit:webkit:1.14.0")
}
