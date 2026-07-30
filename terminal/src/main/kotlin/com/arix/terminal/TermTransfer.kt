package com.arix.terminal

import android.content.Context
import android.net.Uri
import android.os.Environment
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.coroutines.coroutineContext

/**
 * 终端的「导出 / 导入」—— 换手机、重装、或者从旧版（OnyxAI 时期）搬过来。
 *
 * ## 包格式
 * 一个普通 zip，内部结构：
 * ```
 * manifest.json                     格式版本 / 来源 / 时间 / 包含哪些环境
 * prefs/term_ui.json                设置（提示符、启动信息、字号、外观、光标、快捷命令…）
 * prefs/page_bg.json                背景图的调暗度等
 * assets/fetch/…                    启动信息的素材（用户选的图 / 字符画）
 * assets/backgrounds/…              各页背景图
 * assets/termux-style/…             colors.properties / font.ttf
 * assets/theme.json                 主题
 * envs/<envId>.tar.gz               可选：环境本体，复用 [BackupManager] 的 tar.gz
 * ```
 * prefs 存成 **JSON 而不是 Android 的 XML**：XML 是平台内部格式、不保证跨版本稳定，
 * 而且导入时要按类型逐个写回（`putString`/`putInt`/…），存 JSON 反而更直接、也方便做下面的改名迁移。
 *
 * ## 兼容 OnyxAI 旧版
 * 项目在 2026-07-28 从 OnyxAI 更名为 Arix，**applicationId 也换了**
 * （`com.onyxai.terminal` → `com.arix.terminal`），所以新旧是两个独立的 App：
 * 旧包的私有目录读不到，但**外置存储读得到** —— 旧版把备份/共享/背景/主题都写在
 * `/sdcard/OnyxAI/` 下，新版写 `/sdcard/Arix/`。
 *
 * 于是兼容分两条路：
 *  1. [scanLegacy] 直接扫 `/sdcard/OnyxAI/`，把旧版留在机器上的东西捞出来（旧包没有导出功能，
 *     只能这么捞）；
 *  2. [import] 遇到旧包时自动改名迁移（见 [migrateText] / [migrateGuestTree]）——
 *     路径里的包名、容器里的 `.onyxrc.sh` / `.onyx-env/` / `ONYX_FETCHED` / rc 标记块等等。
 *
 * 迁移是**只读旧的、写新的**，不动旧目录一个字节：万一迁移有问题，旧版数据还在原地。
 */
object TermTransfer {

    private const val TAG = "TermTransfer"
    private const val FORMAT = 1
    private const val BUF = 64 * 1024

    /** 导出包里要带的两份 prefs。名字是 Android 的 SharedPreferences 文件名，不带 .xml。 */
    private val PREFS_NAMES = listOf("term_ui", "page_bg")

    /** 旧版在外置存储上的根目录名。将来若再改名，往这里加一个就行。 */
    private val LEGACY_ROOTS = listOf("OnyxAI")
    private const val CURRENT_ROOT = "Arix"

    // ============================================================
    // 一、旧版数据探测
    // ============================================================
    /** 旧版留在外置存储上的东西。空 = 没找到旧版数据。 */
    data class Legacy(
        val root: File,
        val backups: List<File>,      // envId@时间戳.tar.gz
        val hasShared: Boolean,       // 共享目录（含启动信息素材）
        val hasBackgrounds: Boolean,
        val hasTheme: Boolean,
    ) {
        val isEmpty: Boolean get() = backups.isEmpty() && !hasShared && !hasBackgrounds && !hasTheme
    }

    /**
     * 扫外置存储上的旧版目录。
     *
     * ⚠️ 需要「管理所有文件」权限才读得到；没权限时静默返回 null，**不要**在这里弹权限申请——
     * 调用方（设置页）自己决定要不要引导用户去授权。
     */
    fun scanLegacy(): Legacy? {
        val ext = runCatching { Environment.getExternalStorageDirectory() }.getOrNull() ?: return null
        for (name in LEGACY_ROOTS) {
            val root = File(ext, name)
            if (!root.isDirectory) continue
            val backups = File(root, "backups").listFiles().orEmpty()
                .filter { it.isFile && it.name.endsWith(".tar.gz") }
                .sortedByDescending { it.lastModified() }
            val legacy = Legacy(
                root = root,
                backups = backups,
                hasShared = File(root, "shared").isDirectory,
                hasBackgrounds = File(root, "backgrounds").isDirectory,
                hasTheme = File(root, "theme.json").isFile,
            )
            if (!legacy.isEmpty) return legacy
        }
        return null
    }

    /**
     * 把旧版的**素材类**数据（共享目录 / 背景 / 主题）搬到新版对应位置。环境不在此列——
     * 环境是几百 MB 的 rootfs，走 [importLegacyBackup] 一个一个来，免得一次点下去卡几分钟。
     *
     * 已存在的文件**不覆盖**：用户可能已经在新版里设过一轮了，别让「导入旧数据」把新的冲掉。
     * @return null=成功；非 null=失败原因
     */
    suspend fun adoptLegacyAssets(
        legacy: Legacy,
        onLog: (String) -> Unit = {},
    ): String? = withContext(Dispatchers.IO) {
        val ext = Environment.getExternalStorageDirectory()
        val newRoot = File(ext, CURRENT_ROOT)
        try {
            var n = 0
            for (sub in listOf("shared", "backgrounds")) {
                val src = File(legacy.root, sub)
                if (!src.isDirectory) continue
                n += copyTreeNoOverwrite(src, File(newRoot, sub))
                coroutineContext.ensureActive()
            }
            val theme = File(legacy.root, "theme.json")
            val themeDest = File(newRoot, "theme.json")
            if (theme.isFile && !themeDest.isFile) {
                themeDest.parentFile?.mkdirs()
                themeDest.writeText(migrateText(theme.readText()))
                n++
            }
            // 旧的共享目录里可能还留着旧名的控制目录（.onyx-env），新版盯的是 .arix-env。
            // 控制目录是**运行时通信用的**，内容没有保存价值，搬过来反而会留下一个永远没人读的空目录。
            runCatching { File(newRoot, "shared/.onyx-env").deleteRecursively() }
            onLog(if (n > 0) "已接管旧版素材 $n 项" else "旧版素材已经都在了，没有需要搬的")
            null
        } catch (e: Exception) {
            Log.w(TAG, "接管旧版素材失败：${e.message}")
            "接管失败：${e.message ?: e.javaClass.simpleName}"
        }
    }

    /**
     * 导入一份旧版的环境备份（`/sdcard/OnyxAI/backups/<envId>@<时间>.tar.gz`）。
     * 格式与新版完全一致（tar.gz 本身没改过），差别只在**解出来的 rootfs 里全是旧名**，
     * 所以解完要跑一遍 [migrateGuestTree]。
     */
    suspend fun importLegacyBackup(
        ctx: Context,
        archive: File,
        envId: String,
        onProgress: (Float) -> Unit = {},
        onLog: (String) -> Unit = {},
    ): String? = withContext(Dispatchers.IO) {
        val err = BackupManager.restore(ctx, envId, archive, onProgress, onLog)
        if (err != null) return@withContext err
        val root = BackupManager.rootOf(ctx, envId) ?: return@withContext null
        onLog("正在把容器里的旧名迁移到新版…")
        val changed = migrateGuestTree(root, onLog)
        onLog(if (changed > 0) "迁移完成，改写 $changed 处" else "容器里没有需要迁移的旧名")
        null
    }

    // ============================================================
    // 二、导出
    // ============================================================
    /**
     * 导出到 SAF 选定的 uri。
     *
     * @param includeEnvs 要一并打包的环境 id；空 = 只导设置与素材（几百 KB，秒出）。
     *   带环境的话包会到几百 MB，导出时间以分钟计。
     */
    suspend fun export(
        ctx: Context,
        dest: Uri,
        includeEnvs: List<String>,
        nowMs: Long,
        onProgress: (Float) -> Unit = {},
        onLog: (String) -> Unit = {},
    ): String? = withContext(Dispatchers.IO) {
        try {
            val out = ctx.contentResolver.openOutputStream(dest)
                ?: return@withContext "打不开导出目标（存储权限？）"
            ZipOutputStream(out.buffered()).use { zip ->
                // ---- manifest ----
                val mf = JSONObject()
                    .put("format", FORMAT)
                    .put("app", "arix-terminal")
                    .put("origin", "arix")
                    .put("createdMs", nowMs)
                    .put("envs", org.json.JSONArray(includeEnvs))
                putEntry(zip, "manifest.json", mf.toString(2).toByteArray())

                // ---- prefs ----
                onLog("导出设置…")
                for (name in PREFS_NAMES) {
                    putEntry(zip, "prefs/$name.json", prefsToJson(ctx, name).toByteArray())
                }

                // ---- 素材 ----
                onLog("导出素材…")
                val ext = Environment.getExternalStorageDirectory()
                val newRoot = File(ext, CURRENT_ROOT)
                putTree(zip, File(newRoot, "shared/fetch"), "assets/fetch")
                putTree(zip, File(ctx.filesDir, "fetch"), "assets/fetch")
                putTree(zip, File(newRoot, "backgrounds"), "assets/backgrounds")
                putTree(zip, File(ctx.filesDir, "backgrounds"), "assets/backgrounds")
                putTree(zip, File(TerminalEnv.homeDir(ctx), ".termux"), "assets/termux-style")
                File(newRoot, "theme.json").takeIf { it.isFile }?.let {
                    putEntry(zip, "assets/theme.json", it.readBytes())
                }
                onProgress(if (includeEnvs.isEmpty()) 1f else 0.05f)

                // ---- 环境（可选，慢）----
                for ((i, envId) in includeEnvs.withIndex()) {
                    coroutineContext.ensureActive()
                    onLog("打包环境「${EnvRegistry.labelOf(ctx, envId)}」…")
                    val base = 0.05f + 0.95f * i / includeEnvs.size
                    val span = 0.95f / includeEnvs.size
                    // 复用现成的 tar.gz 备份：先落到 /sdcard 的备份目录，再塞进 zip，最后删掉临时那份。
                    // 直接流式 tar 进 zip 会更省一次落盘，但那样就得把 BackupManager 的打包逻辑
                    // 拆出来复制一遍 —— 宁可多写一次盘，也不要两份会各自漂移的 tar 实现。
                    val tar = BackupManager.backup(ctx, envId, nowMs + i, { p -> onProgress(base + span * p * 0.9f) }, onLog)
                    if (tar == null) { onLog("环境「$envId」打包失败，跳过"); continue }
                    tar.inputStream().use { ins -> putStream(zip, "envs/$envId.tar.gz", ins) }
                    runCatching { tar.delete() }
                    onProgress(base + span)
                }
            }
            onProgress(1f)
            null
        } catch (e: Exception) {
            Log.w(TAG, "导出失败：${e.message}")
            "导出失败：${e.message ?: e.javaClass.simpleName}"
        }
    }

    // ============================================================
    // 三、导入
    // ============================================================
    /**
     * 从 SAF 选定的 uri 导入。
     *
     * 会按包里实际有什么来做：只有设置就只恢复设置，带环境就连环境一起恢复。
     * 若 manifest 缺失或标着旧版来源，**所有文本内容都会过一遍 [migrateText] 改名**。
     */
    suspend fun import(
        ctx: Context,
        src: Uri,
        onProgress: (Float) -> Unit = {},
        onLog: (String) -> Unit = {},
    ): String? = withContext(Dispatchers.IO) {
        val staging = File(ctx.cacheDir, "import-${System.nanoTime()}")
        try {
            if (!staging.mkdirs()) return@withContext "建不了临时目录"
            val ins = ctx.contentResolver.openInputStream(src) ?: return@withContext "打不开这个文件"

            // ---- 先整包解到暂存区 ----
            // 不边解边应用：中途失败会留下「设置改了一半、环境没恢复」的残局。
            onLog("正在读取…")
            var entries = 0
            ZipInputStream(ins.buffered()).use { zip ->
                while (true) {
                    coroutineContext.ensureActive()
                    val e = zip.nextEntry ?: break
                    if (e.isDirectory) { zip.closeEntry(); continue }
                    val safe = safeEntryName(e.name) ?: run {
                        // zip slip：`../` 打头的条目能写到暂存区外面去。整条丢弃，不尝试修正。
                        Log.w(TAG, "跳过可疑条目：${e.name}")
                        zip.closeEntry(); continue
                    }
                    val f = File(staging, safe)
                    f.parentFile?.mkdirs()
                    f.outputStream().buffered().use { o -> zip.copyTo(o, BUF) }
                    zip.closeEntry()
                    entries++
                }
            }
            if (entries == 0) return@withContext "这个包是空的，或者不是导出文件"

            // ---- 判断来源，决定要不要改名迁移 ----
            val mfFile = File(staging, "manifest.json")
            val legacy = if (!mfFile.isFile) true else runCatching {
                JSONObject(mfFile.readText()).optString("origin", "onyx") != "arix"
            }.getOrDefault(true)
            if (legacy) onLog("识别为旧版（OnyxAI）导出，将自动迁移旧名")
            onProgress(0.1f)

            // ---- 设置 ----
            for (name in PREFS_NAMES) {
                val f = File(staging, "prefs/$name.json")
                if (!f.isFile) continue
                val text = f.readText().let { if (legacy) migrateText(it) else it }
                applyPrefs(ctx, name, text)
                onLog("已恢复设置：$name")
            }
            onProgress(0.2f)

            // ---- 素材 ----
            val ext = Environment.getExternalStorageDirectory()
            val newRoot = File(ext, CURRENT_ROOT)
            copyTree(File(staging, "assets/fetch"), File(newRoot, "shared/fetch"))
            copyTree(File(staging, "assets/backgrounds"), File(newRoot, "backgrounds"))
            copyTree(File(staging, "assets/termux-style"), File(TerminalEnv.homeDir(ctx), ".termux"))
            File(staging, "assets/theme.json").takeIf { it.isFile }?.let {
                val t = it.readText().let { s -> if (legacy) migrateText(s) else s }
                File(newRoot, "theme.json").also { d -> d.parentFile?.mkdirs() }.writeText(t)
            }
            onLog("已恢复素材")
            onProgress(0.3f)

            // ---- 环境 ----
            val envDir = File(staging, "envs")
            val tars = envDir.listFiles().orEmpty().filter { it.isFile && it.name.endsWith(".tar.gz") }
            for ((i, tar) in tars.withIndex()) {
                coroutineContext.ensureActive()
                val envId = tar.name.removeSuffix(".tar.gz")
                onLog("正在恢复环境「${EnvRegistry.labelOf(ctx, envId)}」…")
                val base = 0.3f + 0.7f * i / tars.size
                val span = 0.7f / tars.size
                val err = BackupManager.restore(ctx, envId, tar, { p -> onProgress(base + span * p * 0.9f) }, onLog)
                if (err != null) { onLog("环境「$envId」恢复失败：$err"); continue }
                if (legacy) {
                    BackupManager.rootOf(ctx, envId)?.let { root ->
                        val n = migrateGuestTree(root, onLog)
                        if (n > 0) onLog("「$envId」迁移旧名 $n 处")
                    }
                }
                onProgress(base + span)
            }
            onProgress(1f)
            onLog("导入完成。回终端会重开会话生效。")
            null
        } catch (e: Exception) {
            Log.w(TAG, "导入失败：${e.message}")
            "导入失败：${e.message ?: e.javaClass.simpleName}"
        } finally {
            runCatching { staging.deleteRecursively() }
        }
    }

    // ============================================================
    // 四、旧名迁移
    // ============================================================
    /**
     * 文本里的旧名改写。**顺序有讲究**：先长后短，否则 `com.onyxai.terminal` 会被
     * 后面那条 `onyx` 的规则先啃掉一半，变成四不像。
     */
    private val TEXT_RULES: List<Pair<String, String>> = listOf(
        "com.onyxai.terminal" to "com.arix.terminal",
        "com.onyxai.app" to "com.arix.app",
        "/OnyxAI/" to "/$CURRENT_ROOT/",
        "# >>> OnyxAI prompt >>>" to "# >>> Arix prompt >>>",
        "# <<< OnyxAI prompt <<<" to "# <<< Arix prompt <<<",
        "# >>> OnyxAI fetch >>>" to "# >>> Arix fetch >>>",
        "# <<< OnyxAI fetch <<<" to "# <<< Arix fetch <<<",
        ".onyx-logo.txt" to ".arix-logo.txt",
        ".onyxrc.sh" to ".arixrc.sh",
        ".onyx-env" to ".arix-env",
        "onyx-env" to "arix-env",
        "onyx-setup" to "arix-setup",
        "onyx-mirror" to "arix-mirror",
        "onyx_umount" to "arix_umount",
        "__onyx_" to "__arix_",
        "ONYX_FETCHED" to "ARIX_FETCHED",
        "ONYX_GREETED" to "ARIX_GREETED",
        "ONYX_TOKEN" to "ARIX_TOKEN",
        "ONYX_DIR" to "ARIX_DIR",
        "ONYX_MNT" to "ARIX_MNT",
        "01-onyx-fetch.sh" to "01-arix-fetch.sh",
    )

    /** 对一段文本套用全部改名规则。 */
    internal fun migrateText(s: String): String {
        var r = s
        for ((from, to) in TEXT_RULES) if (r.contains(from)) r = r.replace(from, to)
        return r
    }

    /** 容器里要改名的文件/目录（相对家目录或 rootfs 根）。 */
    private val FILE_RENAMES = listOf(
        ".onyxrc.sh" to ".arixrc.sh",
        ".onyx-logo.txt" to ".arix-logo.txt",
        "usr/local/bin/onyx-env" to "usr/local/bin/arix-env",
        "usr/local/bin/onyx-setup" to "usr/local/bin/arix-setup",
        "etc/profile.d/01-onyx-fetch.sh" to "etc/profile.d/01-arix-fetch.sh",
    )

    /** 内容需要改写的文件（相对 rootfs 根，逐个试，不存在就跳过）。 */
    private val TEXT_FILES = listOf(
        ".bashrc", ".bash_profile", ".zshrc", ".mkshrc", ".profile",
        ".arixrc.sh", ".config/fish/config.fish",
        "etc/profile.d/01-arix-fetch.sh",
        "usr/local/bin/arix-env", "usr/local/bin/arix-setup",
    )

    /**
     * 把一个已解开的容器里的旧名迁移成新名：先改文件名，再改内容。
     *
     * 只碰**我们自己写进去的那些文件**，不做全树扫描替换 —— 用户自己的脚本里如果恰好有
     * `onyx` 字样，那是他的内容，不该被我们改。
     *
     * @return 改动处数（文件重命名算 1，内容改写算 1）
     */
    private fun migrateGuestTree(root: File, onLog: (String) -> Unit): Int {
        if (!root.isDirectory) return 0
        var n = 0
        // 容器里家目录的位置：发行版是 /root，Termux 是 home/。两个都试。
        val homes = listOf(File(root, "root"), File(root, "home"), root).filter { it.isDirectory }

        for ((from, to) in FILE_RENAMES) {
            for (base in homes + listOf(root)) {
                val src = File(base, from)
                if (!src.exists()) continue
                val dst = File(base, to)
                dst.parentFile?.mkdirs()
                // 目标已存在说明新版已经写过一份了 —— 保留新的，旧的删掉，别互相覆盖。
                if (dst.exists()) runCatching { src.deleteRecursively() }
                else if (runCatching { src.renameTo(dst) }.getOrDefault(false)) n++
            }
        }
        // 控制目录：只是运行时通信用的，直接删，让新版重新建
        for (base in homes) runCatching { File(base, "shared/.onyx-env").deleteRecursively() }

        for (rel in TEXT_FILES) {
            for (base in homes + listOf(root)) {
                val f = File(base, rel)
                if (!f.isFile || f.length() > 1L * 1024 * 1024) continue
                val old = runCatching { f.readText() }.getOrNull() ?: continue
                val neu = migrateText(old)
                if (neu != old && runCatching { f.writeText(neu); true }.getOrDefault(false)) n++
            }
        }
        if (n > 0) onLog("容器内改名 $n 处")
        return n
    }

    // ============================================================
    // 五、零件
    // ============================================================
    /** SharedPreferences → JSON。带类型前缀，导入时才知道该调 putString 还是 putInt。 */
    private fun prefsToJson(ctx: Context, name: String): String {
        val sp = ctx.getSharedPreferences(name, Context.MODE_PRIVATE)
        val o = JSONObject()
        for ((k, v) in sp.all) {
            val cell = JSONObject()
            when (v) {
                is String -> cell.put("t", "s").put("v", v)
                is Int -> cell.put("t", "i").put("v", v)
                is Long -> cell.put("t", "l").put("v", v)
                is Float -> cell.put("t", "f").put("v", v.toDouble())
                is Boolean -> cell.put("t", "b").put("v", v)
                is Set<*> -> cell.put("t", "ss").put("v", org.json.JSONArray(v.map { it.toString() }))
                else -> continue   // 不认识的类型直接跳过，别让一个怪值毁掉整份导出
            }
            o.put(k, cell)
        }
        return o.toString(2)
    }

    /** JSON → SharedPreferences。**合并写入**，不清空：用户在新机器上已经设过的项不该被抹掉…… */
    private fun applyPrefs(ctx: Context, name: String, json: String) {
        val o = runCatching { JSONObject(json) }.getOrNull() ?: return
        val ed = ctx.getSharedPreferences(name, Context.MODE_PRIVATE).edit()
        for (k in o.keys()) {
            val cell = o.optJSONObject(k) ?: continue
            when (cell.optString("t")) {
                "s" -> ed.putString(k, cell.optString("v"))
                "i" -> ed.putInt(k, cell.optInt("v"))
                "l" -> ed.putLong(k, cell.optLong("v"))
                "f" -> ed.putFloat(k, cell.optDouble("v").toFloat())
                "b" -> ed.putBoolean(k, cell.optBoolean("v"))
                "ss" -> {
                    val arr = cell.optJSONArray("v") ?: continue
                    ed.putStringSet(k, (0 until arr.length()).map { arr.optString(it) }.toSet())
                }
            }
        }
        ed.apply()
    }

    private fun putEntry(zip: ZipOutputStream, name: String, bytes: ByteArray) {
        zip.putNextEntry(ZipEntry(name))
        zip.write(bytes)
        zip.closeEntry()
    }

    private fun putStream(zip: ZipOutputStream, name: String, ins: InputStream) {
        zip.putNextEntry(ZipEntry(name))
        ins.buffered().copyTo(zip, BUF)
        zip.closeEntry()
    }

    /** 把一棵目录塞进 zip 的某个前缀下。目录不存在就当没这回事。 */
    private fun putTree(zip: ZipOutputStream, dir: File, prefix: String) {
        if (!dir.isDirectory) return
        dir.walkTopDown().forEach { f ->
            if (!f.isFile) return@forEach
            if (FsUtil.isSymlink(f)) return@forEach   // 素材里不该有软链，有也别跟进去
            val rel = f.relativeTo(dir).invariantSeparatorsPath
            runCatching { f.inputStream().use { putStream(zip, "$prefix/$rel", it) } }
        }
    }

    private fun copyTree(from: File, to: File): Int = copyTree(from, to, overwrite = true)

    private fun copyTreeNoOverwrite(from: File, to: File): Int = copyTree(from, to, overwrite = false)

    private fun copyTree(from: File, to: File, overwrite: Boolean): Int {
        if (!from.isDirectory) return 0
        var n = 0
        from.walkTopDown().forEach { f ->
            if (!f.isFile) return@forEach
            val dest = File(to, f.relativeTo(from).path)
            if (!overwrite && dest.exists()) return@forEach
            dest.parentFile?.mkdirs()
            if (runCatching { f.copyTo(dest, overwrite = true); true }.getOrDefault(false)) n++
        }
        return n
    }

    /**
     * zip 条目名消毒：挡 zip slip。
     * 绝对路径、`..` 段、盘符一律拒收（返回 null 让调用方整条丢弃），不做「尽力修正」——
     * 修正过的路径依然可能落在意料之外的地方。
     */
    private fun safeEntryName(raw: String): String? {
        val n = raw.replace('\\', '/')
        if (n.isBlank() || n.startsWith("/") || n.contains(':')) return null
        if (n.split('/').any { it == ".." }) return null
        return n
    }

    /** 导出文件的建议名。 */
    fun suggestName(withEnvs: Boolean, nowMs: Long): String {
        val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US)
            .format(java.util.Date(nowMs))
        return if (withEnvs) "arix-terminal-full-$stamp.zip" else "arix-terminal-settings-$stamp.zip"
    }

    fun human(bytes: Long): String = BackupManager.human(bytes)
}
