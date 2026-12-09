plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

repositories {
    flatDir { dirs("libs") }
}

android {
    namespace = "com.myinternet.share"
    compileSdk = 34
    ndkVersion = "26.3.11579264"

    defaultConfig {
        applicationId = "com.myinternet.share"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"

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
    // ★ firestack AAR (libs/firestack.aar 있으면 사용, 없으면 무시)
    fileTree(mapOf("dir" to "libs", "include" to listOf("*.aar", "*.jar")))
        .forEach { implementation(it) }
    // ★ firestack Maven (있으면 사용)
    try { implementation("com.celzero:firestack:0.0.0@aar") } catch (_: Throwable) {}
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.zxing:core:3.5.3")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    implementation("com.wireguard.android:tunnel:1.0.20230706")
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.0.4")
}
