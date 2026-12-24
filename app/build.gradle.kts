plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.myinternet.share"
    compileSdk = 34
    ndkVersion = "26.3.11579264"

    defaultConfig {
        applicationId = "com.myinternet.share"
        minSdk = 26
        targetSdk = 34
        versionCode = 25
        versionName = "1.42"

        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
        externalNativeBuild {
            ndkBuild {
                arguments(
                    "APP_CFLAGS+=-DPKGNAME=hev/htproxy",
                    "APP_CFLAGS+=-DCLSNAME=TProxyService"
                )
            }
        }
    }

    externalNativeBuild {
        ndkBuild {
            path = file("src/main/jni/Android.mk")
        }
    }

    // v1.24: 임시 OpenVPN(ics-openvpn AAR)은 네이티브 실행 파일(libovpnexec.so)을 꺼내 실행하므로
    //       .so 를 APK 안에서 꺼내 쓰는 방식(useLegacyPackaging)이 필요하다.
    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }

    signingConfigs {
        create("release") {
            storeFile = file("../release.keystore")
            storePassword = "myinternet123"
            keyAlias = "myinternet"
            keyPassword = "myinternet123"
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    // ★ libs/ 폴더의 AAR/JAR 자동 포함 (firestack 등 넣으면 자동 빌드에 포함됨)
    implementation(fileTree(mapOf("dir" to "libs", "include" to listOf("*.jar", "*.aar"))))

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.zxing:core:3.5.3")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    implementation("com.wireguard.android:tunnel:1.0.20230706")
    // v1.24: ics-openvpn 0.7.55 library repack(AAR, OpenVPN 2.7 + OpenSSL 3.4.1, arm64-v8a/armeabi-v7a 포함)
    //       app/libs/ 폴더의 fileTree 로 자동 포함된다. (de.blinkt.openvpn AAR)
    implementation("androidx.annotation:annotation:1.9.1")
    // v1.41: Activity UI 상태 폴링·비동기 작업을 생명주기에 맞춰 정리 (lifecycleScope + repeatOnLifecycle + Dispatchers.IO)
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.0")

    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.0.4")

    // v1.23: 핵심 로직(프로필 정리·SOCKS5 조립·판정 문구·Xray 설정 생성) 단위 테스트
    testImplementation("junit:junit:4.13.2")
    // 단위 테스트(JVM)에서 안드로이드 스텁 대신 실제 org.json 구현을 쓰기 위한 의존성
    testImplementation("org.json:json:20240303")
    // v1.41: 생명주기·취소 안전성 테스트용 가상 시간 코루틴 디스패처
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.8.1")
}

// CI(GitHub Actions)는 `gradle assembleRelease` 만 호출한다.
// 이 저장소의 GitHub App 에는 워크플로 파일 수정 권한이 없어 build.yml 에 단계를 추가할 수 없으므로,
// 릴리스 빌드가 항상 단위 테스트를 먼저 통과하도록 여기서 묶는다(테스트 실패 = 빌드 실패).
tasks.matching { it.name == "assembleRelease" }.configureEach {
    dependsOn("testReleaseUnitTest")
}
