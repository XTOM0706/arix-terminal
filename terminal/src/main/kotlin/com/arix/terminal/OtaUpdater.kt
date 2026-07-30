package com.arix.terminal

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.net.Uri
import android.os.Build
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * 应用内更新（OTA）。
 *
 * 版本信息来自 **GitHub Releases**，本 App 自己不维护任何更新服务器 ——
 * 发新版 = 打个 tag、传个 APK，用户这边就能收到，没有第二处要同步的地方。
 *
 * ## 发版约定（改这里之前先想清楚，用户装着的旧版按的是这套规则）
 *  - tag 形如 `v1.0` / `v1.2.3`：**去掉开头的 v 之后按点分段比数字**，与本机 versionName 比。
 *  - 资产里第一个 `.apk` 就是安装包，名字随便取。
 *  - 先行版（prerelease）默认也收 —— 现在发的就是先行版；用户可以在设置里关掉。
 *
 * ## 为什么可以放心走国内镜像
 * GitHub 直连在国内常常很慢甚至连不上，所以下载会依次尝试几个公共代理。代理是第三方的、
 * 理论上能掉包，但**装之前会校验下载包的签名证书与本 App 是否一致**（[signedLikeSelf]，
 * 取不到证书一律判否），签名对不上就直接丢弃。所以镜像只影响「下得下来吗」，不影响「装的是不是我们的包」。
 *
 * 不做静默安装：那需要系统签名。这里只负责下好、验签、把包交给系统安装器。
 */
object OtaUpdater {

    private const val REPO = "XTOM0706/arix-terminal"
    private const val API = "https://api.github.com/repos/$REPO/releases?per_page=10"

    /** 发布页，给「手动去看看」用。 */
    const val RELEASES_PAGE = "https://github.com/$REPO/releases"

    private const val UI_PREFS = "term_ui"
    private const val KEY_AUTO = "ota_auto_check"
    private const val KEY_PRERELEASE = "ota_accept_prerelease"
    private const val KEY_LAST_CHECK = "ota_last_check"
    private const val KEY_SKIPPED = "ota_skipped_version"

    /** 自动检查的最小间隔：一天一次够了，更频繁只是白白耗流量和 GitHub 的匿名额度（60 次/小时/IP）。 */
    private const val AUTO_INTERVAL_MS = 24L * 60 * 60 * 1000

    /** 下载超时：安装包十几 MB，慢网下给宽一点，但别无限等。 */
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 60_000

    /** 安装包体积上限，挡住「下到一个几百 MB 的东西把存储塞满」。 */
    private const val MAX_APK_BYTES = 200L * 1024 * 1024

    /**
     * 下载镜像。**顺序即优先级**：先直连（最可信也最快，如果通的话），不行再依次试公共代理。
     * 代理挂了/换域名了不影响功能，只是回落到下一个；全挂就报错，用户还能点「去发布页」手动下。
     */
    private val MIRRORS: List<(String) -> String> = listOf(
        { url -> url },
        { url -> "https://ghproxy.net/$url" },
        { url -> "https://gh-proxy.com/$url" },
        { url -> url.replace("https://github.com/", "https://hub.gitmirror.com/https://github.com/") },
    )

    // ============================================================
    // 设置
    // ============================================================
    private fun prefs(ctx: Context) = ctx.getSharedPreferences(UI_PREFS, Context.MODE_PRIVATE)

    fun autoCheckEnabled(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_AUTO, true)
    fun setAutoCheck(ctx: Context, on: Boolean) { prefs(ctx).edit().putBoolean(KEY_AUTO, on).apply() }

    fun acceptPrerelease(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_PRERELEASE, true)
    fun setAcceptPrerelease(ctx: Context, on: Boolean) { prefs(ctx).edit().putBoolean(KEY_PRERELEASE, on).apply() }

    /** 用户点了「跳过这个版本」之后，就别再为它打扰他，直到出更新的版本。 */
    fun skipVersion(ctx: Context, version: String) { prefs(ctx).edit().putString(KEY_SKIPPED, version).apply() }
    private fun skippedVersion(ctx: Context): String? = prefs(ctx).getString(KEY_SKIPPED, null)

    /** 距上次自动检查是否已经够久。手动点「检查更新」不受它限制。 */
    fun dueForAutoCheck(ctx: Context, now: Long): Boolean {
        if (!autoCheckEnabled(ctx)) return false
        val last = prefs(ctx).getLong(KEY_LAST_CHECK, 0L)
        return now - last >= AUTO_INTERVAL_MS
    }

    private fun markChecked(ctx: Context, now: Long) { prefs(ctx).edit().putLong(KEY_LAST_CHECK, now).apply() }

    // ============================================================
    // 本机版本
    // ============================================================

    /**
     * 本机版本名。走 PackageManager 而不是 BuildConfig —— 后者要在 build.gradle 里额外打开
     * `buildFeatures { buildConfig = true }`（AGP 8 默认关），为一个字符串不值当。
     */
    fun currentVersion(ctx: Context): String = runCatching {
        @Suppress("DEPRECATION")
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "0"
    }.getOrDefault("0")

    // ============================================================
    // 检查
    // ============================================================

    data class Release(
        val version: String,        // 去掉 v 的 tag，如 "1.1"
        val title: String,
        val notes: String,
        val apkUrl: String,
        val apkSize: Long,
        val prerelease: Boolean,
        val pageUrl: String,
    )

    sealed interface CheckResult {
        data object UpToDate : CheckResult
        data class Available(val release: Release) : CheckResult
        data class Failed(val reason: String) : CheckResult
    }

    /**
     * 查有没有新版。[silent] 用于自动检查：被用户「跳过」的版本不再返回。
     * 网络失败一律返回 [CheckResult.Failed]，绝不抛给调用方 —— 检查更新失败不该影响任何别的功能。
     */
    suspend fun check(ctx: Context, silent: Boolean, now: Long): CheckResult = withContext(Dispatchers.IO) {
        val body = try {
            httpGet(API)
        } catch (c: CancellationException) {
            throw c
        } catch (e: Exception) {
            return@withContext CheckResult.Failed("连不上 GitHub：${e.message ?: "网络错误"}")
        }
        markChecked(ctx, now)

        val newest = try {
            parseNewest(body, acceptPrerelease(ctx))
        } catch (e: Exception) {
            return@withContext CheckResult.Failed("看不懂发布信息：${e.message}")
        } ?: return@withContext CheckResult.Failed("发布页上还没有可用的安装包")

        if (compareVersion(newest.version, currentVersion(ctx)) <= 0) return@withContext CheckResult.UpToDate
        if (silent && newest.version == skippedVersion(ctx)) return@withContext CheckResult.UpToDate
        CheckResult.Available(newest)
    }

    /** 挑出**版本号最大**的那个（而不是列表第一个 —— GitHub 按发布时间排，补发旧版会插到前面）。 */
    private fun parseNewest(json: String, allowPrerelease: Boolean): Release? {
        val arr = JSONArray(json)
        var best: Release? = null
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optBoolean("draft")) continue
            val pre = o.optBoolean("prerelease")
            if (pre && !allowPrerelease) continue
            val version = o.optString("tag_name").trim().removePrefix("v").removePrefix("V")
            if (version.isBlank()) continue
            val assets = o.optJSONArray("assets") ?: continue
            var url = ""; var size = 0L
            for (j in 0 until assets.length()) {
                val a = assets.optJSONObject(j) ?: continue
                if (a.optString("name").endsWith(".apk", ignoreCase = true)) {
                    url = a.optString("browser_download_url"); size = a.optLong("size"); break
                }
            }
            if (url.isBlank()) continue
            val rel = Release(
                version = version,
                title = o.optString("name").ifBlank { "v$version" },
                notes = o.optString("body"),
                apkUrl = url,
                apkSize = size,
                prerelease = pre,
                pageUrl = o.optString("html_url").ifBlank { RELEASES_PAGE },
            )
            if (best == null || compareVersion(rel.version, best!!.version) > 0) best = rel
        }
        return best
    }

    /**
     * 版本号比较：按点分段比数字，段数不同时短的补 0（`1.2` == `1.2.0`）。
     * 非数字段一律当 0 —— 宁可判成「不是更新」也不要把用户推去装一个来路不明的 tag。
     */
    internal fun compareVersion(a: String, b: String): Int {
        val x = a.split('.'); val y = b.split('.')
        for (i in 0 until maxOf(x.size, y.size)) {
            val p = x.getOrNull(i)?.trim()?.toIntOrNull() ?: 0
            val q = y.getOrNull(i)?.trim()?.toIntOrNull() ?: 0
            if (p != q) return p.compareTo(q)
        }
        return 0
    }

    // ============================================================
    // 下载与安装
    // ============================================================

    /** 安卓 8+ 装未知来源要用户单独授权本 App「安装未知应用」。 */
    fun canRequestInstall(ctx: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.packageManager.canRequestPackageInstalls() else true

    fun openInstallPermission(ctx: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        runCatching {
            ctx.startActivity(
                Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)
                    .setData(Uri.parse("package:${ctx.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }

    /** 下载目录：cacheDir 下单开一间，FileProvider 只暴露这一间（见 res/xml/file_paths.xml）。 */
    private fun otaDir(ctx: Context): File = File(ctx.cacheDir, "ota").apply { mkdirs() }

    /**
     * 下载 → 验签 → 唤起系统安装器。返回 null 表示已交给安装器，非 null 是给人看的失败原因。
     * [onProgress] 给 0..1；拿不到 Content-Length 时给 -1（不确定进度）。
     */
    suspend fun downloadAndInstall(
        ctx: Context,
        rel: Release,
        onProgress: (Float) -> Unit = {},
    ): String? = withContext(Dispatchers.IO) {
        if (!canRequestInstall(ctx)) return@withContext "还没允许本应用安装未知来源的应用，请先去授权。"

        val out = File(otaDir(ctx), "arix-terminal-${rel.version}.apk")
        runCatching { out.delete() }

        var lastError = "下载失败"
        var ok = false
        for (mirror in MIRRORS) {
            ensureActive()
            val url = runCatching { mirror(rel.apkUrl) }.getOrNull() ?: continue
            val err = runCatching { downloadTo(url, out, rel.apkSize, onProgress) }
                .fold({ null }, { if (it is CancellationException) throw it else it.message ?: it.toString() })
            if (err == null) { ok = true; break }
            lastError = err
            runCatching { out.delete() }
        }
        if (!ok) return@withContext "$lastError（几个下载源都没成功，可以去发布页手动下）"

        // ⭐ 装之前必须验签：镜像是第三方的，这一步是「下得下来」与「装的是不是我们的包」之间唯一的闸门。
        if (!signedLikeSelf(ctx, out)) {
            runCatching { out.delete() }
            return@withContext "安装包的签名与当前应用不一致，已丢弃（下载源可能被篡改）。请去发布页手动下载。"
        }
        launchInstaller(ctx, out)
    }

    private fun downloadTo(url: String, out: File, expectSize: Long, onProgress: (Float) -> Unit) {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "arix-terminal")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw IllegalStateException("HTTP $code")
            val total = conn.contentLengthLong.takeIf { it > 0 } ?: expectSize
            if (total > MAX_APK_BYTES) throw IllegalStateException("安装包过大（${total / 1048576}MB）")
            var done = 0L
            conn.inputStream.use { ins ->
                out.outputStream().use { os ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = ins.read(buf)
                        if (n < 0) break
                        os.write(buf, 0, n)
                        done += n
                        // 边下边卡上限：不然对方给个假的 Content-Length 照样能把存储写满
                        if (done > MAX_APK_BYTES) throw IllegalStateException("安装包过大")
                        onProgress(if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else -1f)
                    }
                }
            }
            if (total > 0 && done != total) throw IllegalStateException("下载不完整（$done/$total）")
        } finally {
            runCatching { conn.disconnect() }
        }
    }

    private fun httpGet(url: String): String {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = CONNECT_TIMEOUT_MS
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "arix-terminal")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw IllegalStateException("HTTP $code")
            return conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            runCatching { conn.disconnect() }
        }
    }

    /**
     * 下载的 APK 是否与本 App 同签名。**任一侧取不到证书都判否**（fail-closed）——
     * 「验不了」和「验过了」绝不能当成一回事。
     */
    private fun signedLikeSelf(ctx: Context, apk: File): Boolean = runCatching {
        val pm = ctx.packageManager
        @Suppress("DEPRECATION")
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P)
            PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
        val self = certDigests(pm.getPackageInfo(ctx.packageName, flags))
        val downloaded = certDigests(pm.getPackageArchiveInfo(apk.absolutePath, flags))
        self.isNotEmpty() && downloaded.isNotEmpty() && self == downloaded
    }.getOrDefault(false)

    private fun certDigests(info: PackageInfo?): Set<String> {
        if (info == null) return emptySet()
        @Suppress("DEPRECATION")
        val sigs: Array<Signature>? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.signingInfo?.let { if (it.hasMultipleSigners()) it.apkContentsSigners else it.signingCertificateHistory }
        } else info.signatures
        if (sigs.isNullOrEmpty()) return emptySet()
        val md = MessageDigest.getInstance("SHA-256")
        return sigs.mapNotNull {
            runCatching { md.digest(it.toByteArray()).joinToString("") { b -> "%02x".format(b) } }.getOrNull()
        }.toSet()
    }

    private suspend fun launchInstaller(ctx: Context, apk: File): String? {
        val uri = try {
            FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", apk)
        } catch (e: Exception) {
            return "生成安装链接失败：${e.message}"
        }
        return withContext(Dispatchers.Main) {
            runCatching {
                ctx.startActivity(
                    Intent(Intent.ACTION_VIEW)
                        .setDataAndType(uri, "application/vnd.android.package-archive")
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }.exceptionOrNull()?.let { "唤起安装器失败：${it.message}" }
        }
    }

    // ============================================================
    // 主动告知：查到新版就发一条通知
    // ============================================================

    private const val CHANNEL_ID = "arix_terminal_ota"
    private const val NOTIF_ID = 4712

    /**
     * 开 App 时顺手查一次，**有新版就发通知**，没有就什么都不做。
     *
     * 为什么是「开 App 时查」而不是后台定时任务：定时任务要么拉 WorkManager 进来（多一个依赖、
     * 多几百 KB），要么自己起闹钟（省电策略下本来就不保证准时）。而终端这类工具 App，
     * 「下次打开时告诉你」已经足够及时 —— 用不到的时候本来也不需要知道有更新。
     *
     * 节流由 [dueForAutoCheck] 管（一天一次）；用户「跳过」过的版本不会再打扰。
     * 全程静默失败：查更新出问题绝不能影响终端本身。
     */
    suspend fun notifyIfUpdate(ctx: Context, now: Long) {
        if (!dueForAutoCheck(ctx, now)) return
        val r = runCatching { check(ctx, silent = true, now = now) }.getOrNull() ?: return
        val rel = (r as? CheckResult.Available)?.release ?: return
        postUpdateNotification(ctx, rel)
    }

    private fun postUpdateNotification(ctx: Context, rel: Release) {
        runCatching {
            val nm = ctx.getSystemService(android.app.NotificationManager::class.java) ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm.getNotificationChannel(CHANNEL_ID) == null) {
                // DEFAULT 而不是 LOW：这条是要让人看见的（不然「主动告知」就没意义了），
                // 但不给声音提示等级以上的打扰——更新不是紧急事。
                nm.createNotificationChannel(
                    android.app.NotificationChannel(CHANNEL_ID, "更新提醒", android.app.NotificationManager.IMPORTANCE_DEFAULT).apply {
                        description = "有新版本时提醒一次"
                        setShowBadge(true)
                    },
                )
            }
            val open = android.app.PendingIntent.getActivity(
                ctx, 0,
                Intent(ctx, AboutActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M)
                    android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
                else android.app.PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val b = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                android.app.Notification.Builder(ctx, CHANNEL_ID)
            else @Suppress("DEPRECATION") android.app.Notification.Builder(ctx)

            val summary = rel.notes.lineSequence().firstOrNull { it.isNotBlank() }?.take(80).orEmpty()
            nm.notify(
                NOTIF_ID,
                b.setContentTitle("Arix 终端有新版本 ${rel.version}" + if (rel.prerelease) "（先行版）" else "")
                    .setContentText(summary.ifBlank { "点开查看并更新" })
                    .setStyle(android.app.Notification.BigTextStyle().bigText(rel.notes.take(400)))
                    .setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setContentIntent(open)
                    .setAutoCancel(true)
                    .build(),
            )
        }
    }

    /** 用户已经看到/处理过了就把通知撤掉，别一直挂在通知栏。 */
    fun cancelNotification(ctx: Context) {
        runCatching {
            ctx.getSystemService(android.app.NotificationManager::class.java)?.cancel(NOTIF_ID)
        }
    }

    /** 清掉下载缓存（装完了/放弃了都可以调；失败不影响任何事）。 */
    fun clearCache(ctx: Context) {
        runCatching { otaDir(ctx).listFiles()?.forEach { it.delete() } }
    }

    fun openReleasesPage(ctx: Context) {
        runCatching {
            ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(RELEASES_PAGE)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
}
