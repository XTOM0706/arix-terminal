<div align="center">

# Arix Terminal

**安卓上的完整 Linux 终端** —— 不用 root，装完就有 apt 和 bash。

[![License](https://img.shields.io/badge/license-AGPL--3.0--only-blue.svg)](LICENSE)
[![Android](https://img.shields.io/badge/Android-8.0%2B-3DDC84.svg?logo=android&logoColor=white)](#构建)
[![ABI](https://img.shields.io/badge/ABI-arm64--v8a-lightgrey.svg)](#构建)
[![APK](https://img.shields.io/badge/APK-15.3%20MB-success.svg)](#构建)
[![Root](https://img.shields.io/badge/root-不需要-brightgreen.svg)](#它是怎么跑起来的)
[![Download](https://img.shields.io/badge/下载-v1.1-orange.svg)](https://github.com/XTOM0706/arix-terminal/releases/latest)

[![QQ](https://img.shields.io/badge/💬-QQ群-blue.svg)](#社群)
[![Telegram](https://img.shields.io/badge/✈️-Telegram-2CA5E0.svg)](https://t.me/onyxui_project)
[![OnyxProject](https://img.shields.io/badge/🌍-OnyxProject-6da55f.svg)](https://codeberg.org/OnyxUI)

用 proot 跑**官方原版** Termux bootstrap，以及 Debian / Ubuntu / Alpine / Arch / Fedora 等
各家官方容器镜像。终端本体是 vendored 的 Termux terminal-view / terminal-emulator。

</div>

---

<div align="center">

<img src="docs/screenshots/01-terminal.jpg" width="640">

**终端** · 提示符美化、启动信息、字符画 logo

<sub>这张是改名前拍的：本来打算叫「OnyxAI 终端」，后来发现 Onyx 已经是别人的注册商标、
正好撞上了，于是改叫 Arix。图里的 `onyx-env` / `onyx-setup` 现在是 `arix-env` / `arix-setup`。</sub>

| | | |
|:--:|:--:|:--:|
| <img src="docs/screenshots/02-env.jpg" width="220"> | <img src="docs/screenshots/03-packages.jpg" width="220"> | <img src="docs/screenshots/04-files.jpg" width="220"> |
| **运行环境**<br>换发行版 / 换后端 / 换源 | **软件包**<br>装卸搜升级，不用背 apt 参数 | **文件**<br>安卓侧 ↔ Linux 侧互拷 |

<img src="docs/screenshots/05-personalize.jpg" width="220">

**个性化** · 配色 / 字体 / 提示符 / 背景

</div>

---

## 下载

[**Releases**](https://github.com/XTOM0706/arix-terminal/releases) —— arm64-v8a，Android 8.0+。

> ⚠️ 当前的 v1.1 是**先行版**：图形界面（X11 / VNC）还没在真机上验证过，当预览功能看；
> 其余部分是验过的。首次进终端会解压内置环境，要等一会儿。

安装包用正式密钥签（v2 + v3），证书 `CN=XTOM, OU=Arix, O=OnyxProject`：

```
SHA-256  32:72:6F:2A:84:5F:61:E3:92:6E:41:FB:BF:8A:C8:7E:61:BF:CD:E4:8C:33:68:6A:E2:DA:F7:1D:D5:C1:90:29
```

从别处拿到的安装包，指纹对不上就别装。

## 有什么

| | |
|---|---|
| **多环境** | 内置 Termux bootstrap；Debian / Ubuntu / Alpine / Kali / Fedora / AlmaLinux / openSUSE / Arch ARM / Void，走各家**官方容器镜像**，自动挑 arm64；也可以自己填 `repo:tag` |
| **免 root** | 默认 proot。内核放行 user namespace 时自动走 rootless 容器（快得多）；有 root 也可以选 chroot |
| **系统终端** | 不进容器，直接是手机自己的 shell —— `pm` / `am` / `dumpsys` / `logcat` / `settings` 都能用 |
| **图形界面** | X11 与 VNC 两条路，见[下文](#图形界面) |
| **包管理** | 图形化装卸 / 搜索 / 升级，看得见体积；一键换国内源 |
| **文件管理** | 两侧对拷，`~/shared` 直通安卓 `/sdcard`，不用发明一套导入导出 |
| **多会话** | 标签式，长任务丢后台接着跑 |
| **提示符美化** | bash / zsh / fish / mksh 各写各的，**不劫持你的配置**，只插一行带标记的内容，随时能干净卸掉 |
| **shell 集成** | OSC 133 语义标记 + OSC 7 汇报 cwd |
| **自绘字形** | 制表符 / 块元素 / 盲文 / powerline 由终端自己画，不依赖你装了什么字体 |
| **启动信息** | 图片转字符画（半格块 / 盲文点阵 / ASCII 梯度）或自定义文本 |
| **备份与迁移** | 导出「只设置」或「连环境一起」，换机直接导回来 |

## 它是怎么跑起来的

安卓不给普通 App 真正的 root，也不让它挂载。所以：

- **proot** 用 ptrace 逐系统调用翻译路径，把 rootfs 假装成 `/`。慢一点，但**任何设备都能跑**。
- rootfs 里放的是**未经改写的官方 Termux bootstrap** —— Termux 二进制里写死的
  `/data/data/com.termux/files/usr` 前缀在 rootfs 里物理存在、直接命中，
  于是官方源里的包**原样就能装**，不用我们重新打包任何东西。
- 内核放行 unprivileged user namespace 时，自动改走 `unshare -Urmpf` + `chroot` 的
  **rootless 容器**：容器内是 root（apt 装得动），宿主上仍是 App 的普通 uid，
  也没有 ptrace 逐调用拦截，明显更快。不支持就自动退回 proot。

`rm -rf /` 砸的始终是容器里那份 rootfs，出不去宿主。

## 图形界面

> ⚠️ 这部分**尚未在真机上验证过**，当预览功能看。

两条路，装哪条用哪条：

- **X11** —— 出图链路最短，容器里只装 X 客户端，rootfs 增量最小。
  **X server 不在本 App 里**：能用的 Android X server 都是 GPL-3.0，编进来会让整个 APK
  成为 GPLv3 派生作品。所以这条路需要**另外装**一个 X server 应用，本 App 只负责用
  `app_process` 以自己的 uid 把它拉起来、再把容器接上去。
- **VNC** —— 全在容器内（Xvnc），不依赖任何外部应用。查看器是本项目**自写的 RFB 客户端**
  （现成的 Android VNC 客户端全是 GPL，链进来会传染整包），只跑本机回环，
  因此不需要 websockify，也不实现 Tight/JPEG。

打开后容器里就有 `DISPLAY` 与 `/tmp/.X11-unix`，`xterm &` 这类直接能跑。

## 构建

```sh
./gradlew :terminal:assembleDebug      # 或 assembleRelease（开 R8）
```

⚠️ **需要先补上 bootstrap**：`terminal/src/main/assets/bootstrap-aarch64.tar.xz`
是官方 Termux bootstrap 裁剪后重压的产物，**体积大、不入库**（见 `.gitignore`）。
从 [termux-packages release](https://github.com/termux/termux-packages/releases)
下 `bootstrap-aarch64.zip` 后按 `NOTICE` 里写的方式裁剪重压即可；
不放也能编译通过，只是运行时装不了 Termux 环境。

改完 assets 记得 `./gradlew :terminal:clean` —— 增量打包会留幽灵字节。

### 模块

| 模块 | 说明 |
|---|---|
| `:terminal` | App 本体：会话管理、环境/发行版安装、包管理与文件管理页、图形界面、提示符美化 |
| `:terminal-view` | vendored Termux 终端视图（含自绘 sprite 层 `TerminalSprites`，本项目原创） |
| `:terminal-emulator` | vendored Termux 终端模拟器（含 pty 的 `libtermux.so`） |

依赖关系 `:terminal → :terminal-view → :terminal-emulator`，**对外零依赖** ——
可以完全当成一个独立终端用，也可以由别的 App 经 AIDL 绑定它的服务来跑命令。

## 许可

本作品采用 **GNU AGPL-3.0-only**（见 [`LICENSE`](LICENSE)，附加条款见 [`LICENSE.md`](LICENSE.md)）。

vendored 的 Termux 组件为 Apache-2.0，本作品对其的修改已按 §4(b) 逐条声明在
[`NOTICE`](NOTICE)。`proot` 以独立可执行文件形式随包分发（GPL-2.0-or-later，未修改）。
容器里 apt/pkg 装的一切**不随本作品分发**，版权归各自上游。

## 与 Arix 主 App 的对接

主 App 的「安装终端」会**从本仓最新 release 取第一个 `.apk`**，不认固定文件名 ——
所以两条版本线是解耦的，本仓发版不需要等主 App。

如果你要自己打包分发修改版，注意两条：

1. 想让它继续被 Arix 主 App 驱动，**必须与主 App 同签名**（`BIND_TERMINAL` 是签名级权限）。
   签名不一致时编译期没有任何提示，运行时表现为「主 App 里终端功能整个不工作」。
   —— 当然，本终端**不依赖主 App 也能独立使用**，只是那条集成用不了。
2. 一个 release 里只放一个 `.apk`。

## 请多指教

这是我第一次做项目，没受过科班训练，很多地方是边查边写出来的。
代码里肯定有不合规矩的写法、想当然的设计，也有还没在真机上跑过就先放进来的部分
（比如图形界面那块，已经在上面标出来了）。

**看出问题请直接说** —— 开 issue、提 PR、在群里骂两句都行，不用顾虑措辞。
说「这里应该怎么写」比说「这里写错了」更有用，但只指出错误也已经帮了大忙。
被指出来的地方我会改，改不动的会写清楚为什么。

## 社群

有问题、有想法，或者想看看别人怎么用的，来这几个地方：

| | |
|---|---|
| **QQ 群** | 1063208484 |
| **Telegram** | [@onyxui_project](https://t.me/onyxui_project) |
| **OnyxProject** | [codeberg.org/OnyxUI](https://codeberg.org/OnyxUI) |

本项目出自 **OnyxProject**（一套面向手机与手表的轻量 Android 系统及其周边），
但**不绑任何定制 ROM** —— Android 8.0+ 的普通手机装上就能用。

## 开发者

XTOM · <tomrz666@qq.com>
