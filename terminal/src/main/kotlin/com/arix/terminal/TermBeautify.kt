package com.arix.terminal

import android.content.Context
import android.util.Log
import java.io.File

/**
 * 终端美化 —— **我们自己的一套**，不去装 oh-my-zsh / powerlevel10k 那些几十 MB、还要 Nerd Font 的框架。
 *
 * 三条设计原则（都是被坑出来的）：
 *  1. **不要 Nerd Font**：手表上装字体麻烦、渲染还常出方块。所以「胶囊」这种 powerline 观感一律用
 *     **反色背景块 + 半格分隔符**做，任何等宽字体都能画对；绝不用 U+E0B0 那类私有区图标。
 *  2. **一份配置管三种 shell**：bash / zsh / 安卓自带的 mksh 共用 `~/.arixrc.sh`（内部按
 *     `$ZSH_VERSION`/`$BASH_VERSION` 分支），fish 语法完全不同、单独写 `config.fish`。
 *  3. **不劫持用户的配置**：我们只写自己的 `~/.arixrc.sh`，然后在 `.bashrc`/`.zshrc` 里插一行
 *     `source`（带标记，幂等）。用户自己的内容一个字都不动，关掉美化就是把那行删掉。
 *
 * 「学 fish」学的是**体验**不是外观：fish 最好用的是**敲一半就提示历史里的整条命令** + 开箱即用的补全。
 * 在 bash/zsh 上用 `history-search-backward` 绑定方向键把这条复刻出来（敲前缀→↑ 直接跳到匹配的历史），
 * 再打开补全和 autocd。真装了 fish 的话就用它原生的自动建议，我们只负责把提示符和配色接上。
 */
object TermBeautify {

    private const val TAG = "TermBeautify"
    private const val UI_PREFS = "term_ui"
    private const val KEY_STYLE = "prompt_style"
    private const val KEY_GREETING = "prompt_greeting"
    private const val MARKER = "# >>> Arix prompt >>>"
    private const val RC_NAME = ".arixrc.sh"

    const val STYLE_OFF = "off"

    data class PromptStyle(val id: String, val label: String, val desc: String, val sample: String)

    /** 预设。sample 用纯文本画个大概，给设置页当预览（真终端里是带色的）。 */
    val STYLES: List<PromptStyle> = listOf(
        PromptStyle(STYLE_OFF, "不美化", "用发行版自带的提示符，什么都不改", "root@localhost:~#"),
        PromptStyle("clean", "纯净", "只有当前目录和一个箭头，最省地方（手表首选）", "~/code ❯"),
        PromptStyle("arix", "Arix", "目录 + git 分支 + 上条命令失败时标红，单行", "▸ ~/code  main ❯"),
        PromptStyle("flow", "双行流", "上行放信息、下行只留输入位，长路径也不挤", "╭─ ubuntu  ~/code  main\n╰─❯"),
        PromptStyle("capsule", "胶囊", "反色色块拼成的段落式提示符（无需 Nerd Font）", " ubuntu  ~/code ❯"),
    )

    fun selectedStyle(ctx: Context): String =
        ctx.getSharedPreferences(UI_PREFS, Context.MODE_PRIVATE).getString(KEY_STYLE, STYLE_OFF) ?: STYLE_OFF

    fun greetingEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(UI_PREFS, Context.MODE_PRIVATE).getBoolean(KEY_GREETING, true)

    fun setGreeting(ctx: Context, on: Boolean) {
        ctx.getSharedPreferences(UI_PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_GREETING, on).apply()
    }

    // ============================================================
    // 落地：把配置写进「某个环境」的家目录
    // ============================================================
    /** 环境的家目录在宿主上的真实位置（proot `-r` 之下 guest 路径就是 rootfs 里的同名路径）。 */
    internal fun homeOf(ctx: Context, envId: String): File? = when (envId) {
        EnvRegistry.TERMUX -> TerminalEnv.homeDir(ctx).takeIf { it.isDirectory || it.mkdirs() }
        EnvRegistry.SYSTEM -> TerminalEnv.systemHome(ctx)
        else -> {
            val spec = EnvRegistry.spec(ctx, envId)
            val root = EnvRegistry.distroRootfs(ctx, envId)
            if (spec != null && root.isDirectory)
                File(root, spec.home.trimStart('/')).also { it.mkdirs() }
            else null
        }
    }

    /**
     * 应用（或关闭）美化到指定环境。**下次起会话生效**（提示符是 shell 启动时读的）。
     * @return null=成功；非 null=失败原因。
     */
    fun apply(ctx: Context, envId: String, styleId: String): String? {
        val home = homeOf(ctx, envId) ?: return "这个环境还没装好，先装好再美化"
        ctx.getSharedPreferences(UI_PREFS, Context.MODE_PRIVATE).edit().putString(KEY_STYLE, styleId).apply()
        return try {
            if (styleId == STYLE_OFF) {
                runCatching { File(home, RC_NAME).delete() }
                unhook(File(home, ".bashrc")); unhook(File(home, ".zshrc"))
                unhook(File(home, ".bash_profile")); unhook(File(home, ".mkshrc"))
                runCatching { File(home, ".config/fish/config.fish").delete() }
                null
            } else {
                val envLabel = EnvRegistry.labelOf(ctx, envId)
                File(home, RC_NAME).writeText(shRc(styleId, envLabel, greetingEnabled(ctx)))
                // bash：登录 shell 只读 .bash_profile，交互非登录只读 .bashrc —— 两个都要挂，
                // 且 .bash_profile 里要把 .bashrc 也带上（否则两条路径行为不一致，是 bash 的经典坑）
                hook(File(home, ".bashrc"), ". \"\$HOME/$RC_NAME\"")
                hook(File(home, ".bash_profile"), "[ -f \"\$HOME/.bashrc\" ] && . \"\$HOME/.bashrc\"")
                hook(File(home, ".zshrc"), ". \"\$HOME/$RC_NAME\"")
                // 安卓系统终端是 mksh，交互时读 $ENV 指向的文件（TerminalEnv 已把 ENV 指到这里）
                if (envId == EnvRegistry.SYSTEM) hook(File(home, ".mkshrc"), ". \"\$HOME/$RC_NAME\"")
                File(home, ".config/fish").mkdirs()
                File(home, ".config/fish/config.fish").writeText(fishRc(styleId, envLabel, greetingEnabled(ctx)))
                null
            }
        } catch (e: Exception) {
            Log.w(TAG, "写美化配置失败：${e.message}")
            "写配置失败：${e.message ?: e.javaClass.simpleName}"
        }
    }

    private const val MARKER_END = "# <<< Arix prompt <<<"

    /**
     * 幂等挂钩：文件里已经有我们的标记块就整块替换，没有就追加，用户自己的内容一字不动。
     *
     * ⚠️ 「起始标记在、结束标记不在」这种残局必须单独处理：上次写到一半崩了、或者用户手删了结束标记，
     * 都会走到这里。此时**绝不能**按「起始标记之后全归我们」去截 —— 后面跟着的可能是用户自己的配置，
     * 也可能是排在后面的 `# >>> Arix fetch >>>` 整块，一截就是静默删除用户内容。
     */
    private fun hook(f: File, line: String) {
        val block = "$MARKER\n$line\n$MARKER_END\n"
        val old = if (f.isFile) runCatching { f.readText() }.getOrDefault("") else ""
        val text = when {
            !old.contains(MARKER) ->
                (if (old.isBlank()) "" else old.trimEnd() + "\n\n") + block
            old.contains(MARKER_END) ->
                old.substringBefore(MARKER) + block + old.substringAfter(MARKER_END, "").removePrefix("\n")
            else -> {
                // 残局：只摘掉那一行孤儿起始标记，其余一字不动，新块追加到末尾。
                // 残留的旧提示符行留着是故意的 —— 我们没法可靠区分它和用户自己写的内容，
                // 宁可留一行垃圾让用户看见并自己删，也不替他做删除决定。
                Log.w(TAG, "${f.name} 的 Arix 标记块缺结束标记，保留原有内容、只追加新块")
                val kept = (old.substringBefore(MARKER) + old.substringAfter(MARKER).removePrefix("\n")).trimEnd()
                (if (kept.isBlank()) "" else kept + "\n\n") + block
            }
        }
        f.parentFile?.mkdirs()
        f.writeText(text)
    }

    private fun unhook(f: File) {
        if (!f.isFile) return
        val old = runCatching { f.readText() }.getOrDefault("")
        if (!old.contains(MARKER)) return
        val text = if (old.contains(MARKER_END)) {
            old.substringBefore(MARKER).trimEnd() + "\n" + old.substringAfter(MARKER_END, "").removePrefix("\n")
        } else {
            // 同 hook()：缺结束标记时只摘孤儿起始标记行，后面的内容一概不动。
            Log.w(TAG, "${f.name} 的 Arix 标记块缺结束标记，只摘掉起始标记、保留其余内容")
            old.substringBefore(MARKER) + old.substringAfter(MARKER).removePrefix("\n")
        }
        runCatching { f.writeText(text) }
    }

    // ============================================================
    // 生成的 shell 配置
    // ============================================================
    // 配色统一走 256 色索引，任何终端都认；不用 24 位真彩，省得老 TERM 下变成乱码。
    private const val C_DIR = "38;5;81"      // 青
    private const val C_GIT = "38;5;114"     // 绿
    private const val C_ENV = "38;5;177"     // 紫
    private const val C_ERR = "38;5;203"     // 红
    private const val C_DIM = "38;5;245"     // 灰
    private const val C_ARROW = "38;5;39"    // 蓝

    // ============================================================
    // shell integration 语义标记（OSC 133 + OSC 7）
    // ============================================================
    // 目的：让 App 端知道「哪几行是提示符、命令输出从哪行开始、上条命令退出码几、cwd 在哪」，
    // 这是上滑跳上一个提示符、长按复制整段输出、新标签继承 cwd、命令失败高亮的地基。
    // 终端侧的解析在 TerminalEmulator.doOscSetTextParameters()（case 7 / case 133）。
    //
    //   OSC 133;A       提示符开始         OSC 133;A;k=s  多行提示符的「续行」
    //   OSC 133;B       提示符结束/开始输入 OSC 133;C      命令开始执行（输出开始）
    //   OSC 133;D;<码>  命令结束            OSC 7;file://<host><path>  汇报 cwd
    //
    // 一律用 BEL(\a) 收尾，比 ESC \ 少一层反斜杠转义的麻烦，终端两种都认。
    //
    // ⚠️ 提示符里的不可见字符必须按各 shell 的规矩包起来，否则光标位置算错（表现为行首打字覆盖提示符）：
    //    bash 用 \[..\]、zsh 用 %{..%}、mksh/dash 两者都不认（它们压根不算提示符宽度）就直接塞真字节。
    //    这跟上面颜色转义踩过的是同一个坑，写法照抄同一套。
    private const val SEQ_A = "133;A"        // 提示符开始
    private const val SEQ_AK = "133;A;k=s"   // 多行提示符的续行（不标的话将来跳转会落错行）
    private const val SEQ_B = "133;B"        // 提示符结束 / 命令输入开始

    /** bash：PS1 里 \[..\] 包住零宽内容，`\e`/`\a` 由 bash 自己解释。 */
    private fun bashMark(seq: String) = "\\[\\e]$seq\\a\\]"

    /** zsh：PROMPT 里用 %{..%} 声明零宽；序列本体放在变量里（PROMPT_SUBST 已开，每次展开）。 */
    private fun zshMark(varName: String) = "%{\$$varName%}"

    /** mksh/dash/ash：`${_E}`/`${_B}` 是外面用 printf 造好的真 ESC / BEL 字节。 */
    private fun plainMark(seq: String) = "\${_E}]$seq\${_B}"

    /**
     * zsh 的钩子：`precmd` 发 D（退出码）+ OSC 7，`preexec` 发 C。
     * A/B 在 PROMPT 里（见 zshPrompt），因为多行提示符的续行标记只能待在提示符字符串里。
     */
    private fun zshIntegration(): String = """
        |  # ── shell integration：让 App 认得提示符/命令/输出/退出码/cwd ──
        |  _arix_a=${'$'}'\e]$SEQ_A\a'; _arix_ak=${'$'}'\e]$SEQ_AK\a'; _arix_b=${'$'}'\e]$SEQ_B\a'
        |  autoload -Uz add-zsh-hook 2>/dev/null
        |  __arix_precmd() {
        |    __arix_ec=${'$'}?   # 必须是第一条语句：${'$'}? 被后面任何一条命令一冲就取不回来了
        |    print -n "\e]133;D;${'$'}{__arix_ec}\a"
        |    __arix_osc7   # 完整 percent 编码 + 不发 hostname，见公共段 __arix_urlenc
        |  }
        |  __arix_preexec() { print -n "\e]133;C\a"; }
        |  add-zsh-hook precmd __arix_precmd 2>/dev/null
        |  add-zsh-hook preexec __arix_preexec 2>/dev/null
        |""".trimMargin()

    /**
     * bash 的钩子：没有原生 precmd/preexec —— precmd 用 `PROMPT_COMMAND` 顶，preexec 用 `trap DEBUG` 顶。
     * ⚠️ 两个必须注意的点，都在下面代码里落实了：
     *  1. `$?` 只能在 PROMPT_COMMAND 的**第一条语句**里取，而且我们的钩子得排在别人的钩子**前面**；
     *  2. DEBUG trap 每条命令都会触发（包括 PROMPT_COMMAND 自己），用一个「armed」标志保证一轮只发一次 C。
     *
     * ⚠️ **已知缺口：`( echo sub )` 这类子 shell 命令不发 C**（`true`/`{ }`/`if`/`for`/`while`/`$( )`/
     * `cmd &`/管道都正常发 1 个）。根因是 `( list )` 是复合命令、不是简单命令，父 shell 的 DEBUG 不为它触发。
     *
     * **权衡后决定不开 `set -o functrace` 来修它**：functrace 会让 DEBUG 进子 shell，
     * 而 PS1 里的 `$(arix_git_branch)` **每画一次提示符就要开一个子 shell** —— 那时 armed 恰好是 1，
     * 于是用户还没敲命令就先发一个假的 C。等于把「罕见地少一个 C」换成「每个提示符多一个错的 C」，
     * 后者会直接毁掉「复制整段输出」的起点判定。
     * 想靠 `$BASH_SUBSHELL` 区分也不成立：子 shell 命令和 PS1 命令替换都是 `BASH_SUBSHELL > 0`，分不开。
     * 结论：宁可漏标子 shell 命令的起点，也不能污染主路径。真要修得换条路（比如靠 OSC 133;C 由命令本身发）。
     */
    private fun bashIntegration(): String = """
        |  # ── shell integration：让 App 认得提示符/命令/输出/退出码/cwd ──
        |  __arix_prompt_cmd() {
        |    __arix_ec=${'$'}?   # 必须是第一条语句：${'$'}? 被后面任何一条命令一冲就取不回来了
        |    printf '\033]133;D;%s\a' "${'$'}__arix_ec"
        |    __arix_osc7   # 完整 percent 编码 + 不发 hostname，见公共段 __arix_urlenc
        |    __arix_armed=1
        |  }
        |  __arix_preexec() {
        |    [ -n "${'$'}__arix_armed" ] || return 0                      # 一轮只发一次 C
        |    case "${'$'}BASH_COMMAND" in __arix_prompt_cmd*) return 0 ;; esac
        |    __arix_armed=
        |    printf '\033]133;C\a'
        |  }
        |  # 得插在 PROMPT_COMMAND 最前面，排在别人后面的话 ${'$'}? 早被冲掉了
        |  case "${'$'}{PROMPT_COMMAND}" in
        |    *__arix_prompt_cmd*) ;;
        |    *) PROMPT_COMMAND="__arix_prompt_cmd${'$'}{PROMPT_COMMAND:+;${'$'}PROMPT_COMMAND}" ;;
        |  esac
        |  # ── preexec 的 DEBUG trap：**必须挂进 PROMPT_COMMAND 装，不能在这儿直接 trap** ──
        |  # DEBUG trap 全局只有一个，直接 trap 会把 bash-preexec / Atuin / 各家 shell integration
        |  # 装的那个静默顶掉。但探测不能在这里做：bash 在 **source 进来的文件**里会屏蔽 DEBUG trap
        |  # 的可见性（和函数同一套作用域规则）—— 实测在 rc 里 `trap -p DEBUG` **恒为空**，
        |  # 读不到别人的 trap，于是「探测后再决定」在这一层根本无从谈起（函数里同样读不到、
        |  # 而且在函数里 trap 了也不持久）。PROMPT_COMMAND 是在顶层上下文求值的，那儿才读得到、装得住。
        |  # 所以把「探测 + 安装」写成一段**内联字符串**挂进 PROMPT_COMMAND，第一次画提示符时跑一次：
        |  #   · 已经是我们的 → 什么都不做（幂等）
        |  #   · 本来就没有   → 直接装
        |  #   · 已有别人的   → 串起来，先跑人家的、再跑我们的
        |  # 拆 `trap -p` 的输出（形如 trap -- '<命令>' DEBUG）时，命令里若还带单引号说明有转义，
        |  # 拆不干净会把别人的钩子跑坏 —— 这种情况让步：保留别人的、不装我们的
        |  # （代价只是这个 shell 没有 C 标记，好过弄坏别人的 shell）。
        |  __arix_sq="'"   # 单引号存进变量：下面整段是单引号包的，里面不能再直接出现单引号
        |  __arix_dbg_install='if [ -z "${'$'}__arix_dbg_done" ]; then
        |__arix_dbg_done=1
        |__arix_dbg=${'$'}(trap -p DEBUG)
        |case "${'$'}__arix_dbg" in
        |  *__arix_preexec*) ;;
        |  "") trap "__arix_preexec" DEBUG ;;
        |  *)
        |    __arix_dbg=${'$'}{__arix_dbg#trap -- ${'$'}__arix_sq}
        |    __arix_dbg=${'$'}{__arix_dbg%${'$'}__arix_sq DEBUG}
        |    case "${'$'}__arix_dbg" in
        |      *${'$'}__arix_sq*) ;;
        |      *) trap "${'$'}{__arix_dbg}; __arix_preexec" DEBUG ;;
        |    esac ;;
        |esac
        |unset __arix_dbg
        |fi'
        |  case "${'$'}PROMPT_COMMAND" in
        |    *__arix_dbg_done*) ;;
        |    *) PROMPT_COMMAND="${'$'}__arix_dbg_install
        |${'$'}PROMPT_COMMAND" ;;
        |  esac
        |""".trimMargin()

    /**
     * bash / zsh / mksh 通用的 rc。
     *
     * 提示符要按 shell 分开写：bash 用 `\[..\]` 包住不可见字符，zsh 用 `%{..%}`——**包错了行光标位置就算错**，
     * 表现为「行首打字覆盖提示符」，这是自写提示符最常见的翻车点，所以两套各写各的、不图省事共用。
     */
    private fun shRc(styleId: String, envLabel: String, greeting: Boolean): String {
        val sb = StringBuilder()
        sb.append("# Arix 终端美化（由 App 生成，改风格会覆盖本文件；不想要就在「外观」页选「不美化」）\n")
        sb.append("# 手动定制建议写在 ~/.bashrc 我们这段标记之外的地方，不会被动。\n\n")

        // ---- fish 式体验：历史前缀搜索 + 补全 + 常用别名 ----
        sb.append(
            """
            # ── 通用体感（学 fish：敲一半按 ↑ 直接在历史里按前缀找） ──
            HISTSIZE=10000
            HISTFILESIZE=20000
            export HISTSIZE HISTFILESIZE
            alias ll='ls -alh'
            alias la='ls -A'
            # 点号别名不是每种 shell 都收（安卓的 mksh 会挑刺），吞掉报错别在开场刷红字
            alias ..='cd ..' 2>/dev/null
            alias ...='cd ../..' 2>/dev/null
            if ls --color=auto >/dev/null 2>&1; then
              alias ls='ls --color=auto'
              alias grep='grep --color=auto'
            fi

            arix_git_branch() {
              command -v git >/dev/null 2>&1 || return 0
              _b=`git symbolic-ref --quiet --short HEAD 2>/dev/null` || _b=`git rev-parse --short HEAD 2>/dev/null` || return 0
              [ -n "${'$'}_b" ] && printf ' %s' "${'$'}_b"
            }

            # ── OSC 7 汇报 cwd 用的 percent 编码（bash/zsh/mksh 共用，纯 POSIX 写法） ──
            # 只放行 unreserved（A-Za-z0-9 - . _ ~ /），其余一律编成 %XX。
            # 目录名除 / 和 NUL 外可含**任意字节**，不编码的话
            #   mkdir ${'$'}'evil\e]0;pwned\a' && cd evil*
            # 一进去，OSC 7 就在那个 BEL 处提前结束，后半段字节被终端当成**独立的转义序列执行**。
            # 实现放在子 shell ( ) 里：LC_ALL=C 让 ${'$'}{str#?} 按**字节**切
            # （多字节 UTF-8 必须逐字节编码，否则编出来的 %XX 是错的），且 LC_ALL 不会漏到外面。
            __arix_urlenc() (
              LC_ALL=C
              str="${'$'}1"
              while [ -n "${'$'}str" ]; do
                safe="${'$'}{str%%[!A-Za-z0-9/._~-]*}"   # 开头连续的一段安全字符，整段直接输出
                if [ -n "${'$'}safe" ]; then
                  printf '%s' "${'$'}safe"
                  str="${'$'}{str#"${'$'}safe"}"
                else
                  printf '%%%02X' "'${'$'}str"           # "'x" = x 的字节值（POSIX printf）
                  str="${'$'}{str#?}"
                fi
              done
            )

            # 整条 OSC 7。绝大多数路径全是安全字符，case 的快路径直接打、连子 shell 都不用 fork；
            # 只有真含特殊字节时才走上面那个逐字节的慢路径。（每画一次提示符就要跑一遍，不能大手大脚。）
            __arix_osc7() {
              case ${'$'}PWD in
                *[!A-Za-z0-9/._~-]*) printf '\033]7;file://%s\a' "${'$'}(__arix_urlenc "${'$'}PWD")" ;;
                *) printf '\033]7;file://%s\a' "${'$'}PWD" ;;
              esac
            }

            """.trimIndent()
        ).append("\n")

        if (greeting) sb.append(greetingSh(envLabel)).append("\n")

        // ---- zsh ----
        sb.append("if [ -n \"\$ZSH_VERSION\" ]; then\n")
        sb.append("  setopt PROMPT_SUBST 2>/dev/null\n")
        sb.append("  setopt AUTO_CD 2>/dev/null\n")
        sb.append("  autoload -Uz compinit 2>/dev/null && compinit -u 2>/dev/null\n")
        sb.append("  autoload -U up-line-or-beginning-search down-line-or-beginning-search 2>/dev/null\n")
        sb.append("  zle -N up-line-or-beginning-search 2>/dev/null\n")
        sb.append("  zle -N down-line-or-beginning-search 2>/dev/null\n")
        sb.append("  bindkey '^[[A' up-line-or-beginning-search 2>/dev/null\n")
        sb.append("  bindkey '^[[B' down-line-or-beginning-search 2>/dev/null\n")
        sb.append("  for _p in /usr/share/zsh-autosuggestions/zsh-autosuggestions.zsh \$PREFIX/share/zsh-autosuggestions/zsh-autosuggestions.zsh; do [ -f \"\$_p\" ] && . \"\$_p\"; done\n")
        sb.append("  for _p in /usr/share/zsh-syntax-highlighting/zsh-syntax-highlighting.zsh \$PREFIX/share/zsh-syntax-highlighting/zsh-syntax-highlighting.zsh; do [ -f \"\$_p\" ] && . \"\$_p\"; done\n")
        sb.append(zshIntegration())
        sb.append("  PROMPT='")
            .append(zshMark("_arix_a")).append(zshPrompt(styleId, envLabel)).append(zshMark("_arix_b"))
            .append("'\n")

        // ---- bash ----
        sb.append("elif [ -n \"\$BASH_VERSION\" ]; then\n")
        sb.append("  shopt -s autocd cdspell checkwinsize histappend 2>/dev/null\n")
        sb.append("  bind '\"\\e[A\": history-search-backward' 2>/dev/null\n")
        sb.append("  bind '\"\\e[B\": history-search-forward' 2>/dev/null\n")
        sb.append("  bind 'set completion-ignore-case on' 2>/dev/null\n")
        sb.append("  bind 'set show-all-if-ambiguous on' 2>/dev/null\n")
        sb.append("  for _p in /usr/share/bash-completion/bash_completion /etc/bash_completion \$PREFIX/share/bash-completion/bash_completion; do [ -f \"\$_p\" ] && . \"\$_p\" && break; done\n")
        sb.append(bashIntegration())
        sb.append("  PS1='")
            .append(bashMark(SEQ_A)).append(bashPrompt(styleId, envLabel)).append(bashMark(SEQ_B))
            .append("'\n")

        // ---- 其它（安卓的 mksh / dash / ash）----
        // 这些 shell **不认 bash 那套 `\w`/`\e` 提示符转义**，PS1 里得放真正的 ESC 字节（用 printf 造一个存进变量），
        // 目录则用 `$PWD` 让它在每次显示时做参数展开（所以要用双引号 + 转义 `\$PWD`，不能提前展开死）。
        // shell integration：mksh **没有 precmd/preexec 钩子**，C（命令开始）和 D（退出码）做不到，
        // 只能把 A/B 和 OSC 7 塞进 PS1 —— 提示符和 cwd 是有的，退出码这一格在系统终端里就是空的。
        // OSC 7 得分两种情况（这个分支是三种 shell 共用的）：
        //  · mksh 的 PS1 会做**命令替换**，所以能塞 `$(__arix_osc7)`，每次画提示符重算一遍，
        //    cd 之后 cwd 跟得上，而且走的是公共段那套完整 percent 编码。
        //  · dash/ash 的 PS1 **只做参数展开、不做命令替换**，塞 $( ) 进去会原样显示成一串字面量；
        //    而直接塞 `$PWD` 就没法编码 —— 目录名里的 ESC/BEL 会被终端当转义序列执行（见 __arix_urlenc）。
        //    两害相权：这两种 shell 干脆不发 OSC 7。少一个功能，好过留一个能从目录名注入的洞。
        sb.append("else\n")
        sb.append("  _E=`printf '\\033'`\n")
        sb.append("  _B=`printf '\\007'`\n")
        sb.append("  if [ -n \"\$KSH_VERSION\" ]; then\n")
        sb.append("    PS1=\"")
            .append(plainMark(SEQ_A)).append("\\\$(__arix_osc7)")
            .append(plainPrompt(styleId, envLabel)).append(plainMark(SEQ_B))
            .append("\"\n")
        sb.append("  else\n")
        sb.append("    PS1=\"")
            .append(plainMark(SEQ_A))
            .append(plainPrompt(styleId, envLabel)).append(plainMark(SEQ_B))
            .append("\"\n")
        sb.append("  fi\n")
        sb.append("fi\n")
        return sb.toString()
    }

    /** 进终端时的问候条。故意做得很矮——手表屏一行都金贵，不搞 ASCII 大字标志。 */
    private fun greetingSh(envLabel: String): String = """
        if [ -z "${'$'}ARIX_GREETED" ]; then
          ARIX_GREETED=1; export ARIX_GREETED
          printf '\033[${C_ENV}m▌\033[0m \033[1m%s\033[0m  \033[${C_DIM}m%s\033[0m\n' "$envLabel" "`uname -m 2>/dev/null`"
          printf '\033[${C_DIM}m  arix-env 换环境 · arix-setup 补装软件 · 菜单里可换源/美化\033[0m\n'
        fi
    """.trimIndent()

    // bash：不可见字符用 \[ \] 包起来，否则 readline 算错行宽
    // 双行风格的第二行是「续行」，换行后立刻补一个 133;A;k=s，否则将来跳转会落到第二行上
    private fun bashPrompt(styleId: String, envLabel: String): String {
        fun c(code: String) = "\\[\\e[${code}m\\]"
        val r = "\\[\\e[0m\\]"
        val git = "${c(C_GIT)}\$(arix_git_branch)$r"
        return when (styleId) {
            "clean" -> "${c(C_DIR)}\\w$r ${c(C_ARROW)}❯$r "
            "arix" -> "${c(C_ENV)}▸$r ${c(C_DIR)}\\w$r$git ${c(C_ARROW)}❯$r "
            "flow" -> "${c(C_DIM)}╭─$r ${c(C_ENV)}$envLabel$r  ${c(C_DIR)}\\w$r$git\n${bashMark(SEQ_AK)}${c(C_DIM)}╰─$r${c(C_ARROW)}❯$r "
            "capsule" -> "\\[\\e[48;5;60;38;5;231m\\] $envLabel \\[\\e[48;5;24;38;5;231m\\] \\w \\[\\e[0m\\]${c(C_ARROW)}❯$r "
            else -> "\\w \\$ "
        }
    }

    // zsh：用 %F/%K 自带的颜色语法，比手写转义更不容易把宽度算错
    // 双行风格换行后补 133;A;k=s 标记续行（同 bash）
    private fun zshPrompt(styleId: String, envLabel: String): String {
        val git = "%F{114}\$(arix_git_branch)%f"
        return when (styleId) {
            "clean" -> "%F{81}%~%f %F{39}❯%f "
            "arix" -> "%F{177}▸%f %F{81}%~%f$git %(?.%F{39}.%F{203})❯%f "
            "flow" -> "%F{245}╭─%f %F{177}$envLabel%f  %F{81}%~%f$git\n${zshMark("_arix_ak")}%F{245}╰─%f%(?.%F{39}.%F{203})❯%f "
            "capsule" -> "%K{60}%F{231} $envLabel %f%k%K{24}%F{231} %~ %f%k %F{39}❯%f "
            else -> "%~ %# "
        }
    }

    /**
     * mksh/dash/ash：`${_E}` 是外面用 printf 造好的真 ESC 字节，`\$PWD` 留到显示时才展开。
     * 这些 shell 不做提示符宽度计算，也就不需要 bash 的 `\[..\]` 包裹。
     */
    private fun plainPrompt(styleId: String, envLabel: String): String {
        val d = "\${_E}[${C_DIR}m"; val a = "\${_E}[${C_ARROW}m"
        val n = "\${_E}[${C_ENV}m"; val g = "\${_E}[${C_DIM}m"; val r = "\${_E}[0m"
        return when (styleId) {
            "clean" -> "$d\\\$PWD$r $a❯$r "
            "arix" -> "$n▸$r $d\\\$PWD$r $a❯$r "
            // mksh 在双引号 PS1 里不解释 \n，硬塞会打出字面的「\n」；这条退化成单行，别为了双行留个丑东西
            "flow" -> "$g[$r$n$envLabel$g]$r $d\\\$PWD$r $a❯$r "
            "capsule" -> "\${_E}[48;5;60;38;5;231m $envLabel \${_E}[48;5;24m \\\$PWD $r$a❯$r "
            else -> "\\\$PWD \\\$ "
        }
    }

    // ============================================================
    // fish
    // ============================================================
    /**
     * fish 的自动建议/语法高亮/补全**开箱就有**，不用我们操心，所以这份配置只干三件事：
     * 关掉它啰嗦的开场白、设一套配色、定义 `fish_prompt`。
     */
    private fun fishRc(styleId: String, envLabel: String, greeting: Boolean): String {
        val body = StringBuilder()
        body.append("# Arix 终端美化（由 App 生成）\n")
        body.append("set -g fish_greeting\n")
        body.append("set -g fish_color_command 39\n")
        body.append("set -g fish_color_param 81\n")
        body.append("set -g fish_color_autosuggestion 245\n")
        body.append("set -g fish_color_error 203\n")
        body.append("\n")
        body.append("function arix_git_branch\n")
        body.append("    command -v git >/dev/null 2>&1; or return\n")
        body.append("    set -l b (git symbolic-ref --quiet --short HEAD 2>/dev/null; or git rev-parse --short HEAD 2>/dev/null)\n")
        body.append("    test -n \"\$b\"; and printf '  %s' \"\$b\"\n")
        body.append("end\n\n")
        // ── shell integration（OSC 133 / OSC 7）──
        // fish 有现成的 fish_preexec / fish_postexec 事件，C 和 D 直接挂上去；
        // A/B 在 fish_prompt 里发（续行标记只能待在提示符里）。fish 自己会跳过转义序列算宽度，
        // 所以不用像 bash/zsh 那样额外包零宽标记。
        body.append("function __arix_preexec --on-event fish_preexec\n")
        body.append("    printf '\\e]133;C\\a'\n")
        body.append("end\n\n")
        body.append("function __arix_postexec --on-event fish_postexec\n")
        body.append("    set -l ec \$status   # 第一句就取，别让后面的命令冲掉\n")
        body.append("    printf '\\e]133;D;%s\\a' \$ec\n")
        body.append("end\n\n")
        body.append("function fish_prompt\n")
        body.append("    set -l st \$status\n")   // ⚠️ 必须留在第一句：任何命令（含 printf）都会冲掉 $status
        body.append("    printf '\\e]133;A\\a'\n")
        // OSC 7：按 / 切开、每段用 fish 内建的 url 编码、再拼回去。
        // 为什么不直接 `string escape --style=url -- $PWD`：它连 `/` 也一起编成 %2F，
        // 分段编码就绕开了，也不用去猜 fish 输出的 hex 是大写还是小写。
        // ⚠️ 旧写法 `(string replace -a -- '%' '%25' $PWD)` 有两个毛病，这里一并修掉：
        //   ① 只编 %，目录名里的 ESC/BEL 照样能注入转义序列；
        //   ② 它是命令替换，fish 按换行把结果切成多个参数 —— $PWD 一旦含换行，
        //      printf 会**复用格式串再发一条** OSC 7。现在编码后不含换行，恒为一个参数、只发一条。
        // 另：不发 hostname（终端侧只收空 host / localhost，见 TerminalEmulator.setShellCwdFromOsc7）。
        body.append("    set -l __arix_p (string join '/' (string escape --style=url -- (string split '/' -- \$PWD)))\n")
        body.append("    printf '\\e]7;file://%s\\a' \$__arix_p\n")
        when (styleId) {
            "clean" -> {
                body.append("    set_color 81; printf '%s' (prompt_pwd); set_color normal\n")
                body.append("    set_color 39; printf ' ❯ '; set_color normal\n")
            }
            "flow" -> {
                body.append("    set_color 245; printf '╭─ '; set_color 177; printf '$envLabel'\n")
                body.append("    set_color 81; printf '  %s' (prompt_pwd); set_color 114; arix_git_branch\n")
                body.append("    printf '\\n'; printf '\\e]133;A;k=s\\a'   # 双行提示符的续行\n")
                body.append("    set_color 245; printf '╰─'\n")
                body.append("    if test \$st -ne 0; set_color 203; else; set_color 39; end\n")
                body.append("    printf '❯ '; set_color normal\n")
            }
            "capsule" -> {
                body.append("    set_color -b 60 231; printf ' $envLabel '\n")
                body.append("    set_color -b 24 231; printf ' %s ' (prompt_pwd)\n")
                body.append("    set_color normal; set_color 39; printf ' ❯ '; set_color normal\n")
            }
            else -> {   // arix
                body.append("    set_color 177; printf '▸ '\n")
                body.append("    set_color 81; printf '%s' (prompt_pwd); set_color 114; arix_git_branch\n")
                body.append("    if test \$st -ne 0; set_color 203; else; set_color 39; end\n")
                body.append("    printf ' ❯ '; set_color normal\n")
            }
        }
        body.append("    printf '\\e]133;B\\a'   # 提示符到此为止，后面是用户输入\n")
        body.append("end\n")
        if (greeting) {
            body.append("\nif not set -q ARIX_GREETED\n")
            body.append("    set -gx ARIX_GREETED 1\n")
            body.append("    set_color 177; printf '▌ '; set_color normal; printf '$envLabel\\n'\n")
            body.append("    set_color 245; printf '  arix-env 换环境 · arix-setup 补装软件\\n'; set_color normal\n")
            body.append("end\n")
        }
        return body.toString()
    }

    // ============================================================
    // 装 shell 的命令（美化要 zsh/fish 时给用户一键塞进终端）
    // ============================================================
    fun installShellCommand(family: PkgFamily, shell: String): String = when (family) {
        PkgFamily.TERMUX -> "pkg install -y $shell"
        PkgFamily.DEBIAN -> "apt-get update && apt-get install -y $shell"
        PkgFamily.ALPINE -> "apk add --no-cache $shell"
        PkgFamily.ARCH -> "pacman -Sy --noconfirm --needed $shell"
        PkgFamily.FEDORA -> "dnf -y install $shell"
        PkgFamily.SUSE -> "zypper --non-interactive install $shell"
        PkgFamily.VOID -> "xbps-install -Sy $shell"
        PkgFamily.UNKNOWN -> "echo '不知道这个环境用什么包管理器'"
    }

    /** 当前环境的族（Termux/系统终端各自有固定值），换源/装包/美化都要按它分派。 */
    fun familyOf(ctx: Context, envId: String): PkgFamily = when (envId) {
        EnvRegistry.TERMUX -> PkgFamily.TERMUX
        EnvRegistry.SYSTEM -> PkgFamily.UNKNOWN
        else -> EnvRegistry.spec(ctx, envId)?.family ?: PkgFamily.UNKNOWN
    }
}
