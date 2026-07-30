#!/bin/sh
# arix-env v1 — Arix 终端「运行环境」控制命令
#
# 在终端里直接敲命令，切换/管理「跑在后面的那套系统」（Termux / 已装 Linux 发行版）。
# guest（本脚本）与宿主 App 通过 ~/shared 这个双向共享目录通信：
#   ~/shared/.arix-env/state    宿主写、本脚本读 —— 环境列表 + 已装 + 当前
#   ~/shared/.arix-env/request  本脚本写、宿主读 —— 一行请求（use/install/remove <id>）
#   ~/shared/.arix-env/progress 宿主写、本脚本读 —— 最近一次装/删/切的状态文字
# 宿主处理完 request 会把它清空，并刷新 state。
#
# 这份脚本走纯 POSIX sh，同时兼容 Termux 的 bash、Alpine 的 busybox ash、Debian/Ubuntu 的 dash。

ARIX_DIR="$HOME/shared/.arix-env"
STATE="$ARIX_DIR/state"
REQ="$ARIX_DIR/request"
PROG="$ARIX_DIR/progress"

TAB=$(printf '\t')

die() { echo "arix-env: $1" >&2; exit 1; }

# 共享目录要有存储权限才建得出来；没有就优雅降级（提示不可用，绝不报一堆错）。
ensure_dir() {
    [ -d "$HOME/shared" ] || die "共享目录 ~/shared 不可用（可能未授予存储权限）——运行环境切换功能暂不可用。"
    mkdir -p "$ARIX_DIR" 2>/dev/null || die "无法创建控制目录 $ARIX_DIR"
}

status_zh() {
    case "$1" in
        installed) echo "已安装" ;;
        available) echo "可安装" ;;
        *)         echo "暂不可用" ;;
    esac
}

print_list() {
    if [ ! -f "$STATE" ]; then
        echo "（暂无状态信息；请重开一次终端让宿主刷新，或稍候再试）"
        return
    fi
    echo "运行环境："
    while IFS="$TAB" read -r kind id label status act; do
        [ "$kind" = "env" ] || continue
        mark="  "
        [ "$act" = "active" ] && mark="* "
        printf '%s%-8s %s（%s）\n' "$mark" "$id" "$label" "$(status_zh "$status")"
    done < "$STATE"
    echo
    echo "* = 当前环境。切换：arix-env use <id>   安装：arix-env install <id>"
    if [ -f "$PROG" ] && [ -s "$PROG" ]; then
        echo "最近状态：$(cat "$PROG")"
    fi
}

print_current() {
    if [ -f "$STATE" ]; then
        cur=$(while IFS="$TAB" read -r kind id label status act; do
            [ "$kind" = "env" ] && [ "$act" = "active" ] && printf '%s（%s）' "$id" "$label"
        done < "$STATE")
        if [ -n "$cur" ]; then
            echo "当前环境：$cur"
            return
        fi
    fi
    echo "当前环境：未知（等待宿主刷新状态）"
}

# 请求首字段是**令牌**。控制目录在 /sdcard 上，任何拿到存储权限的第三方 App 都能往里写，
# 而 install/remove 是联网下载和删掉整个容器这种事 —— 不校验来源等于把它交给全世界。
# 令牌由宿主在写这份脚本时替换进来，脚本本体躺在容器 rootfs 里（App 私有目录，外人读不到）。
ARIX_TOKEN="__ARIX_TOKEN__"

submit() {
    ensure_dir
    printf '%s %s\n' "$ARIX_TOKEN" "$1" > "$REQ" || die "写入请求失败：$REQ"
}

usage() {
    cat <<'EOF'
arix-env — 管理「跑在终端后面的运行环境」（Termux / Linux 发行版）

用法：
  arix-env list             列出所有环境（* 标当前）
  arix-env current          显示当前环境
  arix-env use <id>         切换到某环境（宿主会重开会话使其生效）
  arix-env install <id>     联网下载安装某发行版
  arix-env remove <id>      删除某发行版及其全部数据

常见 id：termux / alpine / ubuntu / debian
EOF
}

case "${1:-list}" in
    list|ls)
        ensure_dir
        print_list
        ;;
    current|cur)
        ensure_dir
        print_current
        ;;
    use|switch)
        [ -n "$2" ] || die "用法：arix-env use <id>（用 arix-env list 看可用 id）"
        submit "use $2"
        echo "已请求切换到「$2」。宿主将重开一个新会话使其生效——当前这个会话稍后会被替换，"
        echo "请先保存你正在输入的内容。"
        ;;
    install|add)
        [ -n "$2" ] || die "用法：arix-env install <id>"
        submit "install $2"
        echo "已请求安装「$2」（联网下载，请稍候）。用 arix-env list 查看进度。"
        ;;
    remove|rm|del|uninstall)
        [ -n "$2" ] || die "用法：arix-env remove <id>"
        submit "remove $2"
        echo "已请求删除「$2」。完成后用 arix-env list 确认。"
        ;;
    help|-h|--help)
        usage
        ;;
    *)
        die "未知子命令：$1（试试 arix-env help）"
        ;;
esac
