package com.arix.terminal

import android.content.Context
import android.system.Os
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.OutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlin.coroutines.coroutineContext

/**
 * 整个容器的备份 / 恢复（ZeroTermux 最实用的功能之一）。
 *
 * 落点是**共享目录** `/sdcard/Arix/backups/`——放 App 私有目录等于没备份（卸载即消失、也拷不出来）。
 * 格式就是最普通的 `.tar.gz`，电脑上双击就能开，不发明私有格式。
 *
 * 为什么要自己写 tar writer：Java 标准库只有 zip，而 zip **存不了符号链接**——
 * 而 rootfs 里符号链接遍地都是（Alpine 的 busybox applet、各家的 lib 软链），
 * 用 zip 备份等于把一堆软链复制成实体文件甚至丢失，恢复出来的环境是坏的。
 * 读那头复用 [DistroInstaller.extractTarStream]（同一套 tar 语义，写读对称）。
 *
 * 硬链接：tar 里按普通文件存（同一份内容会被存多份），恢复后变成独立文件——
 * 对 rootfs 来说只是多占点空间，不影响能不能跑，比丢文件强。
 */
object BackupManager {

    private const val TAG = "BackupManager"
    private const val BLOCK = 512
    private const val BUF = 64 * 1024

    /** ustar 的 name/link 字段各 100 字节，[putStr] 留一字节 NUL → 实际能塞下的上限是 99。 */
    private const val FIELD_MAX = 99

    /** 进度回调节流：写一次 state 就是一次重组，64KB 刷一次能把主线程刷死。 */
    private const val PROGRESS_STEP = 0.01f

    /** 备份进行中（[list] 据此决定要不要清 `.part`，别把正在写的那份删了）。 */
    @Volatile private var backingUp = false

    fun backupDir(): File =
        File(android.os.Environment.getExternalStorageDirectory(), "Arix/backups")

    data class BackupFile(val file: File, val envId: String, val sizeBytes: Long, val timeMs: Long)

    /**
     * 列出已有备份（按时间倒序）。文件名约定 `<envId>@<时间戳>.tar.gz`。
     *
     * 顺手清掉 `.part`：备份中途被杀会在 /sdcard 上留下半截文件，而这里只认 `.tar.gz`
     * → 它在 UI 里彻底不可见，用户永远删不掉（一份就是几十 MB）。
     * **备份进行中不扫**（[backingUp]）——否则刷新一次列表就把正在写的那份删了。
     */
    fun list(): List<BackupFile> {
        val dir = backupDir()
        if (!dir.isDirectory) return emptyList()
        val all = dir.listFiles().orEmpty()
        if (!backingUp)
            all.filter { it.isFile && it.name.endsWith(".part") }.forEach { runCatching { it.delete() } }
        return all
            .filter { it.isFile && it.name.endsWith(".tar.gz") }
            .map { f ->
                val base = f.name.removeSuffix(".tar.gz")
                BackupFile(f, base.substringBefore('@'), f.length(), f.lastModified())
            }
            .sortedByDescending { it.timeMs }
    }

    /** 某个环境的 rootfs 在宿主上的根目录；系统终端没有 rootfs（返回 null）。 */
    fun rootOf(ctx: Context, envId: String): File? = when (envId) {
        EnvRegistry.TERMUX -> TerminalEnv.rootfsDir(ctx).takeIf { it.isDirectory }
        EnvRegistry.SYSTEM -> null
        else -> EnvRegistry.distroRootfs(ctx, envId).takeIf { it.isDirectory }
    }

    /**
     * 备份成 `<backupDir>/<envId>@<yyyyMMdd-HHmmss>.tar.gz`。
     * @return 成功=生成的文件；失败=null（原因经 [onLog] 给出）。
     */
    suspend fun backup(
        ctx: Context,
        envId: String,
        nowMs: Long,
        onProgress: (Float) -> Unit = {},
        onLog: (String) -> Unit = {},
    ): File? = withContext(Dispatchers.IO) {
        val root = rootOf(ctx, envId) ?: run { onLog("这个环境没有可备份的容器"); return@withContext null }
        val dir = backupDir()
        if (!dir.isDirectory && !dir.mkdirs()) { onLog("建不了备份目录（缺存储权限？）"); return@withContext null }

        val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US)
            .format(java.util.Date(nowMs))
        val out = File(dir, "$envId@$stamp.tar.gz")
        val part = File(dir, out.name + ".part")

        val total = dirSize(root).coerceAtLeast(1L)
        var written = 0L
        var lastPct = -1f
        backingUp = true
        try {
            onLog("正在打包（约 ${human(total)}）…")
            GZIPOutputStream(part.outputStream().buffered(BUF)).use { gz ->
                writeTar(root, gz) { n ->
                    written += n
                    // 每 1% 才回调一次：原来每 64KB 刷一次，1GB 的环境就是一万多次全量重组
                    val pct = (written.toFloat() / total).coerceIn(0f, 1f)
                    if (pct - lastPct >= PROGRESS_STEP || pct >= 1f) { lastPct = pct; onProgress(pct) }
                }
                gz.write(ByteArray(BLOCK * 2))   // tar 结束：两个全零块
            }
            coroutineContext.ensureActive()
            if (out.exists()) out.delete()
            if (!part.renameTo(out)) { onLog("写入失败（改名失败）"); part.delete(); return@withContext null }
            onLog("备份完成：${out.name}（${human(out.length())}）")
            out
        } catch (c: CancellationException) {
            runCatching { part.delete() }
            throw c
        } catch (e: Exception) {
            Log.w(TAG, "备份失败：${e.message}")
            runCatching { part.delete() }
            onLog("备份失败：${e.message ?: e.javaClass.simpleName}")
            null
        } finally {
            backingUp = false
        }
    }

    /**
     * 从备份恢复到某个环境（**会先清空该环境现有内容**，调用方必须先让用户确认）。
     * @return null=成功；非 null=失败原因。
     */
    suspend fun restore(
        ctx: Context,
        envId: String,
        archive: File,
        onProgress: (Float) -> Unit = {},
        onLog: (String) -> Unit = {},
    ): String? = withContext(Dispatchers.IO) {
        if (!archive.isFile) return@withContext "备份文件不存在"
        val target = when (envId) {
            EnvRegistry.TERMUX -> TerminalEnv.rootfsDir(ctx)
            EnvRegistry.SYSTEM -> return@withContext "系统终端不能恢复（它是手机本体）"
            else -> EnvRegistry.distroRootfs(ctx, envId)
        }
        // **先解到旁边再原子换入**：原来是「先 deleteRecursively 再解包」，
        // gzip 损坏 / 存储满 / 用户取消都会让旧环境已经没了、新的只解了一半，且没有回滚路径。
        val staging = File(target.parentFile, target.name + ".new")
        val trash = File(target.parentFile, target.name + ".old")
        try {
            FsUtil.deleteTree(staging)
            FsUtil.deleteTree(trash)
            if (!staging.mkdirs()) return@withContext "建不了临时目录（空间不够？）"
            coroutineContext.ensureActive()

            onLog("解包 …")
            val totalBytes = archive.length().coerceAtLeast(1L)
            var read = 0L
            var lastPct = -1f
            val counting = object : java.io.FilterInputStream(archive.inputStream().buffered(BUF)) {
                override fun read(b: ByteArray, off: Int, len: Int): Int =
                    super.read(b, off, len).also {
                        if (it > 0) {
                            read += it
                            val pct = (read.toFloat() / totalBytes).coerceIn(0f, 1f)
                            if (pct - lastPct >= PROGRESS_STEP || pct >= 1f) { lastPct = pct; onProgress(pct) }
                        }
                    }
            }
            GZIPInputStream(counting).use { DistroInstaller.extractTarStream(it, staging, whiteout = false) }
            coroutineContext.ensureActive()

            // 换入：旧的先挪走（同盘 rename，瞬间），新的顶上，最后才删旧的。
            onLog("换入 …")
            if (FsUtil.lexists(target) && !target.renameTo(trash))
                return@withContext "换入失败：旧环境挪不动（有会话还开着？）"
            if (!staging.renameTo(target)) {
                runCatching { trash.renameTo(target) }        // 尽力还原
                return@withContext "换入失败：新环境挪不到位"
            }
            FsUtil.deleteTree(trash)

            // Termux 那份还要把 proot 小件补回来（它不在 rootfs 里，是单独的 proot-bin）
            if (envId == EnvRegistry.TERMUX) runCatching { TerminalEnv.install(ctx) {} }
            onLog("恢复完成，重开终端生效")
            null
        } catch (c: CancellationException) {
            runCatching { FsUtil.deleteTree(staging) }        // 旧环境还在原地，没动过
            throw c
        } catch (e: Exception) {
            Log.w(TAG, "恢复失败：${e.message}")
            runCatching { FsUtil.deleteTree(staging) }
            "恢复失败：${e.message ?: e.javaClass.simpleName}"
        }
    }

    fun delete(f: File): Boolean = runCatching { f.delete() }.getOrDefault(false)

    fun human(bytes: Long): String = when {
        bytes >= 1L shl 30 -> String.format(java.util.Locale.US, "%.1fG", bytes / (1L shl 30).toDouble())
        bytes >= 1L shl 20 -> String.format(java.util.Locale.US, "%.0fM", bytes / (1L shl 20).toDouble())
        bytes >= 1L shl 10 -> String.format(java.util.Locale.US, "%.0fK", bytes / (1L shl 10).toDouble())
        else -> "${bytes}B"
    }

    // ============================================================
    // 最小 tar writer（与 DistroInstaller 的 reader 对称）
    // ============================================================
    private suspend fun writeTar(root: File, out: OutputStream, onBytes: (Long) -> Unit) {
        val stack = ArrayDeque<File>()
        stack.addLast(root)
        while (stack.isNotEmpty()) {
            coroutineContext.ensureActive()
            val f = stack.removeLast()
            val rel = relativeOf(root, f) ?: continue
            when {
                isSymlink(f) -> {
                    val target = runCatching { Os.readlink(f.absolutePath) }.getOrNull() ?: continue
                    writeHeader(out, rel, 0L, '2', target)
                }
                f.isDirectory -> {
                    if (rel.isNotEmpty()) writeHeader(out, "$rel/", 0L, '5', "")
                    f.listFiles()?.forEach { stack.addLast(it) }
                }
                f.isFile -> {
                    val size = f.length()
                    writeHeader(out, rel, size, '0', "")
                    var copied = 0L
                    f.inputStream().buffered(BUF).use { ins ->
                        val buf = ByteArray(BUF)
                        while (copied < size) {
                            val n = ins.read(buf, 0, minOf(BUF.toLong(), size - copied).toInt())
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            copied += n
                            onBytes(n.toLong())
                        }
                    }
                    // 文件在打包中途变短了：补零补满 header 里声明的长度，否则后面整个归档错位
                    var missing = size - copied
                    while (missing > 0) {
                        val n = minOf(missing, BUF.toLong()).toInt()
                        out.write(ByteArray(n)); missing -= n
                    }
                    val pad = ((BLOCK - (size % BLOCK)) % BLOCK).toInt()
                    if (pad > 0) out.write(ByteArray(pad))
                }
                // 设备/FIFO 等：跳过（rootfs 里的 /dev 反正要靠挂载）
            }
        }
    }

    private fun relativeOf(root: File, f: File): String? {
        val rp = root.absolutePath
        val fp = f.absolutePath
        return when {
            fp == rp -> ""
            fp.startsWith("$rp/") -> fp.substring(rp.length + 1)
            else -> null
        }
    }

    /**
     * 写一个 ustar 头。
     *
     * 长名走 GNU 'L'、长链接目标走 GNU 'K'（rootfs 里深路径和长软链都很常见，
     * 不处理会静默截断 → 恢复出来缺文件、或者软链变断链，整个环境是坏的）。
     *
     * **阈值是 99 不是 100**：[putStr] 为了留 NUL 结尾只写 `len - 1` 字节，
     * 而 name/link 字段都是 100 字节 —— 正好 100 字节的路径会被悄悄截成 99。
     */
    private fun writeHeader(out: OutputStream, name: String, size: Long, type: Char, link: String) {
        val linkBytes = link.toByteArray(Charsets.UTF_8)
        if (linkBytes.size > FIELD_MAX) writeLongRecord(out, linkBytes, 'K')
        val nameBytes = name.toByteArray(Charsets.UTF_8)
        if (nameBytes.size > FIELD_MAX) writeLongRecord(out, nameBytes, 'L')
        writeRawHeader(out, name, size, type, link)
    }

    /** GNU 长名/长链接记录：一条 'L'/'K' 头 + 真实字符串作为数据体。 */
    private fun writeLongRecord(out: OutputStream, payload: ByteArray, type: Char) {
        writeRawHeader(out, "././@LongLink", payload.size.toLong() + 1, type, "")
        out.write(payload); out.write(0)
        val pad = ((BLOCK - ((payload.size + 1) % BLOCK)) % BLOCK)
        if (pad > 0) out.write(ByteArray(pad))
    }

    private fun writeRawHeader(out: OutputStream, name: String, size: Long, type: Char, link: String) {
        val h = ByteArray(BLOCK)
        putStr(h, 0, 100, name)
        putOctal(h, 100, 8, 493L)                 // mode 0755
        putOctal(h, 108, 8, 0L)                   // uid
        putOctal(h, 116, 8, 0L)                   // gid
        putOctal(h, 124, 12, size)
        putOctal(h, 136, 12, 0L)                  // mtime（不带时间：备份的用途是能恢复，不是归档考古）
        h[156] = type.code.toByte()
        putStr(h, 157, 100, link)
        putStr(h, 257, 6, "ustar")                // POSIX magic "ustar\0"
        h[263] = '0'.code.toByte(); h[264] = '0'.code.toByte()   // version "00"
        // checksum 的算法规定：先把这 8 字节当成空格求和，再把结果写回去（"%06o\0 "）
        for (i in 148 until 156) h[i] = ' '.code.toByte()
        var sum = 0
        for (b in h) sum += (b.toInt() and 0xFF)
        putOctal(h, 148, 7, sum.toLong())
        h[154] = 0
        h[155] = ' '.code.toByte()
        out.write(h)
    }

    private fun putStr(b: ByteArray, off: Int, len: Int, s: String) {
        val bytes = s.toByteArray(Charsets.UTF_8)
        val n = minOf(bytes.size, len - 1).coerceAtLeast(0)
        System.arraycopy(bytes, 0, b, off, n)
    }

    /** tar 的数字字段是「右对齐八进制 + NUL 结尾」的定长字符串。 */
    private fun putOctal(b: ByteArray, off: Int, len: Int, v: Long) {
        val s = java.lang.Long.toOctalString(v).padStart(len - 1, '0').takeLast(len - 1)
        putStr(b, off, len, s)
    }

    private fun dirSize(f: File): Long = FsUtil.dirSize(f)

    private fun isSymlink(f: File): Boolean = FsUtil.isSymlink(f)
}
