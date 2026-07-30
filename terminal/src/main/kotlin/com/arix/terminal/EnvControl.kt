package com.arix.terminal

import android.content.Context
import android.os.FileObserver
import android.system.Os
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Phase C —— 终端里敲 `arix-env` 就能切换/管理「跑在后面的运行环境」。
 *
 * guest 命令（[assets/arix-env.sh]）与本类通过 **共享目录** 通信——就是 [TerminalEnv.GUEST_SHARED]
 * 那个「宿主 /sdcard/Arix/shared ↔ guest ~/shared 同一份文件」的天然通道，省得再为跨界通信另发明一套：
 *
 *   宿主侧目录：`sharedHostDir()/.arix-env/`（guest 侧即 `~/shared/.arix-env/`，两边同一份）
 *     · `state`    —— **宿主写、guest 读**：每行 `env<TAB>id<TAB>label<TAB>status<TAB>act`，
 *                     status ∈ installed|available|notavailable，act ∈ active|-。供 `arix-env list/current`。
 *     · `request`  —— **guest 写、宿主读**：一行 `use <id>` / `install <id>` / `remove <id>`；宿主消费后清空。
 *     · `progress` —— **宿主写、guest 读**：最近一次装/删/切的中文状态文字，供 `arix-env list` 末尾展示。
 *
 * 机制：[FileObserver] 盯住 `.arix-env` 目录的 `request` 文件（guest `printf > request` 会触发 CLOSE_WRITE），
 * 收到就在 [scope] 里串行处理（[Mutex]）。`use` → [EnvRegistry.setActiveEnv] + 回调宿主重起交互会话（切根才生效）；
 * `install`/`remove` → [DistroInstaller.install] / [EnvRegistry.removeDistro]，进度写回 `progress`。
 *
 * 铁律：suspend 路径 `catch` 先重抛 [CancellationException]；[FileObserver] 在 [stop] 注销别泄漏；
 * 共享目录没存储权限（[controlDir] 返回 null）时整套功能静默不可用，绝不崩。
 */
class EnvControl(
    private val ctx: Context,
    private val scope: CoroutineScope,
    /** guest 请求切换（或删掉当前环境回落 Termux）后，回主线程重起交互会话使其生效。 */
    private val onActiveEnvChanged: (String) -> Unit,
) {
    private companion object {
        const val TAG = "EnvControl"
        const val DIR_NAME = ".arix-env"
        const val STATE_NAME = "state"
        const val REQUEST_NAME = "request"
        const val PROGRESS_NAME = "progress"
        const val SCRIPT_ASSET = "arix-env.sh"
        const val SCRIPT_NAME = "arix-env"
        const val SCRIPT_VERSION_TAG = "arix-env v1"   // 幂等标记：装过就跳过

        /** 脚本里等待被替换成真令牌的占位串（见 assets/arix-env.sh）。 */
        private const val TOKEN_PLACEHOLDER = "__ARIX_TOKEN__"
        private const val KEY_TOKEN = "env_control_token"
        private const val PREFS = "term_ui"            // 与 TerminalEnv / TermActivity 同一份
        const val MODE_0755 = 493
        const val TAB = "\t"
    }

    /** 串行化请求处理：装 rootfs 是长任务，期间又来请求也排队，别并发踩同一份 state。 */
    private val mutex = Mutex()
    private var observer: FileObserver? = null

    // ============================================================
    // 生命周期：start / stop（由 TermActivity onCreate / onDestroy 调）
    // ============================================================
    fun start() {
        val dir = controlDir() ?: return   // 没存储权限 → 功能静默不可用
        scope.launch {
            writeStateSafe()
            // 冷启动时可能已有一条积压的 request（上次没处理完就退了），先扫一遍
            processRequest()
        }
        startObserver(dir)
    }

    fun stop() {
        try { observer?.stopWatching() } catch (_: Exception) {}
        observer = null
    }

    /** 前台回来时刷一次 state（用户可能刚在图形「运行环境」页装/切过）。 */
    fun refreshState() {
        scope.launch { writeStateSafe() }
    }

    @Suppress("DEPRECATION")   // File 版构造器要 API 29；本模块 targetSdk 28，用 String 版
    private fun startObserver(dir: File) {
        // **不能听 CREATE**：guest 侧 `printf > request` 先触发 CREATE 再写内容，
        // CREATE 那次读到的是空文件、而且会把它 delete 掉，随后真正的 CLOSE_WRITE 就找不到文件了
        // —— 表现为 `arix-env use/install` 偶发无反应。只认写完（CLOSE_WRITE）和整体移入（MOVED_TO）。
        val mask = FileObserver.CLOSE_WRITE or FileObserver.MOVED_TO
        observer = object : FileObserver(dir.absolutePath, mask) {
            override fun onEvent(event: Int, path: String?) {
                if (path == REQUEST_NAME) scope.launch { processRequest() }
            }
        }.also { it.startWatching() }
    }

    // ============================================================
    // arix-env 脚本装入 guest（幂等）—— 首次 / 切换后由 TermActivity 在起会话前调
    // ============================================================
    /**
     * 把 `arix-env` 脚本写进**当前激活环境**的 PATH 并 chmod +x：
     *  · Termux → `$PREFIX/bin/arix-env`（宿主 `TerminalEnv.prefixDir/bin`）
     *  · 发行版 → guest `/usr/local/bin/arix-env`（宿主 `distroRootfs/usr/local/bin`）
     * 已是本版本就跳过（读首段判 [SCRIPT_VERSION_TAG]）。环境还没装好（目录不在）就跳过，等它装好再说。
     */
    suspend fun ensureScriptForActive() = withContext(Dispatchers.IO) {
        try {
            val active = EnvRegistry.activeEnv(ctx)
            val target: File? = when (active) {
                EnvRegistry.TERMUX ->
                    File(TerminalEnv.prefixDir(ctx), "bin").takeIf { it.isDirectory }?.let { File(it, SCRIPT_NAME) }
                // 系统终端没有 rootfs：脚本就放家目录，PATH 里已经带上它（见 TerminalEnv.buildSystemEnv）
                EnvRegistry.SYSTEM -> File(TerminalEnv.systemHome(ctx), SCRIPT_NAME)
                else -> EnvRegistry.distroRootfs(ctx, active).takeIf { it.isDirectory }?.let { root ->
                    File(root, "usr/local/bin").apply { mkdirs() }.let { File(it, SCRIPT_NAME) }
                }
            }
            target?.let { writeScriptIfNeeded(it) }
        } catch (c: CancellationException) {
            throw c
        } catch (e: Exception) {
            Log.w(TAG, "装 arix-env 脚本失败：${e.message}")
        }
    }

    private fun writeScriptIfNeeded(dest: File) {
        try {
            val token = token()
            if (dest.isFile && dest.length() < 65536) {
                val cur = dest.readText(Charsets.UTF_8)
                if (cur.contains(SCRIPT_VERSION_TAG) && cur.contains(token)) return   // 已装本版本且令牌是新的
            }
            dest.parentFile?.mkdirs()
            // 令牌替换进脚本正文：脚本本体在容器 rootfs 里（App 私有目录），第三方 App 读不到，
            // 于是也伪造不出带正确令牌的请求。见 processRequest 的校验。
            val body = ctx.assets.open(SCRIPT_ASSET).use { it.readBytes() }
                .toString(Charsets.UTF_8)
                .replace(TOKEN_PLACEHOLDER, token)
            dest.writeText(body, Charsets.UTF_8)
            runCatching { Os.chmod(dest.absolutePath, MODE_0755) }
        } catch (e: Exception) {
            Log.w(TAG, "写 arix-env 到 ${dest.absolutePath} 失败：${e.message}")
        }
    }

    /**
     * 控制通道令牌。存在 App 私有 prefs，进程间稳定；只会出现在
     *  ① 私有 prefs ② 容器 rootfs 里的脚本正文（也在私有目录）
     * 这两个地方，都不是外部存储 —— 所以能读到它就等于已经在容器里了。
     */
    private fun token(): String {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        sp.getString(KEY_TOKEN, null)?.takeIf { it.length >= 24 }?.let { return it }
        val bytes = ByteArray(24).also { java.security.SecureRandom().nextBytes(it) }
        val t = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP or android.util.Base64.URL_SAFE)
        sp.edit().putString(KEY_TOKEN, t).apply()
        return t
    }

    // ============================================================
    // 请求处理
    // ============================================================
    private suspend fun processRequest() = mutex.withLock {
        val reqFile = fileIn(REQUEST_NAME) ?: return
        val line = withContext(Dispatchers.IO) {
            try {
                if (!reqFile.isFile) return@withContext null
                val t = reqFile.readText(Charsets.UTF_8).trim()
                reqFile.delete()   // 消费掉，别重复处理
                t
            } catch (e: Exception) {
                Log.w(TAG, "读 request 失败：${e.message}"); null
            }
        } ?: return
        if (line.isEmpty()) return

        // 首字段是令牌。控制目录在 /sdcard（targetSdk 28 走 legacy 存储），任何有存储权限的
        // 第三方 App 都能往里写，而 remove 会删掉用户整个容器、install 会联网下几百 MB。
        // 令牌只存在于 App 私有 prefs 和容器 rootfs 里的脚本正文，外面拿不到。
        val parts = line.split(Regex("\\s+"), limit = 3)
        if (parts.size < 2 || parts[0] != token()) {
            Log.w(TAG, "丢弃来源不明的 request（令牌不符）")
            writeProgressSafe("请求被拒绝：来源校验失败（请重开一次终端让 arix-env 更新）")
            return
        }
        val verb = parts[1].lowercase()
        val arg = parts.getOrNull(2)?.trim()?.takeIf { it.isNotEmpty() }
        when (verb) {
            "use", "switch" -> handleUse(arg)
            "install", "add" -> handleInstall(arg)
            "remove", "rm", "del", "uninstall" -> handleRemove(arg)
            else -> writeProgressSafe("未知请求：$line")
        }
    }

    private suspend fun handleUse(id: String?) {
        id ?: return
        val valid = id == EnvRegistry.TERMUX || id == EnvRegistry.SYSTEM ||
            (EnvRegistry.spec(ctx, id) != null && EnvRegistry.isDistroInstalled(ctx, id))
        if (!valid) {
            writeProgressSafe("无法切换到「$id」：未安装或不存在（先 arix-env install $id）")
            return
        }
        if (EnvRegistry.activeEnv(ctx) == id) {
            writeProgressSafe("已经是当前环境：$id")
            writeStateSafe()
            return
        }
        EnvRegistry.setActiveEnv(ctx, id)
        writeStateSafe()
        writeProgressSafe("已切换到 ${EnvRegistry.labelOf(ctx, id)}，正在重开会话…")
        onActiveEnvChanged(id)   // scope 是主线程调度器，直接回宿主重起会话
    }

    private suspend fun handleInstall(id: String?) {
        id ?: return
        val spec = EnvRegistry.spec(ctx, id)
        if (spec == null || !EnvRegistry.installable(spec)) {
            writeProgressSafe("无法安装「$id」：不存在或暂无下载源")
            return
        }
        if (EnvRegistry.isDistroInstalled(ctx, id)) {
            writeProgressSafe("「${spec.label}」已安装，可直接 arix-env use $id")
            writeStateSafe()
            return
        }
        try {
            writeProgressSafe("正在安装 ${spec.label} …")
            var lastPct = -2
            var stage = ""
            val err = DistroInstaller.install(
                ctx, spec,
                onProgress = { p ->
                    val pct = if (p >= 0f) (p * 100).toInt() else -1
                    if (pct != lastPct) {
                        lastPct = pct
                        writeProgress(
                            if (pct >= 0) "正在安装 ${spec.label}  $pct%  $stage"
                            else "正在安装 ${spec.label}  $stage"
                        )
                    }
                },
                onLog = { s -> stage = s },
            )
            if (err == null) {
                // 套餐脚本：首次进入该环境时自动跑（终端里装的默认给「精简」，够用又不至于等太久）
                DistroProvision.writeProvision(ctx, spec, EnvRegistry.flavorOf(ctx, id).takeIf { it != Flavor.NONE } ?: Flavor.MINIMAL)
            }
            writeProgress(if (err == null) "${spec.label} 安装完成，可 arix-env use $id" else "安装失败：$err")
        } catch (c: CancellationException) {
            throw c
        } catch (e: Exception) {
            writeProgress("安装失败：${e.message ?: e.toString()}")
        } finally {
            writeStateSafe()
        }
    }

    private suspend fun handleRemove(id: String?) {
        id ?: return
        val spec = EnvRegistry.spec(ctx, id)
        if (spec == null) { writeProgressSafe("未知环境：$id"); return }
        if (!EnvRegistry.isDistroInstalled(ctx, id)) {
            writeProgressSafe("「${spec.label}」本就未安装")
            writeStateSafe()
            return
        }
        val wasActive = EnvRegistry.activeEnv(ctx) == id
        withContext(Dispatchers.IO) { EnvRegistry.removeDistro(ctx, id) }
        writeProgressSafe("已删除 ${spec.label}")
        writeStateSafe()
        // removeDistro 会把「删掉的正是当前环境」回落到 Termux —— 那就得重起会话把根换回去
        if (wasActive) onActiveEnvChanged(EnvRegistry.TERMUX)
    }

    // ============================================================
    // state / progress 读写
    // ============================================================
    /** 每行 `env<TAB>id<TAB>label<TAB>status<TAB>act`。guest 的 arix-env list/current 解析它。 */
    private fun buildStateText(): String {
        val active = EnvRegistry.activeEnv(ctx)
        val sb = StringBuilder()
        fun row(id: String, label: String, status: String) {
            sb.append("env").append(TAB).append(id).append(TAB).append(label)
                .append(TAB).append(status).append(TAB)
                .append(if (active == id) "active" else "-").append('\n')
        }
        row(EnvRegistry.TERMUX, "Termux（内置）", "installed")
        row(EnvRegistry.SYSTEM, EnvRegistry.SYSTEM_LABEL, "installed")
        for (spec in EnvRegistry.all(ctx)) {
            val status = when {
                EnvRegistry.isDistroInstalled(ctx, spec.id) -> "installed"
                EnvRegistry.installable(spec) -> "available"
                else -> "notavailable"
            }
            row(spec.id, spec.label, status)
        }
        return sb.toString()
    }

    private suspend fun writeStateSafe() = withContext(Dispatchers.IO) {
        val f = fileIn(STATE_NAME) ?: return@withContext
        try { f.writeText(buildStateText(), Charsets.UTF_8) }
        catch (e: Exception) { Log.w(TAG, "写 state 失败：${e.message}") }
    }

    private suspend fun writeProgressSafe(msg: String) = withContext(Dispatchers.IO) { writeProgress(msg) }

    /** 小文件写，DistroInstaller 进度回调本就在 IO 线程，可直接调。 */
    private fun writeProgress(msg: String) {
        val f = fileIn(PROGRESS_NAME) ?: return
        try { f.writeText(msg, Charsets.UTF_8) } catch (_: Exception) {}
    }

    // ============================================================
    // 共享目录定位（没存储权限就返回 null → 全套功能静默降级）
    // ============================================================
    private fun controlDir(): File? = try {
        val host = TerminalEnv.sharedHostDir()
        if (host.exists() || host.mkdirs()) {
            File(host, DIR_NAME).let { if (it.exists() || it.mkdirs()) it else null }
        } else null
    } catch (e: Exception) {
        Log.w(TAG, "定位共享目录失败：${e.message}"); null
    }

    private fun fileIn(name: String): File? = controlDir()?.let { File(it, name) }
}
