// Vendored from termux/termux-app（Apache-2.0，源自 jackpal/Android-Terminal-Emulator）——见根 NOTICE。
// 只改 build 脚本以适配本项目；Java 源码/资源未改动。
plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "com.termux.view"
    compileSdk = 36

    defaultConfig {
        minSdk = 26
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
    api(project(":terminal-emulator"))   // 暴露 TerminalSession/TerminalEmulator 给用它的模块
    implementation("androidx.annotation:annotation:1.9.0")
}
