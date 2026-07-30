package com.arix.terminal

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.File

/**
 * 文件系统基元的**唯一**实现。
 *
 * 建这个文件是因为踩了个大坑：`isSymlink` 原先有四份各自为政的拷贝
 * （DistroInstaller / BackupManager / EnvModel / TerminalEnv），全都写成
 *
 * ```
 * f.canonicalFile != f.absoluteFile
 * ```
 *
 * 而这在 Android 上**恒为 true**——`ctx.filesDir` 是 `/data/user/0/<pkg>/files`，
 * 但 `/data/user/0` 本身就是指向 `/data/data` 的符号链接，于是 rootfs 底下**任何**
 * 文件的 canonicalPath 都 ≠ absolutePath，一律被判成软链。连锁后果是：
 * 整树 chmod 在根节点第一行就 return（发行版解出来 0600、`/bin/sh` 没执行位＝装完起不来）、
 * 备份 tar 只写一条根软链头就结束（备份文件是空的）、目录求和恒为 0。
 *
 * 正解是 `lstat` 看 st_mode 的类型位。凡是要判软链/求体积/整树 chmod/递归删，
 * **一律调这里**，别再各自手写一份。
 */
object FsUtil {

    /** 是否符号链接（**不跟随**）。路径不存在也返回 false。 */
    fun isSymlink(f: File): Boolean = try {
        val st = Os.lstat(f.absolutePath)
        (st.st_mode and OsConstants.S_IFMT) == OsConstants.S_IFLNK
    } catch (_: ErrnoException) {
        false
    }

    /** 路径存在性，**不跟随符号链接**（断链的软链本身也算存在）。 */
    fun lexists(f: File): Boolean = try {
        Os.lstat(f.absolutePath); true
    } catch (_: ErrnoException) {
        false
    }

    /**
     * 目录树占用（字节）。遇符号链接不跟随（软链本身不计体积，且跟随会把 `/system` 之类算进来）。
     */
    fun dirSize(f: File): Long {
        if (isSymlink(f)) return 0L
        if (f.isFile) return f.length()
        return f.listFiles()?.sumOf { dirSize(it) } ?: 0L
    }

    /**
     * 整树 chmod。手写递归、**遇符号链接不下钻**——`File.walkTopDown()` 会跟随目录软链，
     * rootfs 里 `/dev/fd -> /proc/self/fd` 这类绝对软链在宿主上是真目录，跟下去要么成环要么越界。
     */
    fun chmodTree(f: File, mode: Int) {
        if (isSymlink(f)) return
        runCatching { Os.chmod(f.absolutePath, mode) }
        if (f.isDirectory) f.listFiles()?.forEach { chmodTree(it, mode) }
    }

    /**
     * 递归删除。同样**不跟随目录软链**（Kotlin 的 `deleteRecursively()` 会跟随，
     * 在 rootfs 上等于顺着 `/etc/mtab -> /proc/mounts` 往宿主里刨）。
     */
    fun deleteTree(f: File): Boolean {
        if (!lexists(f)) return true
        if (!isSymlink(f) && f.isDirectory) f.listFiles()?.forEach { deleteTree(it) }
        return f.delete()
    }
}
