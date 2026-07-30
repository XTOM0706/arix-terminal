package com.arix.terminal

import android.content.Context
import android.system.Os
import android.util.Log
import java.io.File

/**
 * 发行版的「装完之后」——两件事，都在**宿主侧直接写容器里的文件**（不用先进容器、也不用联网）：
 *
 *  1. **套餐**（[Flavor]）：基础镜像是光板，连 vim/curl 都没有。装完按套餐生成一份 provisioning 脚本，
 *     **首次进入该环境时自动跑一遍**（经 `/etc/profile.d/00-arix-provision.sh`，登录 shell 必读），
 *     跑完打标记不再跑。也可以随时在容器里敲 `arix-setup` 重跑/换套餐。
 *     为什么不在安装阶段跑：那时候容器还没起来，且装包要联网、要几分钟——放到首次进入，
 *     用户能亲眼看着它装、失败了也知道为什么，比在安装进度条后面偷偷卡住强。
 *
 *  2. **一键换源**（[applyMirror]）：国内直连官方源普遍龟速，这是 ZeroTermux 最受用的一个功能。
 *     两种改法按发行版分派：
 *       · **整份重写**（Termux/Debian 系/Alpine/Arch/Void）：源文件格式简单，直接生成一份干净的。
 *         需要版本代号（noble/trixie/v3.21）的，从容器里的 `/etc/os-release`、原源文件里**读出来**，
 *         绝不写死——写死就会在上游滚版本后把用户的源改坏。
 *       · **前缀替换**（Fedora/Alma/openSUSE）：这几家的 .repo 文件结构复杂（metalink/多仓库/变量），
 *         照搬各家换源教程的做法：注释掉 metalink/mirrorlist，把 baseurl 的主机段换成镜像站。
 *
 * 与 [EnvRegistry]/[DistroSpec] 是同一份共享契约，本文件不另建模型。
 */
object DistroProvision {

    private const val TAG = "DistroProvision"
    private const val MODE_0755 = 493
    private const val UI_PREFS = "term_ui"
    private const val KEY_MIRROR = "mirror_"   // + envId

    // ============================================================
    // 一、套餐（Flavor）
    // ============================================================

    /**
     * 各族的包名表。同一个东西每家叫法都不一样（python3-pip / py3-pip / python-pip…），
     * 这里按族列全，避免脚本里塞一堆 if。列表按「基本盘 → 办公 → 专业」**递增**，上一档包含下一档。
     */
    private fun pkgs(family: PkgFamily, flavor: Flavor): List<String> {
        if (flavor == Flavor.NONE) return emptyList()
        val minimal = when (family) {
            PkgFamily.DEBIAN -> listOf("ca-certificates", "curl", "wget", "git", "vim", "nano", "tar", "unzip", "xz-utils", "less", "procps")
            PkgFamily.ALPINE -> listOf("ca-certificates", "curl", "wget", "git", "vim", "nano", "tar", "unzip", "xz", "less")
            PkgFamily.ARCH -> listOf("curl", "wget", "git", "vim", "nano", "tar", "unzip", "xz", "less", "which")
            PkgFamily.FEDORA -> listOf("ca-certificates", "curl", "wget", "git", "vim", "nano", "tar", "unzip", "xz", "less", "procps-ng")
            PkgFamily.SUSE -> listOf("ca-certificates", "curl", "wget", "git", "vim", "nano", "tar", "unzip", "xz", "less")
            PkgFamily.VOID -> listOf("ca-certificates", "curl", "wget", "git", "vim", "nano", "tar", "unzip", "xz", "less")
            PkgFamily.TERMUX -> listOf("curl", "wget", "git", "vim", "nano", "unzip", "less")
            PkgFamily.UNKNOWN -> emptyList()
        }
        val office = when (family) {
            PkgFamily.DEBIAN -> listOf("python3", "python3-pip", "openssh-client", "rsync", "htop", "tmux", "zip", "file")
            PkgFamily.ALPINE -> listOf("python3", "py3-pip", "openssh-client", "rsync", "htop", "tmux", "zip", "file")
            PkgFamily.ARCH -> listOf("python", "python-pip", "openssh", "rsync", "htop", "tmux", "zip", "file")
            PkgFamily.FEDORA -> listOf("python3", "python3-pip", "openssh-clients", "rsync", "htop", "tmux", "zip", "file")
            PkgFamily.SUSE -> listOf("python3", "python3-pip", "openssh", "rsync", "htop", "tmux", "zip", "file")
            PkgFamily.VOID -> listOf("python3", "python3-pip", "openssh", "rsync", "htop", "tmux", "zip", "file")
            PkgFamily.TERMUX -> listOf("python", "openssh", "rsync", "htop", "tmux", "zip")
            PkgFamily.UNKNOWN -> emptyList()
        }
        val pro = when (family) {
            PkgFamily.DEBIAN -> listOf("build-essential", "nodejs", "npm", "jq", "iputils-ping", "dnsutils", "net-tools")
            PkgFamily.ALPINE -> listOf("build-base", "nodejs", "npm", "jq", "bind-tools", "iputils")
            PkgFamily.ARCH -> listOf("base-devel", "nodejs", "npm", "jq", "inetutils", "bind")
            PkgFamily.FEDORA -> listOf("gcc", "gcc-c++", "make", "nodejs", "npm", "jq", "bind-utils", "iputils")
            PkgFamily.SUSE -> listOf("gcc", "gcc-c++", "make", "nodejs", "npm", "jq", "bind-utils", "iputils")
            PkgFamily.VOID -> listOf("base-devel", "nodejs", "jq", "bind-utils", "iputils")
            PkgFamily.TERMUX -> listOf("clang", "make", "nodejs", "jq", "dnsutils")
            PkgFamily.UNKNOWN -> emptyList()
        }
        return when (flavor) {
            Flavor.NONE -> emptyList()
            Flavor.MINIMAL -> minimal
            Flavor.OFFICE -> minimal + office
            Flavor.PRO -> minimal + office + pro
        }
    }

    /** 给 UI 显示「这个套餐会装什么」。 */
    fun packagePreview(family: PkgFamily, flavor: Flavor): String =
        pkgs(family, flavor).joinToString(" ").ifBlank { "（不装任何东西）" }

    /** 各族的「刷新索引 + 装包」命令。`$PKGS` 由调用方替换。 */
    private fun installCmd(family: PkgFamily): String = when (family) {
        PkgFamily.DEBIAN -> "export DEBIAN_FRONTEND=noninteractive; apt-get update && apt-get install -y --no-install-recommends \$PKGS"
        PkgFamily.ALPINE -> "apk update && apk add --no-cache \$PKGS"
        // Arch 的镜像里 keyring 常是空的，不 init 一律 signature 校验失败——这是 ARM 版 Arch 的老坑
        PkgFamily.ARCH -> "pacman-key --init >/dev/null 2>&1; pacman-key --populate archlinuxarm >/dev/null 2>&1; pacman -Syu --noconfirm --needed \$PKGS"
        PkgFamily.FEDORA -> "dnf -y install \$PKGS"
        PkgFamily.SUSE -> "zypper --non-interactive refresh && zypper --non-interactive install \$PKGS"
        PkgFamily.VOID -> "xbps-install -Suy && xbps-install -y \$PKGS"
        PkgFamily.TERMUX -> "pkg install -y \$PKGS"
        PkgFamily.UNKNOWN -> "echo '未知发行版，不知道该用哪个包管理器'; exit 1"
    }

    /**
     * 把套餐脚本写进容器：
     *  · `<home>/.arix/provision.sh` —— 真正干活的脚本（可反复跑）
     *  · `/usr/local/bin/arix-setup` —— 手动重跑入口
     *  · `/etc/profile.d/00-arix-provision.sh` —— 首次登录自动跑一次的钩子
     *
     * 幂等：装完写 `.arix/provisioned` 标记，钩子见到标记就跳过。换套餐时删标记即可重跑。
     */
    fun writeProvision(ctx: Context, spec: DistroSpec, flavor: Flavor) {
        val rootfs = EnvRegistry.distroRootfs(ctx, spec.id)
        if (!rootfs.isDirectory) return
        EnvRegistry.setFlavor(ctx, spec.id, flavor)

        val homeRel = spec.home.trimStart('/').ifBlank { "root" }
        val arixDir = File(rootfs, "$homeRel/.arix").apply { mkdirs() }
        val list = pkgs(spec.family, flavor)

        val script = buildString {
            append("#!/bin/sh\n")
            append("# Arix 首次配置（套餐：${flavor.label}）。可随时重跑：arix-setup\n")
            append("set -u\n")
            append("MARK='${spec.home}/.arix/provisioned'\n")
            if (list.isEmpty()) {
                append("echo '套餐=光板，无需安装任何软件。'\n")
                append("mkdir -p \"\$(dirname \"\$MARK\")\" && : > \"\$MARK\"\n")
            } else {
                append("echo ''\n")
                append("echo '── Arix 正在为你配置「${flavor.label}」套餐 ──'\n")
                append("echo '要装的软件：${list.joinToString(" ")}'\n")
                append("echo '（这一步需要联网，几分钟不等；装不动就先在 App 里「一键换源」再敲 arix-setup 重试）'\n")
                append("echo ''\n")
                append("PKGS='${list.joinToString(" ")}'\n")
                append(installCmd(spec.family)).append("\n")
                append("if [ \$? -eq 0 ]; then\n")
                append("  mkdir -p \"\$(dirname \"\$MARK\")\" && : > \"\$MARK\"\n")
                append("  echo ''; echo '✓ 配置完成。'\n")
                append("else\n")
                append("  echo ''; echo '✗ 有软件没装上（多半是网络/源的问题）。修好后敲 arix-setup 重试。'\n")
                append("fi\n")
            }
        }
        writeExec(File(arixDir, "provision.sh"), script)

        // 手动重跑入口：顺手把标记删掉，于是同一个脚本能反复用
        writeExec(
            File(rootfs, "usr/local/bin/arix-setup").also { it.parentFile?.mkdirs() },
            "#!/bin/sh\nrm -f '${spec.home}/.arix/provisioned'\nexec sh '${spec.home}/.arix/provision.sh'\n",
        )

        // 登录钩子：只在有脚本且没跑过时跑。任何情况下都不能让它把登录卡死或报错刷屏。
        //
        // **必须只对交互登录生效**：非交互命令走的是 `shell -l -c '…'`，`-l` 同样 source /etc/profile。
        // 不加这道门的话，装完发行版后 AI 的第一条 linux_exec 会当场触发几分钟的 apt，
        // 装包输出全混进命令结果里；而且失败时不写标记，于是**每一条 AI 命令都重跑一遍**。
        // 判据用 `$-` 里有没有 i（POSIX 通用，bash/dash/ash/mksh 都认），比 [ -t 0 ] 可靠
        // —— 交互终端走 pty 才有 i，`-c` 那条没有。
        writeExec(
            File(rootfs, "etc/profile.d/00-arix-provision.sh").also { it.parentFile?.mkdirs() },
            "# Arix：首次进入本环境时自动配置一次（仅交互登录，别灌进自动化命令里）\n" +
                "case \$- in *i*)\n" +
                "  if [ -f '${spec.home}/.arix/provision.sh' ] && [ ! -f '${spec.home}/.arix/provisioned' ]; then\n" +
                "    sh '${spec.home}/.arix/provision.sh'\n" +
                "  fi\n" +
                "  ;;\n" +
                "esac\n",
        )
    }

    /** 换套餐：删标记 + 重写脚本，下次进入自动补装。 */
    fun changeFlavor(ctx: Context, spec: DistroSpec, flavor: Flavor) {
        val rootfs = EnvRegistry.distroRootfs(ctx, spec.id)
        runCatching { File(rootfs, "${spec.home.trimStart('/')}/.arix/provisioned").delete() }
        writeProvision(ctx, spec, flavor)
    }

    internal fun writeExec(f: File, content: String) {
        try {
            f.parentFile?.mkdirs()
            f.writeText(content)
            runCatching { Os.chmod(f.absolutePath, MODE_0755) }
        } catch (e: Exception) {
            Log.w(TAG, "写 ${f.absolutePath} 失败：${e.message}")
        }
    }

    // ============================================================
    // 二、一键换源
    // ============================================================

    data class MirrorOption(val id: String, val label: String)

    private const val M_OFFICIAL = "official"
    private const val M_TUNA = "tuna"
    private const val M_ALIYUN = "aliyun"
    private const val M_USTC = "ustc"

    private val TUNA = "https://mirrors.tuna.tsinghua.edu.cn"
    private val ALIYUN = "https://mirrors.aliyun.com"
    private val USTC = "https://mirrors.ustc.edu.cn"

    /** 某个族/发行版有哪些可选源。没有对应镜像的就不列出来，别给一个点了不管用的选项。 */
    fun mirrorOptions(family: PkgFamily, distroId: String?): List<MirrorOption> {
        val base = mutableListOf(MirrorOption(M_OFFICIAL, "官方源"))
        base += MirrorOption(M_TUNA, "清华 TUNA")
        when (family) {
            PkgFamily.TERMUX, PkgFamily.ALPINE -> {
                base += MirrorOption(M_ALIYUN, "阿里云"); base += MirrorOption(M_USTC, "中科大")
            }
            PkgFamily.DEBIAN -> {
                // Kali 阿里没镜像，只有清华/中科大
                if (distroId != "kali") base += MirrorOption(M_ALIYUN, "阿里云")
                base += MirrorOption(M_USTC, "中科大")
            }
            PkgFamily.ARCH, PkgFamily.VOID, PkgFamily.FEDORA, PkgFamily.SUSE ->
                base += MirrorOption(M_USTC, "中科大")
            PkgFamily.UNKNOWN -> {}
        }
        return base
    }

    fun currentMirror(ctx: Context, envId: String): String =
        ctx.getSharedPreferences(UI_PREFS, Context.MODE_PRIVATE).getString(KEY_MIRROR + envId, M_OFFICIAL) ?: M_OFFICIAL

    /**
     * 换源。**纯宿主侧文件操作**，不进容器、不联网，所以立刻生效、失败也看得见原因。
     * @return null=成功；非 null=失败原因。
     */
    fun applyMirror(ctx: Context, envId: String, mirrorId: String): String? {
        val err = try {
            when (envId) {
                EnvRegistry.TERMUX -> applyTermux(ctx, mirrorId)
                EnvRegistry.SYSTEM -> "系统终端没有软件源（它就是安卓自己，不装 Linux 包）"
                else -> {
                    val spec = EnvRegistry.spec(ctx, envId) ?: return "找不到这个环境"
                    val rootfs = EnvRegistry.distroRootfs(ctx, envId)
                    if (!rootfs.isDirectory) return "这个环境还没装好"
                    when (spec.family) {
                        PkgFamily.DEBIAN -> applyDebianFamily(rootfs, spec, mirrorId)
                        PkgFamily.ALPINE -> applyAlpine(rootfs, mirrorId)
                        PkgFamily.ARCH -> applyArch(rootfs, mirrorId)
                        PkgFamily.VOID -> applyVoid(rootfs, mirrorId)
                        PkgFamily.FEDORA -> applyRpm(rootfs, spec, mirrorId)
                        PkgFamily.SUSE -> applySuse(rootfs, mirrorId)
                        else -> "这个环境的包管理器我还不认识，换不了源"
                    }
                }
            }
        } catch (e: Exception) {
            "换源失败：${e.message ?: e.javaClass.simpleName}"
        }
        if (err == null) {
            ctx.getSharedPreferences(UI_PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_MIRROR + envId, mirrorId).apply()
        }
        return err
    }

    // ---- Termux ----
    private fun applyTermux(ctx: Context, mirrorId: String): String? {
        val base = when (mirrorId) {
            M_TUNA -> "$TUNA/termux/apt"
            M_ALIYUN -> "$ALIYUN/termux/apt"
            M_USTC -> "$USTC/termux/apt"
            else -> "https://packages.termux.dev/apt"
        }
        val prefix = TerminalEnv.prefixDir(ctx)
        if (!prefix.isDirectory) return "Termux 环境还没装好"
        val f = File(prefix, "etc/apt/sources.list")
        f.parentFile?.mkdirs()
        f.writeText("# Arix 一键换源\ndeb $base/termux-main stable main\n")
        return null
    }

    // ---- Debian / Ubuntu / Kali ----
    /**
     * 三家路径不同（debian / ubuntu-ports / kali），版本代号从容器里读——写死 codename 才是真的坑：
     * 上游镜像滚一版，用户的源就指到不存在的套件上了。
     *
     * arm64 的 Ubuntu 走 **ports.ubuntu.com/ubuntu-ports**，不是 archive.ubuntu.com（那只有 x86），
     * 用错整个 apt 都 404 —— 这条是 arm 上装 Ubuntu 最常见的翻车点。
     */
    /** Debian 系一份源的构成（提到函数外，好让 [body822] 也能用同一份）。 */
    private data class Src(
        val name: String,
        val base: String,
        val secBase: String?,
        val suites: List<String>,
        val comps: String,
    )

    private fun applyDebianFamily(rootfs: File, spec: DistroSpec, mirrorId: String): String? {
        val os = readOsRelease(rootfs)
        val idLike = (os["ID"] ?: "") + " " + (os["ID_LIKE"] ?: "")
        val codename = os["VERSION_CODENAME"] ?: os["DEBIAN_CODENAME"] ?: ""

        val src: Src = when {
            idLike.contains("kali") || spec.id == "kali" -> {
                val b = when (mirrorId) {
                    M_TUNA -> "$TUNA/kali"; M_USTC -> "$USTC/kali"; else -> "http://http.kali.org/kali"
                }
                Src("kali", b, null, listOf("kali-rolling"), "main contrib non-free non-free-firmware")
            }
            idLike.contains("ubuntu") -> {
                val cn = codename.ifBlank { "noble" }
                val b = when (mirrorId) {
                    M_TUNA -> "$TUNA/ubuntu-ports"; M_ALIYUN -> "$ALIYUN/ubuntu-ports"
                    M_USTC -> "$USTC/ubuntu-ports"; else -> "http://ports.ubuntu.com/ubuntu-ports"
                }
                Src("ubuntu", b, b, listOf(cn, "$cn-updates", "$cn-security", "$cn-backports"), "main restricted universe multiverse")
            }
            else -> {
                val cn = codename.ifBlank { "stable" }
                val b = when (mirrorId) {
                    M_TUNA -> "$TUNA/debian"; M_ALIYUN -> "$ALIYUN/debian"
                    M_USTC -> "$USTC/debian"; else -> "http://deb.debian.org/debian"
                }
                val sec = when (mirrorId) {
                    M_TUNA -> "$TUNA/debian-security"; M_ALIYUN -> "$ALIYUN/debian-security"
                    M_USTC -> "$USTC/debian-security"; else -> "http://deb.debian.org/debian-security"
                }
                Src("debian", b, sec, listOf(cn, "$cn-updates"), "main contrib non-free non-free-firmware")
            }
        }

        // 新版镜像（Ubuntu 24.04 / Debian trixie）默认用 deb822 的 .sources 文件；旧的用 sources.list。
        // 哪个存在改哪个，两个都在就都写（apt 会合并，重复条目只是多一次 GET，不会出错）。
        val sourcesD = File(rootfs, "etc/apt/sources.list.d")
        // **只改发行版自带的那一份**：原来是把 sources.list.d 下每个 .sources 都覆盖成同一份内容，
        // 用户自己加的 nodesource / docker / 第三方 PPA 会被静默抹掉。按文件名白名单认自带源，
        // 一份都认不出来时才新建我们自己的（绝不去动别人的文件）。
        val deb822 = sourcesD.listFiles()
            ?.filter { it.name.endsWith(".sources") && isDistroOwnedSources(it.name, src.name) }
            .orEmpty()
        val oneLine = buildString {
            append("# Arix 一键换源\n")
            for (s in src.suites) {
                val b = if (s.endsWith("-security") && src.name == "debian") src.secBase ?: src.base else src.base
                append("deb $b $s ${src.comps}\n")
            }
        }
        val hasAnySources = sourcesD.isDirectory && sourcesD.listFiles()?.any { it.name.endsWith(".sources") } == true
        if (deb822.isNotEmpty()) {
            val body = body822(src)
            deb822.forEach { runCatching { it.writeText(body) } }
        } else if (hasAnySources) {
            // 目录里只有第三方源：别碰它们，自己新开一份
            runCatching {
                sourcesD.mkdirs()
                File(sourcesD, "arix-mirror.sources").writeText(body822(src))
            }
        }
        File(rootfs, "etc/apt/sources.list").let {
            it.parentFile?.mkdirs()
            // deb822 已经写过就别再来一份重复的，只留个注释说明
            it.writeText(if (hasAnySources) "# Arix：源已写在 /etc/apt/sources.list.d/ 里\n" else oneLine)
        }
        return null
    }

    /** deb822 `.sources` 正文。 */
    private fun body822(src: Src): String = buildString {
        append("# Arix 一键换源\n")
        append("Types: deb\n")
        append("URIs: ${src.base}\n")
        append("Suites: ${src.suites.filterNot { it.endsWith("-security") && src.name == "debian" }.joinToString(" ")}\n")
        append("Components: ${src.comps}\n")
        append("Signed-By: /usr/share/keyrings/${src.name}-archive-keyring.gpg\n")
        if (src.name == "debian" && src.secBase != null) {
            append("\nTypes: deb\nURIs: ${src.secBase}\n")
            append("Suites: ${src.suites.first()}-security\n")
            append("Components: ${src.comps}\n")
            append("Signed-By: /usr/share/keyrings/debian-archive-keyring.gpg\n")
        }
    }

    /**
     * 这个 `.sources` 是不是发行版自带的（可以安全覆盖），而不是用户自己加的第三方仓库。
     * 上游的命名很固定：ubuntu.sources / debian.sources / kali.sources / <distro>.sources，
     * 外加 Debian 的 security 那份。认不出来的一律当第三方，不动。
     */
    private fun isDistroOwnedSources(fileName: String, distro: String): Boolean {
        val base = fileName.removeSuffix(".sources").lowercase()
        return base == distro || base == "$distro-security" ||
            base in setOf("ubuntu", "debian", "kali", "system", "official", "arix-mirror")
    }

    // ---- Alpine ----
    /** 分支号（v3.21 / edge）从**原文件里读**：镜像滚版本时不至于把用户指到不存在的分支。 */
    private fun applyAlpine(rootfs: File, mirrorId: String): String? {
        val base = when (mirrorId) {
            M_TUNA -> "$TUNA/alpine"; M_ALIYUN -> "$ALIYUN/alpine"
            M_USTC -> "$USTC/alpine"; else -> "https://dl-cdn.alpinelinux.org/alpine"
        }
        val f = File(rootfs, "etc/apk/repositories")
        val branch = f.takeIf { it.isFile }?.readLines().orEmpty()
            .firstOrNull { it.isNotBlank() && !it.startsWith("#") }
            ?.trimEnd('/')?.split('/')?.dropLast(1)?.lastOrNull()
            ?: "latest-stable"
        f.parentFile?.mkdirs()
        f.writeText("$base/$branch/main\n$base/$branch/community\n")
        return null
    }

    // ---- Arch Linux ARM ----
    private fun applyArch(rootfs: File, mirrorId: String): String? {
        val line = when (mirrorId) {
            M_TUNA -> "Server = $TUNA/archlinuxarm/\$arch/\$repo"
            M_USTC -> "Server = $USTC/archlinuxarm/\$arch/\$repo"
            else -> "Server = http://mirror.archlinuxarm.org/\$arch/\$repo"
        }
        val f = File(rootfs, "etc/pacman.d/mirrorlist")
        f.parentFile?.mkdirs()
        f.writeText("# Arix 一键换源\n$line\n")
        return null
    }

    // ---- Void ----
    private fun applyVoid(rootfs: File, mirrorId: String): String? {
        val base = when (mirrorId) {
            M_TUNA -> "$TUNA/voidlinux/current"; M_USTC -> "$USTC/voidlinux/current"
            else -> "https://repo-default.voidlinux.org/current"
        }
        val f = File(rootfs, "etc/xbps.d/00-repository-main.conf")
        f.parentFile?.mkdirs()
        f.writeText("repository=$base\n")
        return null
    }

    // ---- Fedora / AlmaLinux（.repo 前缀替换）----
    /**
     * 照搬各家换源教程那条 sed：注释掉 `metalink=`/`mirrorlist=`（不然 dnf 还是去问官方要镜像列表），
     * 把注释掉的 `#baseurl=` 放出来并换成镜像站。回官方源就把这套反过来。
     */
    private fun applyRpm(rootfs: File, spec: DistroSpec, mirrorId: String): String? {
        val dir = File(rootfs, "etc/yum.repos.d")
        val files = dir.listFiles()?.filter { it.isFile && it.name.endsWith(".repo") }.orEmpty()
        if (files.isEmpty()) return "没找到 /etc/yum.repos.d/*.repo，换不了源"
        val isAlma = spec.id.contains("alma") || files.any { it.name.contains("almalinux") }
        val mirrorBase = when (mirrorId) {
            M_TUNA -> if (isAlma) "$TUNA/almalinux" else "$TUNA/fedora"
            M_USTC -> if (isAlma) "$USTC/almalinux" else "$USTC/fedora"
            else -> null   // 官方
        }
        // 官方的 baseurl 前缀（换回官方时用得上）
        val officialBases = if (isAlma)
            listOf("https://repo.almalinux.org/almalinux")
        else
            listOf("https://download.example/pub/fedora/linux", "http://download.example/pub/fedora/linux")

        for (f in files) {
            val out = f.readLines().map { raw ->
                var line = raw
                if (mirrorBase != null) {
                    if (line.startsWith("metalink=") || line.startsWith("mirrorlist=")) line = "#$line"
                    if (line.startsWith("#baseurl=")) line = line.removePrefix("#")
                    for (ob in officialBases) if (line.startsWith("baseurl=")) line = line.replace(ob, mirrorBase)
                    // 已经指向别的镜像站的，也统一拨回来
                    line = line.replace("$TUNA/fedora", mirrorBase).replace("$USTC/fedora", mirrorBase)
                        .replace("$TUNA/almalinux", mirrorBase).replace("$USTC/almalinux", mirrorBase)
                } else {
                    if (line.startsWith("#metalink=") || line.startsWith("#mirrorlist=")) line = line.removePrefix("#")
                    if (line.startsWith("baseurl=") && (line.contains("tuna") || line.contains("ustc")))
                        line = "#$line"
                }
                line
            }
            runCatching { f.writeText(out.joinToString("\n") + "\n") }
        }
        return null
    }

    // ---- openSUSE ----
    private fun applySuse(rootfs: File, mirrorId: String): String? {
        val dir = File(rootfs, "etc/zypp/repos.d")
        val files = dir.listFiles()?.filter { it.isFile && it.name.endsWith(".repo") }.orEmpty()
        if (files.isEmpty()) return "没找到 /etc/zypp/repos.d/*.repo，换不了源"
        val official = "download.opensuse.org"
        val mirror = when (mirrorId) {
            M_TUNA -> "mirrors.tuna.tsinghua.edu.cn/opensuse"
            M_USTC -> "mirrors.ustc.edu.cn/opensuse"
            else -> null
        }
        for (f in files) {
            val text = f.readText()
            val replaced = if (mirror != null) {
                text.replace("$official/", "$mirror/")
                    .replace("mirrors.tuna.tsinghua.edu.cn/opensuse/", "$mirror/")
                    .replace("mirrors.ustc.edu.cn/opensuse/", "$mirror/")
            } else {
                text.replace("mirrors.tuna.tsinghua.edu.cn/opensuse/", "$official/")
                    .replace("mirrors.ustc.edu.cn/opensuse/", "$official/")
            }
            runCatching { f.writeText(replaced) }
        }
        return null
    }

    // ============================================================
    // 工具
    // ============================================================
    /** 读容器里的 /etc/os-release 成 map（值去引号）。读不到就是空 map，调用方各自兜底。 */
    fun readOsRelease(rootfs: File): Map<String, String> {
        val f = File(rootfs, "etc/os-release").takeIf { it.isFile && it.length() < 64 * 1024 }
            ?: File(rootfs, "usr/lib/os-release").takeIf { it.isFile && it.length() < 64 * 1024 }
            ?: return emptyMap()
        return try {
            f.readLines().mapNotNull { line ->
                val i = line.indexOf('=')
                if (i <= 0 || line.startsWith("#")) null
                else line.substring(0, i).trim() to line.substring(i + 1).trim().trim('"', '\'')
            }.toMap()
        } catch (e: Exception) {
            Log.w(TAG, "读 os-release 失败：${e.message}"); emptyMap()
        }
    }

    /** 容器里自报的名字（`PRETTY_NAME`），给 UI 显示「你现在装的其实是哪一版」。 */
    fun prettyName(ctx: Context, envId: String): String? {
        if (envId == EnvRegistry.TERMUX || envId == EnvRegistry.SYSTEM) return null
        val os = readOsRelease(EnvRegistry.distroRootfs(ctx, envId))
        return os["PRETTY_NAME"] ?: os["NAME"]
    }
}
