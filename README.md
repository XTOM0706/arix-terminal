# arix-terminal

安卓上的 Linux 终端 App —— Arix 的副产物，拆出来独立维护、独立更新。
不依赖 Arix，可以完全当成一个独立的终端来用。

用 proot 跑官方 Termux bootstrap 与各家发行版镜像，终端本体是 vendored 的 Termux
terminal-view / terminal-emulator（Apache-2.0，改动已按 §4(b) 声明在 `NOTICE` 里）。
主 App 通过 AIDL 绑定这里的服务，命令跑在本 App、输出流式回传；也可以完全独立当终端用。

## 模块

| 模块 | 说明 |
|---|---|
| `:terminal` | App 本体：会话管理、环境/发行版安装、包管理与文件管理页、提示符美化、启动信息 |
| `:terminal-view` | vendored Termux 终端视图（含自绘 sprite 层 `TerminalSprites`，Arix 原创） |
| `:terminal-emulator` | vendored Termux 终端模拟器（含 pty 的 `libtermux.so`） |

依赖关系是 `:terminal → :terminal-view → :terminal-emulator`，对外零依赖。

## 构建

```sh
./gradlew :terminal:assembleDebug     # 或 assembleRelease（开 R8）
```

⚠️ **需要先补上 bootstrap**：`terminal/src/main/assets/bootstrap-aarch64.tar.xz`
是官方 Termux bootstrap 裁剪后重压的产物，**体积大、不入库**（见 `.gitignore`）。
从 [termux-packages release](https://github.com/termux/termux-packages/releases)
下 `bootstrap-aarch64.zip` 后按 `NOTICE` 里写的方式裁剪重压即可；
不放也能编译通过，只是运行时装不了 Termux 环境。

改完 assets 记得 `./gradlew :terminal:clean` —— 增量打包会留幽灵字节。

## 特性

- 多环境：Termux bootstrap / 各家发行版 OCI 镜像 / 安卓系统终端（mksh，可选 root）
- 多会话、换源、备份、快捷命令
- 提示符美化（bash/zsh/mksh/fish 各写各的，不劫持用户配置，只插带标记的一行）
- shell integration：OSC 133 语义标记 + OSC 7 汇报 cwd
- 自绘制表符/块元素/盲文/powerline 字形，不依赖用户装的字体
- 启动信息：图片转字符画（半格块 / 盲文点阵 / ASCII 梯度）或自定义文本
- 图形界面（X11 / VNC）：给容器接上 X socket 与 `/dev/shm`、设好 `DISPLAY`；
  VNC 那条自带查看器（自写的 RFB 客户端）。**这部分尚未在真机上验证过。**

## 图形界面说明

X server **不在本 App 里**。termux-x11 是 GPL-3.0，编进来会让整个 APK 成为 GPLv3 派生作品，
所以走 X11 那条需要**另外安装**一个 X server 应用，本 App 只负责启动它并把容器接上去。
走 VNC 那条则完全在容器内（Xvnc），查看器是本项目自写的，不含任何 GPL 客户端代码。

## 许可

本作品采用 **GNU AGPL-3.0-only**（见 `LICENSE`，附加条款见 `LICENSE.md`）。
vendored 的 Termux 组件为 Apache-2.0，本作品对其的修改已按 §4(b) 逐条声明在 `NOTICE`。
`proot` 以独立可执行文件形式随包分发（GPL-2.0-or-later，未修改），其余第三方组件见 `NOTICE`。

## 开发者

XTOM · <tomrz666@qq.com>
