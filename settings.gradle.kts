pluginManagement {
    repositories {
        maven { url = uri("https://maven.aliyun.com/repository/public") }
        maven { url = uri("https://maven.aliyun.com/repository/google") }
        maven { url = uri("https://maven.aliyun.com/repository/gradle-plugin") }
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        maven { url = uri("https://maven.aliyun.com/repository/public") }
        maven { url = uri("https://maven.aliyun.com/repository/google") }
        google()
    }
}

rootProject.name = "ArixTerminal"

// 三个模块的依赖关系：:terminal → :terminal-view → :terminal-emulator，
// 对外不依赖任何其它模块，所以能从 Arix 主仓完整拆出来独立构建。
include(":terminal")
include(":terminal-emulator")   // vendored Termux 终端组件(Apache-2.0)，见 NOTICE
include(":terminal-view")       // 同上
