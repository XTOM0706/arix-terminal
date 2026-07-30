import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.util.Properties

// ============================================================
// terminal —— Arix 的独立「Linux 终端后端」App（另一个 applicationId）。
// 承载 proot + 官方 Termux bootstrap：主 App 通过绑定服务(AIDL)驱动，
// 命令跑在这里、输出流式回传。拆出来的好处：主 App 可升 targetSdk、瘦身、独立更新。
// 见根目录 TODO-TERMINAL-APP.md。
// ============================================================
plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

// ============================================================
// 正式签名密钥
//
// **密钥文件与口令一律不入库**：路径/口令从 local.properties（已在 .gitignore 里）读，
// 也支持环境变量（给 CI 用）。读不到就回落 debug key —— 别人 clone 下来照样能出 release 包，
// 只是签名不同，不会因为拿不到我们的私钥就编译失败。
//
// ⚠️ **主 App 与终端必须用同一把钥匙**：`BIND_TERMINAL` 是 signature 级权限，
// 两边签名不一致主 App 就绑不上终端服务（表现为终端功能整个失效，且编译期完全看不出来）。
// ⚠️ 换钥匙会让已装的旧版**无法覆盖升级**，用户必须先卸载。
// ============================================================
private val arixKeyProps = Properties().apply {
    rootProject.file("local.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) }
}

private fun arixSecret(key: String, env: String): String? =
    (arixKeyProps.getProperty(key) ?: System.getenv(env))?.takeIf { it.isNotBlank() }

private val arixStoreFile = arixSecret("arix.storeFile", "ARIX_STORE_FILE")
    ?.let { rootProject.file(it) }?.takeIf { it.isFile }

android {
    namespace = "com.arix.terminal"
    compileSdk = 36

    signingConfigs {
        if (arixStoreFile != null) create("arixRelease") {
            storeFile = arixStoreFile
            storePassword = arixSecret("arix.storePassword", "ARIX_STORE_PASSWORD")
            keyAlias = arixSecret("arix.keyAlias", "ARIX_KEY_ALIAS") ?: "arix"
            keyPassword = arixSecret("arix.keyPassword", "ARIX_KEY_PASSWORD")
            // 与主 App 逐项一致（见 app/build.gradle.kts 的同一段）。两边**必须完全一样**：
            // BIND_TERMINAL 是签名级权限，签名方案不一致时系统能不能认得出「同一签名」
            // 就要看具体版本的实现，不值得赌。
            enableV1Signing = false
            enableV2Signing = true
            // v3 = 密钥轮换的唯一载体。不开就等于把这把钥匙定成终身制。
            enableV3Signing = true
        }
    }

    defaultConfig {
        applicationId = "com.arix.terminal"
        minSdk = 26
        // 与主 App 同理钉 28：需要 execve 自己数据目录里的 proot 二进制（新版 SELinux 域禁止）。
        targetSdk = 28
        versionCode = 2
        versionName = "1.1"
        // 只带 arm64（proot 二进制与 bootstrap 均为 aarch64）。
        ndk { abiFilters += "arm64-v8a" }
    }

    // 终端本体是 View（Termux 的 TerminalView），包管理/文件管理这些新页面用 Compose 写。
    buildFeatures { aidl = true; compose = true }

    // 不再自建 JNI pty：交互终端改用 vendored Termux terminal-view（自带 libtermux.so 的 pty），
    // 服务侧只剩管道式进程，用不着 forkpty。

    buildTypes {
        release {
            // dex 里 36% 的类是 material-icons-extended 里没用到的图标（11450 个），R8 一剪省十几 MB。
            // 规则见 proguard-rules.pro：vendor 的 Termux 组件有 JNI 回调，**不能裸开**。
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // 与主 App 的 release 必须是同一把钥匙（签名级权限 BIND_TERMINAL），见文件顶部那段。
            // 配了正式密钥就用它，没配则回落 debug（本地能跑，但别拿去分发）。
            signingConfig = signingConfigs.findByName("arixRelease") ?: signingConfigs.getByName("debug")
        }
    }

    // 装到手表上的资源只有 arm64 + 中英文，别把一堆用不上的密度/语言资源打进去。
    androidResources {
        localeFilters += listOf("zh", "en")
    }

    lint {
        // 与主 App 同：targetSdk 28 是刻意为之（旧 SELinux 域才跑得动 proot），不是漏更新
        // → 不关掉这条，lintVitalRelease 会把 release 拦死。
        disable += "ExpiredTargetSdkVersion"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions { jvmTarget = JvmTarget.JVM_17 }
}

// 与 :app 同一份稳定性配置（仓库根 compose_stability.conf）：把本模块里那些
// 「只读、但含 List/File/sealed 字段」的数据类强制判稳，让列表行/设置行能跳过重组。
// 用配置文件而不是 @Immutable 注解，是为了让这些模型保持纯 Kotlin、不必依赖 compose-runtime。
composeCompiler {
    stabilityConfigurationFiles.add(rootProject.layout.projectDirectory.file("compose_stability.conf"))
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
    implementation("org.tukaani:xz:1.10")        // 纯 Java XZ 解码器：装 Debian 的 .tar.xz rootfs（标准库无 XZ）
    implementation(project(":terminal-view"))   // Termux 真终端视图(含 terminal-emulator + libtermux.so pty)
    // 包管理 / 文件管理页
    implementation(libs.activity.compose)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.graphics)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons.extended)
    // 换页/展开收起的转场动画。material3 会传递带进来，但页面直接 import androidx.compose.animation.*，
    // 显式声明才不至于哪天上游换了传递依赖就编不过。
    implementation(libs.compose.animation)
    implementation(libs.coil.compose)           // 背景图
}
