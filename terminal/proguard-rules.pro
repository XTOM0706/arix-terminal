# :terminal 的 R8 规则
#
# 开 minify 的动机：APK 里 dex 占 18.7MB，其中 material-icons-extended 一家就贡献了
# 11450 个类（占全部 type 的 36%），而本模块自己的代码只有 758 个类。R8 一剪就是十几 MB。
#
# 但**不能裸开**——vendor 的 Termux 组件有 JNI 与反射入口，被剪掉是运行期才炸的那种。

# ── vendor：terminal-emulator / terminal-view ───────────────────────────────
# libtermux.so 通过 JNI 按名字回调 Java 侧（createSubprocess/waitFor 等），
# 方法名/签名一改就 UnsatisfiedLinkError；整包保留最省心，量也不大。
-keep class com.termux.** { *; }
-keepclasseswithmembernames class * {
    native <methods>;
}

# ── AIDL：主 App 靠签名级权限绑过来，Stub/Proxy 的内部结构不能动 ──────────────
-keep class com.arix.terminal.ITerminalService { *; }
-keep class com.arix.terminal.ITerminalService$* { *; }
-keep class com.arix.terminal.ITerminalCallback { *; }
-keep class com.arix.terminal.ITerminalCallback$* { *; }

# ── 清单里声明的组件（Activity/Service）由系统按类名反射实例化 ────────────────
-keep public class * extends android.app.Activity
-keep public class * extends android.app.Service

# ── 三方 ────────────────────────────────────────────────────────────────────
# XZ 解码器：走 SPI/反射选实现
-keep class org.tukaani.xz.** { *; }
# Coil / OkHttp 的常规静默项（只用本地图，但依赖仍在编译期存在）
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# 崩溃栈可读（行号保留，源文件名抹掉）
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
