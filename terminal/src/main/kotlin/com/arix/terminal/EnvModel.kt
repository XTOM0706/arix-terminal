package com.arix.terminal

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 「环境」= 终端后面真正跑着的那套系统。**共享契约**：装 rootfs 的 [DistroInstaller]/[OciImagePuller]、
 * 选环境的 UI、构造启动 argv 的 [TerminalEnv]、换源/套餐的 [DistroProvision] 都只认这里的类型/路径，
 * 任何一方都不许另建一份同名模型（并行开发踩过：两 agent 各建 `Xxx`/包名不同→编译全过但功能是断的）。
 *
 * 三类环境：
 *  - **Termux**（[TERMUX]，内置、prefix 制）：rootfs 在 `filesDir/rootfs`，前缀 /data/data/com.termux/files/usr，
 *    由 [TerminalEnv] 负责安装/启动。
 *  - **系统终端**（[SYSTEM]）：**不进任何容器**，直接跑安卓自己的 `/system/bin/sh`（toybox），
 *    看得见真实的 /data /sdcard /proc，能 `su`（机器 root 且授权的话）。没有 apt、没有 GNU 工具，
 *    定位是「调试手机本体」而不是「跑 Linux 软件」——两者互补，见 [TerminalEnv.buildSystemArgv]。
 *  - **发行版**（[DistroSpec]，Debian/Ubuntu/Alpine/Arch/Fedora…，标准 FHS）：rootfs 在
 *    `filesDir/distros/<id>/rootfs`，根就是 `/`、登录 root、家目录 /root；按需联网下载解压，
 *    跑在 proot 或 userns 里（免手机 root，`rm -rf` 天然被容器挡在宿主之外）。
 */

/**
 * 包管理器族 —— 换源([DistroProvision.mirrorsFor])、套餐装包([DistroProvision.provisionScript])
 * 都按它分派。同族的发行版命令一致，逐个发行版写一遍纯属重复。
 */
enum class PkgFamily(val label: String) {
    TERMUX("Termux (apt)"),
    DEBIAN("Debian 系 (apt)"),
    ALPINE("Alpine (apk)"),
    ARCH("Arch 系 (pacman)"),
    FEDORA("RedHat 系 (dnf)"),
    SUSE("openSUSE (zypper)"),
    VOID("Void (xbps)"),
    UNKNOWN("未知"),
}

/** rootfs 从哪来。 */
sealed interface DistroSource {
    /** 直链 tar 包（.tar.gz/.tar.xz/裸 tar），[urlCn] 是国内镜像回退。 */
    data class Tarball(val url: String, val urlCn: String? = null) : DistroSource

    /**
     * OCI/Docker 镜像。[repo] 形如 `library/ubuntu`、`kalilinux/kali-rolling`；
     * [registry] 默认 Docker Hub。走 [OciImagePuller]：manifest list 里挑 linux/arm64 那份，
     * 逐层 tar.gz 解压合成 rootfs。官方基础镜像普遍只有 30~80MB，且名字稳定不会随上游改版失效。
     */
    data class Oci(
        val repo: String,
        val tag: String = "latest",
        val registry: String = OciImagePuller.DOCKER_HUB,
    ) : DistroSource
}

data class DistroSpec(
    val id: String,                 // "debian" / "ubuntu" / "alpine" / "custom-xxx"
    val label: String,              // 展示名
    val family: PkgFamily,
    val source: DistroSource,
    val loginUser: String = "root",
    val home: String = "/root",
    val sizeHint: String = "",      // 粗略体积，给 UI 显示（如 "~30MB"）
    val note: String = "",          // 补充说明（社区镜像/大包警告等）
    val custom: Boolean = false,    // 用户自己加的镜像
)

/**
 * 「套餐」—— 装完 rootfs 后往里预装哪一批软件。基础镜像都是光板（连 vim/curl 都没有），
 * 新手装完一脸茫然；给三档一次配齐。实际装包发生在**首次进入该环境时**（见
 * [DistroProvision.writeProvision]），因为那时才有容器可跑、也才好把过程摊给用户看。
 */
enum class Flavor(val id: String, val label: String, val desc: String) {
    NONE("none", "光板", "只解压 rootfs，什么都不装（最快、最省空间）"),
    MINIMAL("minimal", "精简", "命令行基本盘：curl/wget/git/vim/nano/tar/unzip/ca 证书"),
    OFFICE("office", "办公", "精简 + Python3/pip、文本处理、ssh、rsync、htop、tmux"),
    PRO("pro", "专业", "办公 + 编译工具链(gcc/make)、Node.js、jq、网络诊断工具"),
}

object EnvRegistry {

    const val TERMUX = "termux"
    const val SYSTEM = "system"

    /** 系统终端在 UI 上的固定信息（它没有 rootfs，不走 DistroSpec）。 */
    const val SYSTEM_LABEL = "系统终端（Android）"

    /**
     * 内置发行版清单 —— 全部走 **OCI 官方基础镜像**（用户 2026-07-25 拍板）。
     *
     * 为什么不再硬编码 rootfs 直链：实测 Arch 官方 rootfs 已经 780MB、openSUSE 的 lxc 包直接下架、
     * Ubuntu/Alpine 的点版本号写死就会过期。而容器基础镜像的 `repo:tag` 是**上游长期维护的稳定名字**，
     * 内容随上游滚动更新，体积普遍只有直链 rootfs 的几分之一（都是精心裁过的基础层）。
     *
     * ⚠ arm64 可用性：Docker 官方 library 仓库的多架构镜像都带 linux/arm64。Arch 官方镜像**只有 amd64**，
     * 所以 Arch 走社区维护的 ARM 版镜像；万一某天它没了，用户可以用「自定义镜像」自行指定，
     * 而不是被我们写死的地址卡住（[OciImagePuller] 找不到 arm64 会明确报出来，不会静默装个跑不了的）。
     */
    val BUILTIN: List<DistroSpec> = listOf(
        DistroSpec(
            "alpine", "Alpine", PkgFamily.ALPINE,
            DistroSource.Oci("library/alpine", "latest"),
            sizeHint = "~4MB", note = "最小、musl 系，适合手表这种小存储",
        ),
        DistroSpec(
            "ubuntu", "Ubuntu 24.04", PkgFamily.DEBIAN,
            DistroSource.Oci("library/ubuntu", "24.04"),
            sizeHint = "~30MB", note = "软件最全、教程最多，新手首选",
        ),
        DistroSpec(
            "debian", "Debian", PkgFamily.DEBIAN,
            DistroSource.Oci("library/debian", "stable-slim"),
            sizeHint = "~30MB", note = "稳定、干净",
        ),
        DistroSpec(
            "kali", "Kali Linux", PkgFamily.DEBIAN,
            DistroSource.Oci("kalilinux/kali-rolling", "latest"),
            sizeHint = "~35MB", note = "安全测试用；工具要自己 apt 装（kali-linux-headless 很大）",
        ),
        DistroSpec(
            "fedora", "Fedora", PkgFamily.FEDORA,
            DistroSource.Oci("library/fedora", "latest"),
            sizeHint = "~70MB", note = "较新的软件版本",
        ),
        DistroSpec(
            "almalinux", "AlmaLinux 9", PkgFamily.FEDORA,
            DistroSource.Oci("library/almalinux", "9"),
            sizeHint = "~70MB", note = "RHEL 兼容（CentOS 的接班人）",
        ),
        DistroSpec(
            "opensuse", "openSUSE Tumbleweed", PkgFamily.SUSE,
            DistroSource.Oci("opensuse/tumbleweed", "latest"),
            sizeHint = "~50MB", note = "滚动更新",
        ),
        DistroSpec(
            "arch", "Arch Linux ARM", PkgFamily.ARCH,
            DistroSource.Oci("menci/archlinuxarm", "base"),
            sizeHint = "~150MB", note = "社区维护的 ARM 版镜像（官方 Arch 镜像没有 arm64）",
        ),
        DistroSpec(
            "void", "Void Linux", PkgFamily.VOID,
            DistroSource.Oci("void-linux/void-glibc", "latest", registry = OciImagePuller.GHCR),
            sizeHint = "~40MB", note = "轻量滚动发行版（源自 ghcr.io）",
        ),
    )

    // ---- 自定义镜像（用户自己填 repo:tag）----
    private const val UI_PREFS = "term_ui"          // 与 TerminalEnv / TermActivity 同一份
    private const val KEY_ACTIVE = "active_env"
    private const val KEY_CUSTOM = "custom_distros"  // JSON 数组
    private const val KEY_FLAVOR = "flavor_"         // + id
    const val CUSTOM_PREFIX = "custom-"

    /**
     * 用户自定义的镜像。存一份 JSON 数组在 prefs 里（条目少、只在设置页读写，不值得上 Room）。
     * 坏数据一律跳过——宁可少一条，也不能让整个环境列表因为一条脏记录而崩。
     */
    fun customDistros(ctx: Context): List<DistroSpec> {
        val raw = ctx.getSharedPreferences(UI_PREFS, Context.MODE_PRIVATE).getString(KEY_CUSTOM, null)
            ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val id = o.optString("id").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val repo = o.optString("repo").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                DistroSpec(
                    id = id,
                    label = o.optString("label").ifBlank { repo },
                    family = runCatching { PkgFamily.valueOf(o.optString("family", "UNKNOWN")) }
                        .getOrDefault(PkgFamily.UNKNOWN),
                    source = DistroSource.Oci(
                        repo,
                        o.optString("tag").ifBlank { "latest" },
                        o.optString("registry").ifBlank { OciImagePuller.DOCKER_HUB },
                    ),
                    sizeHint = "",
                    note = "自定义镜像",
                    custom = true,
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** 加一条自定义镜像；同 id 覆盖。id 由 repo:tag 派生，稳定可重入。 */
    fun addCustomDistro(ctx: Context, repo: String, tag: String, registry: String, family: PkgFamily, label: String): DistroSpec {
        val id = CUSTOM_PREFIX + (repo + "-" + tag).lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-')
        val spec = DistroSpec(
            id = id, label = label.ifBlank { "$repo:$tag" }, family = family,
            source = DistroSource.Oci(repo, tag, registry), note = "自定义镜像", custom = true,
        )
        val list = customDistros(ctx).filterNot { it.id == id } + spec
        saveCustom(ctx, list)
        return spec
    }

    fun removeCustomDistro(ctx: Context, id: String) {
        saveCustom(ctx, customDistros(ctx).filterNot { it.id == id })
        removeDistro(ctx, id)
    }

    private fun saveCustom(ctx: Context, list: List<DistroSpec>) {
        val arr = JSONArray()
        for (s in list) {
            val src = s.source as? DistroSource.Oci ?: continue
            arr.put(JSONObject().apply {
                put("id", s.id); put("label", s.label); put("family", s.family.name)
                put("repo", src.repo); put("tag", src.tag); put("registry", src.registry)
            })
        }
        ctx.getSharedPreferences(UI_PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_CUSTOM, arr.toString()).apply()
    }

    /** 全部可见发行版 = 内置 + 自定义。 */
    fun all(ctx: Context): List<DistroSpec> = BUILTIN + customDistros(ctx)

    fun spec(ctx: Context, id: String): DistroSpec? = all(ctx).firstOrNull { it.id == id }

    /** 有没有可用下载源（占位空串时为 false）。 */
    fun installable(spec: DistroSpec): Boolean = when (val s = spec.source) {
        is DistroSource.Tarball -> s.url.isNotBlank()
        is DistroSource.Oci -> s.repo.isNotBlank()
    }

    /** 环境的展示名（含 Termux / 系统终端两个非发行版环境）。 */
    fun labelOf(ctx: Context, id: String): String = when (id) {
        TERMUX -> "Termux（内置）"
        SYSTEM -> SYSTEM_LABEL
        else -> spec(ctx, id)?.label ?: id
    }

    // ---- 当前激活的环境（term_ui/active_env，默认 termux）----
    fun activeEnv(ctx: Context): String =
        ctx.getSharedPreferences(UI_PREFS, Context.MODE_PRIVATE).getString(KEY_ACTIVE, TERMUX) ?: TERMUX

    fun setActiveEnv(ctx: Context, id: String) {
        ctx.getSharedPreferences(UI_PREFS, Context.MODE_PRIVATE).edit().putString(KEY_ACTIVE, id).apply()
    }

    /** 这个环境是不是「现在就能进」——Termux/系统终端永远能进，发行版要装好。 */
    fun isReady(ctx: Context, id: String): Boolean =
        id == TERMUX || id == SYSTEM || isDistroInstalled(ctx, id)

    // ---- 套餐 ----
    fun flavorOf(ctx: Context, id: String): Flavor {
        val v = ctx.getSharedPreferences(UI_PREFS, Context.MODE_PRIVATE).getString(KEY_FLAVOR + id, null)
        return Flavor.entries.firstOrNull { it.id == v } ?: Flavor.NONE
    }

    fun setFlavor(ctx: Context, id: String, flavor: Flavor) {
        ctx.getSharedPreferences(UI_PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_FLAVOR + id, flavor.id).apply()
    }

    // ---- 发行版 rootfs 落点 ----
    fun distroDir(ctx: Context, id: String): File = File(ctx.filesDir, "distros/$id")
    fun distroRootfs(ctx: Context, id: String): File = File(distroDir(ctx, id), "rootfs")

    /**
     * 某发行版是否已装好。用 **lstat**（不跟随符号链接）判存在——Alpine 的 `bin/sh` 是指向 guest 绝对路径
     * `/bin/busybox` 的软链，`File.exists()` 会把它跟随到**宿主根**去解析 → 永远 false → 装好被自检误删、
     * 激活时静默回落 Termux。认 bin/sh / usr/bin/sh / bin/busybox 任一存在（含软链本身）即算装好。
     */
    fun isDistroInstalled(ctx: Context, id: String): Boolean {
        val root = distroRootfs(ctx, id)
        return lexists(File(root, "bin/sh")) || lexists(File(root, "usr/bin/sh")) || lexists(File(root, "bin/busybox"))
    }

    /** 路径存在性，**不跟随符号链接**（软链本身在也算存在）。 */
    private fun lexists(f: File): Boolean = FsUtil.lexists(f)

    /** 已装的发行版 id 列表。 */
    fun installedDistros(ctx: Context): List<String> =
        all(ctx).map { it.id }.filter { isDistroInstalled(ctx, it) }

    /** 删掉某发行版整个环境（回收空间 / 重装前清场）。 */
    fun removeDistro(ctx: Context, id: String) {
        runCatching { distroDir(ctx, id).deleteRecursively() }
        if (activeEnv(ctx) == id) setActiveEnv(ctx, TERMUX)   // 删了当前激活的就回落 Termux
    }

    /** 占用空间（字节）。目录树递归，符号链接不跟随，别把 /system 也算进去。 */
    fun distroSizeBytes(ctx: Context, id: String): Long = FsUtil.dirSize(distroDir(ctx, id))
}
