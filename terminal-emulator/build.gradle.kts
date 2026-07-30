// Vendored from termux/termux-app（Apache-2.0，源自 jackpal/Android-Terminal-Emulator）——见根 NOTICE。
// 只改 build 脚本以适配本项目；Java/JNI 源码未改动。
plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "com.termux.emulator"
    compileSdk = 36
    ndkVersion = "27.0.12077973"

    defaultConfig {
        minSdk = 26
        ndk { abiFilters += "arm64-v8a" }
        externalNativeBuild {
            ndkBuild { cFlags += listOf("-std=c11", "-Wall", "-Os", "-fno-stack-protector") }
        }
    }

    externalNativeBuild {
        ndkBuild { path = file("src/main/jni/Android.mk") }
    }

    buildTypes {
        release { isMinifyEnabled = false }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation("androidx.annotation:annotation:1.9.0")
}
