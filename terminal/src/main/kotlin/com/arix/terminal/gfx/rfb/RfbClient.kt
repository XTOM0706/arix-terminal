/*
 * RfbClient —— 自写的 VNC(RFB 6143) 协议客户端，Arix 终端「图形界面」用。
 *
 * ## 为什么不用现成的
 * 能用的 Android VNC 客户端（AVNC / bVNC / TightVNC viewer / LibVNCClient）**全是 GPL**，
 * 链进 APK 会把整包变成 GPL 派生作品；noVNC 虽是 MPL，但要在容器里再装一份 websockify
 * 才能把 RFB 套进 WebSocket，等于给用户多加一个安装步骤和一个常驻进程。
 * 所以这里手写一份：许可证干净、零额外依赖、也不用改容器。
 *
 * ## 因此可以砍掉很多东西
 * 服务端（Xvnc）就跑在**同一台设备的容器里**，走的是 127.0.0.1 回环 —— 带宽不是瓶颈。
 * 所以**不实现 Tight / JPEG / Hextile / RRE**：那几个编码复杂度高、Tight 还要拖一个 JPEG 解码器，
 * 而它们省下来的带宽在 loopback 上一文不值。只实现 Raw + CopyRect + ZRLE：
 * ZRLE 只需要 java.util.zip.Inflater（JDK 自带），却已经能把大片纯色/重复区域压得很省 CPU。
 *
 * 关键约束：**只发我们真解得了的编码**。SetEncodings 里多写一个 Tight，服务端立刻就会用它，
 * 而我们解不了 —— 表现就是整屏花掉。宁可少发。
 *
 * ## 依赖边界
 * 纯 Kotlin + JDK（Socket / Inflater / javax.crypto），**不碰任何 Android 类**（连 Bitmap 都不碰）：
 * 输出就是一块 ARGB_8888 布局的 IntArray，谁想画谁自己 setPixels。这样这一层能在 JVM 上单测。
 * 自己起线程，不用 coroutines（terminal 模块这一层没有 lifecycle 可挂）。
 */
package com.arix.terminal.gfx.rfb

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.Arrays
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.DataFormatException
import java.util.zip.Inflater
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * 一个 RFB 连接。**一次性对象**：[close] 之后不能再 [start]，要重连就 new 一个。
 *
 * 线程模型：
 *  - [start] 起一条后台 IO 线程，握手 + 协议循环 + 解码全在上面跑，[Listener] 的回调也都在它上面；
 *  - [sendPointer] / [sendKey] / [sendText] / [requestRefresh] / [close] 可以从任意线程调，
 *    所有写操作都用同一把锁串行化（RFB 是消息流，两个线程交错写会把消息劈成两半）。
 *
 * @param password null 或空串 = 只接受 None 安全类型（服务端要求认证就直接失败，不猜密码）。
 */
class RfbClient(
    private val host: String,
    private val port: Int,
    private val password: String?,
    private val listener: Listener,
) {

    interface Listener {
        /** 拿到桌面尺寸（首次 ServerInit，以及之后 DesktopSize 伪编码变更）。在 IO 线程回调。 */
        fun onDesktopSize(width: Int, height: Int)

        /**
         * 一批矩形已经画进 [pixels]（ARGB_8888，行优先，长度 = width*height，alpha 恒为 0xFF）。
         * [dirtyLeft]/[dirtyTop] 含、[dirtyRight]/[dirtyBottom] 不含，是本批更新的包围盒。
         * 在 IO 线程回调；**[pixels] 是内部缓冲，回调返回后会被继续改写，调用方不得持有**。
         */
        fun onFrame(
            pixels: IntArray, width: Int, height: Int,
            dirtyLeft: Int, dirtyTop: Int, dirtyRight: Int, dirtyBottom: Int,
        )

        /** 连接名（ServerInit 里的桌面名），可用于标题。 */
        fun onDesktopName(name: String) {}

        fun onError(message: String)

        fun onClosed()
    }

    // ============================================================
    // 状态
    // ============================================================

    /** 主动关闭标志。用它区分「用户按了关闭」和「真出错了」：前者不该弹错误。 */
    @Volatile private var closed = false

    @Volatile private var connectedFlag = false

    /** 只为了让 [close] 能从别的线程把阻塞在 read 上的 IO 线程捅醒。 */
    @Volatile private var socket: Socket? = null

    private val startedOnce = AtomicBoolean(false)
    private val closedNotified = AtomicBoolean(false)
    private val errorNotified = AtomicBoolean(false)

    /** 写锁：UI 线程和 IO 线程都会往 socket 写；[txBuf] 也只允许在持锁时用。 */
    private val writeLock = Any()
    @Volatile private var outs: OutputStream? = null
    /** 客户端消息最长 20 字节（SetPixelFormat），SetEncodings 24 字节，留 32。 */
    private val txBuf = ByteArray(32)

    /** 只有 IO 线程碰，握手前赋值。 */
    private lateinit var ins: InputStream

    // ---- 帧缓冲 ----
    /** ARGB_8888，行优先。只有 IO 线程写；onFrame 期间借给上层读。 */
    private var pixels = IntArray(0)
    @Volatile private var fbWidth = 0
    @Volatile private var fbHeight = 0

    /** 本次 FramebufferUpdate 的脏矩形包围盒（右/下不含）。 */
    private var dirtyL = 0
    private var dirtyT = 0
    private var dirtyR = 0
    private var dirtyB = 0
    private var dirtyValid = false

    /** 桌面尺寸变了 → 下一次请求必须是非增量的，否则服务端不会重发内容。 */
    private var pendingFullRequest = false

    // ---- 解码用的复用缓冲（全部只在 IO 线程用）----
    /** 整条连接共用**一个** Inflater：ZRLE 的 zlib 流是跨矩形连续的，每个矩形新建必然解出垃圾。 */
    private val inflater = Inflater()
    private var zChunk = ByteArray(0)      // 本矩形的压缩输入
    private val zOut = ByteArray(64 * 1024) // 解压输出窗口（zPos..zLim 为尚未消费的区间）
    private var zPos = 0
    private var zLim = 0
    private val cpixBuf = ByteArray(3)
    private val tileBuf = ByteArray(TILE * TILE * 3)
    private val palette = IntArray(128)
    private var rowBuf = ByteArray(0)      // Raw 编码逐行读
    private val skipBuf = ByteArray(8 * 1024)

    // ============================================================
    // 公开 API
    // ============================================================

    val isConnected: Boolean get() = connectedFlag && !closed

    /** 起后台线程连接并跑协议循环；幂等（第二次调用直接返回）。 */
    fun start() {
        if (!startedOnce.compareAndSet(false, true)) return
        Thread({ runIo() }, "rfb-$host:$port").apply { isDaemon = true }.start()
    }

    /**
     * 关闭，幂等，可从任意线程调。
     *
     * 先置 [closed] 再关 socket：顺序反了的话 IO 线程可能先醒来、发现 closed 还是 false，
     * 就把一次正常关闭报成了错误。关 socket 是为了让阻塞在 read 上的 IO 线程立刻抛异常退出 ——
     * 不能靠 interrupt，经典 Socket 的 read 不响应中断。
     */
    fun close() {
        closed = true
        connectedFlag = false
        closeSocketQuietly()
    }

    fun sendPointer(buttonMask: Int, x: Int, y: Int) {
        if (!isConnected) return
        synchronized(writeLock) {
            txBuf[0] = MSG_POINTER_EVENT
            txBuf[1] = (buttonMask and 0xFF).toByte()
            putU16(2, x.coerceIn(0, 0xFFFF))
            putU16(4, y.coerceIn(0, 0xFFFF))
            writeFromUi(6)
        }
    }

    fun sendKey(keysym: Int, down: Boolean) {
        if (!isConnected) return
        synchronized(writeLock) {
            txBuf[0] = MSG_KEY_EVENT
            txBuf[1] = if (down) 1.toByte() else 0.toByte()
            putU16(2, 0)                 // padding
            putU32(4, keysym)
            writeFromUi(8)
        }
    }

    /**
     * 逐字符 down+up 敲进去（用于粘贴 / 软键盘提交）。
     *
     * 按**码位**而不是 Char 切分：代理对逐 Char 发会得到两个非法 keysym。
     * 不做修饰键推导（比如大写字母不额外发 Shift）：X 服务端是按 keysym 而不是按扫描码
     * 认字符的，发 keysym 'A' 就出 'A'。
     */
    fun sendText(text: String) {
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val ks = Keysyms.forCodePoint(cp)
            sendKey(ks, true)
            sendKey(ks, false)
            i += Character.charCount(cp)
        }
    }

    /** 请求一次整屏非增量刷新（比如从后台切回来、或怀疑画面残缺时）。 */
    fun requestRefresh() {
        if (!isConnected) return
        val w = fbWidth
        val h = fbHeight
        if (w <= 0 || h <= 0) return
        synchronized(writeLock) {
            buildUpdateRequest(false, w, h)
            writeFromUi(10)
        }
    }

    // ============================================================
    // IO 线程主体
    // ============================================================

    private fun runIo() {
        try {
            if (closed) return           // start 之前就被 close 了
            connect()
            handshake()
            val (w, h, name) = readServerInit()
            sendSetPixelFormat()
            sendSetEncodings()
            resizeFramebuffer(w, h)
            connectedFlag = true
            if (name.isNotEmpty()) safeCallback { listener.onDesktopName(name) }
            // 第一次必须是非增量：服务端只有这样才会把整屏内容推过来。
            synchronized(writeLock) {
                buildUpdateRequest(false, fbWidth, fbHeight)
                writeIo(10)
            }
            messageLoop()
        } catch (e: InterruptedException) {
            // 不吞：恢复中断位再让 finally 收尾，免得上层以为线程还活着。
            Thread.currentThread().interrupt()
            if (!closed) reportError("连接被中断")
        } catch (t: Throwable) {
            if (!closed) reportError(describe(t))
        } finally {
            connectedFlag = false
            closeSocketQuietly()
            // Inflater 是 native 资源，只能在用它的这条线程上 end()：
            // 别的线程在 inflate 期间 end() 会直接把进程搞崩。
            try {
                inflater.end()
            } catch (_: Throwable) {
            }
            notifyClosed()
        }
    }

    private fun connect() {
        val s = Socket()
        // 交互式画面：小包必须立刻走，Nagle 攒包会让指针/按键有肉眼可见的滞后。
        s.tcpNoDelay = true
        s.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
        socket = s
        // 竞态：赋值前如果已经 close 了，这条 socket 没人关得掉，自己收尾。
        if (closed) {
            try {
                s.close()
            } catch (_: IOException) {
            }
            throw IOException("已关闭")
        }
        ins = BufferedInputStream(s.getInputStream(), 64 * 1024)
        outs = BufferedOutputStream(s.getOutputStream(), 16 * 1024)
    }

    // ============================================================
    // 握手
    // ============================================================

    private fun handshake() {
        // --- 版本 ---
        val ver = ByteArray(12)
        readFully(ver, 0, 12)
        val vs = String(ver, StandardCharsets.US_ASCII)
        if (!vs.startsWith("RFB ")) throw ProtocolException("对端不是 VNC 服务端（版本串异常）")
        val major = vs.substring(4, 7).toIntOrNull()
        val minor = vs.substring(8, 11).toIntOrNull()
        if (major == null || minor == null) throw ProtocolException("无法解析 RFB 版本：${vs.trim()}")
        if (major < 3 || (major == 3 && minor < 7)) {
            throw ProtocolException("服务端版本过旧（RFB $major.$minor），只支持 3.7/3.8 的安全类型列表握手")
        }
        // 回一个不高于服务端的版本。这里区分 3.7 / 3.8 不是洁癖：
        // 3.7 在安全类型为 None 时**不发** SecurityResult，多读 4 字节整条流就错位了。
        val useMinor = if (major > 3 || minor >= 8) 8 else 7
        writeIoBytes("RFB 003.00$useMinor\n".toByteArray(StandardCharsets.US_ASCII))

        // --- 安全类型 ---
        val count = readU8()
        if (count == 0) {
            // count==0 表示握手失败，后面跟一段原因（3.7 起都有）。
            throw ProtocolException("服务端拒绝连接：${readString(MAX_REASON_LEN)}")
        }
        val types = ByteArray(count)
        readFully(types, 0, count)
        val hasVnc = types.any { (it.toInt() and 0xFF) == SEC_VNC_AUTH }
        val hasNone = types.any { (it.toInt() and 0xFF) == SEC_NONE }
        val pw = password
        val chosen = when {
            hasVnc && !pw.isNullOrEmpty() -> SEC_VNC_AUTH
            hasNone -> SEC_NONE
            hasVnc -> throw ProtocolException("服务端要求密码，但没有配置 VNC 密码")
            else -> throw ProtocolException(
                "服务端只支持我们不认识的安全类型：" +
                    types.joinToString(",") { (it.toInt() and 0xFF).toString() }
            )
        }
        // txBuf 是共享缓冲，填它和写它必须在同一段临界区里（UI 线程随时可能也在用它）。
        synchronized(writeLock) {
            txBuf[0] = chosen.toByte()
            writeIo(1)
        }

        if (chosen == SEC_VNC_AUTH) vncAuth(pw!!)

        // --- SecurityResult ---
        // 3.7 + None 是唯一不发这条的组合（见上面选版本时的注释）。
        if (!(useMinor == 7 && chosen == SEC_NONE)) {
            val result = readU32()
            if (result != 0L) {
                val why = if (useMinor >= 8) readString(MAX_REASON_LEN) else "认证失败"
                throw ProtocolException("VNC 认证失败：$why")
            }
        }
    }

    /**
     * VNC 的 DES 挑战应答。
     *
     * **密钥的每个字节要做 8 bit 位序反转**。这不是笔误，是 AT&T 当年实现时把 DES 密钥
     * 按位序反着填了，后来所有服务端都跟着这么干，成了事实标准 —— 不反转就永远认证失败，
     * 而且服务端只会回一句「authentication failed」，从错误信息里根本看不出是这个原因。
     *
     * 密码取前 8 字节、不足右侧补 0；challenge 是 16 字节 = 两个 DES 块，ECB 模式下
     * 一次 doFinal 就能出 16 字节。
     */
    private fun vncAuth(pw: String) {
        val challenge = ByteArray(16)
        readFully(challenge, 0, 16)
        // VNC 密码是字节序列不是文本，按 Latin-1 取字节（ASCII 密码下与 UTF-8 等价）。
        val raw = pw.toByteArray(StandardCharsets.ISO_8859_1)
        val key = ByteArray(8)
        for (i in 0 until minOf(8, raw.size)) key[i] = mirrorBits(raw[i])
        val cipher = Cipher.getInstance("DES/ECB/NoPadding")
        // 用 SecretKeySpec 而不是 DESKeySpec：后者会校验弱密钥并抛异常，
        // 而 VNC 的密码经常正好落在 DES 弱密钥上（比如短密码补零），服务端并不在乎。
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "DES"))
        val resp = cipher.doFinal(challenge)
        if (resp.size != 16) throw ProtocolException("DES 应答长度异常：${resp.size}")
        writeIoBytes(resp)
    }

    /** 反转一个字节里 8 个 bit 的顺序（分治法，比逐位循环快且没有分支）。 */
    private fun mirrorBits(b: Byte): Byte {
        var v = b.toInt() and 0xFF
        v = ((v and 0x55) shl 1) or ((v shr 1) and 0x55)
        v = ((v and 0x33) shl 2) or ((v shr 2) and 0x33)
        v = ((v and 0x0F) shl 4) or ((v shr 4) and 0x0F)
        return v.toByte()
    }

    private data class ServerInit(val width: Int, val height: Int, val name: String)

    private fun readServerInit(): ServerInit {
        synchronized(writeLock) {
            txBuf[0] = 1 // ClientInit: shared=1，别把已有的会话踢掉
            writeIo(1)
        }
        val w = readU16()
        val h = readU16()
        skipFully(16)  // 服务端的 PixelFormat：我们下一步就用 SetPixelFormat 覆盖掉，读了也没用
        val name = readString(MAX_NAME_LEN)
        return ServerInit(w, h, name)
    }

    /**
     * 强制 32bpp / depth 24 / 小端 / true colour，r|g|b 各 8 bit。
     *
     * 这样线上每像素就是固定的 4 字节 `[B,G,R,x]`（小端 + rShift=16 → 红在高位字节），
     * 合成 ARGB 只是三次移位，不用管服务端原生格式是 16bpp 还是带调色板 ——
     * 转换的活丢给服务端做，它在同一台机器上、还有现成的高度优化路径。
     */
    private fun sendSetPixelFormat() {
        synchronized(writeLock) {
            txBuf[0] = MSG_SET_PIXEL_FORMAT
            txBuf[1] = 0; txBuf[2] = 0; txBuf[3] = 0
            txBuf[4] = 32            // bits-per-pixel
            txBuf[5] = 24            // depth
            txBuf[6] = 0             // big-endian-flag：0 = 小端
            txBuf[7] = 1             // true-colour-flag
            putU16(8, 255)           // red-max
            putU16(10, 255)          // green-max
            putU16(12, 255)          // blue-max
            txBuf[14] = 16           // red-shift
            txBuf[15] = 8            // green-shift
            txBuf[16] = 0            // blue-shift
            txBuf[17] = 0; txBuf[18] = 0; txBuf[19] = 0 // padding
            writeIo(20)
        }
    }

    /**
     * 只声明我们真解得了的编码，**按优先级从高到低**。
     *
     * 千万别顺手加 Tight/Hextile/RRE：服务端会挑列表里靠前它也支持的那个用，
     * 我们解不了就是整屏花屏 + 流错位，而且现象很像「网络坏了」，极难排查。
     */
    private fun sendSetEncodings() {
        val encs = intArrayOf(ENC_ZRLE, ENC_COPY_RECT, ENC_RAW, PSEUDO_DESKTOP_SIZE, PSEUDO_LAST_RECT)
        synchronized(writeLock) {
            txBuf[0] = MSG_SET_ENCODINGS
            txBuf[1] = 0
            putU16(2, encs.size)
            var off = 4
            for (e in encs) {
                putU32(off, e)
                off += 4
            }
            writeIo(off)
        }
    }

    // ============================================================
    // 主循环
    // ============================================================

    private fun messageLoop() {
        while (!closed) {
            when (val msg = readU8()) {
                SRV_FRAMEBUFFER_UPDATE -> {
                    handleFramebufferUpdate()
                    // 一次更新处理完再要下一次：只保持一个请求在飞，避免服务端堆积。
                    val full = pendingFullRequest
                    pendingFullRequest = false
                    synchronized(writeLock) {
                        buildUpdateRequest(!full, fbWidth, fbHeight)
                        writeIo(10)
                    }
                }
                // 我们是 true-colour，服务端本不该发这个；但发了就必须读干净，否则整条流错位。
                SRV_SET_COLOUR_MAP -> {
                    skipFully(1)                 // padding
                    skipFully(2)                 // first-colour
                    val n = readU16()
                    skipFully(n.toLong() * 6)    // 每项 RGB 各 u16
                }
                SRV_BELL -> Unit                 // 无负载；手表上不响铃，忽略
                SRV_SERVER_CUT_TEXT -> {
                    skipFully(3)                 // padding
                    val len = readU32()
                    // 剪贴板我们暂时不接（要接就得处理编码和权限），但字节必须读干净。
                    // 用 skipFully 而不是分配 len 大小的数组：len 是服务端说了算的，
                    // 直接按它分配就是一个远端可触发的 OOM。
                    if (len > MAX_CUT_TEXT) throw ProtocolException("ServerCutText 长度异常：$len")
                    skipFully(len)
                }
                else -> throw ProtocolException("未知的服务端消息类型 $msg（无法继续同步，只能断开）")
            }
        }
    }

    private fun handleFramebufferUpdate() {
        skipFully(1)                 // padding
        val nRects = readU16()
        dirtyValid = false
        var i = 0
        while (i < nRects) {
            val x = readU16()
            val y = readU16()
            val w = readU16()
            val h = readU16()
            when (val enc = readI32()) {
                // LastRect：nRects 此时通常是 0xFFFF（服务端事先不知道要发几个矩形）。
                PSEUDO_LAST_RECT -> return finishUpdate()
                PSEUDO_DESKTOP_SIZE -> {
                    // 伪矩形的 w/h 就是新尺寸。旧缓冲要作废，所以先把已经画好的部分交出去，
                    // 否则上层拿到的是「旧尺寸的脏区 + 新尺寸的缓冲」，必崩。
                    finishUpdate()
                    resizeFramebuffer(w, h)
                    pendingFullRequest = true
                }
                ENC_RAW -> {
                    checkRect(x, y, w, h)
                    decodeRaw(x, y, w, h)
                    markDirty(x, y, w, h)
                }
                ENC_COPY_RECT -> {
                    checkRect(x, y, w, h)
                    decodeCopyRect(x, y, w, h)
                    markDirty(x, y, w, h)
                }
                ENC_ZRLE -> {
                    checkRect(x, y, w, h)
                    decodeZrle(x, y, w, h)
                    markDirty(x, y, w, h)
                }
                else -> throw ProtocolException("服务端用了我们没声明的编码 $enc（流已无法同步）")
            }
            i++
        }
        finishUpdate()
    }

    private fun finishUpdate() {
        if (!dirtyValid) return
        val l = dirtyL
        val t = dirtyT
        val r = dirtyR
        val b = dirtyB
        dirtyValid = false
        val px = pixels
        val w = fbWidth
        val h = fbHeight
        safeCallback { listener.onFrame(px, w, h, l, t, r, b) }
    }

    private fun markDirty(x: Int, y: Int, w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        if (!dirtyValid) {
            dirtyL = x; dirtyT = y; dirtyR = x + w; dirtyB = y + h
            dirtyValid = true
        } else {
            if (x < dirtyL) dirtyL = x
            if (y < dirtyT) dirtyT = y
            if (x + w > dirtyR) dirtyR = x + w
            if (y + h > dirtyB) dirtyB = y + h
        }
    }

    private fun resizeFramebuffer(w: Int, h: Int) {
        if (w <= 0 || h <= 0 || w > MAX_DIM || h > MAX_DIM) {
            throw ProtocolException("桌面尺寸不合理：${w}x$h")
        }
        // 简单起见不做旧内容搬运：改尺寸后紧跟一次非增量请求，整屏会重发。
        pixels = IntArray(w * h) { OPAQUE_BLACK }
        fbWidth = w
        fbHeight = h
        dirtyValid = false
        safeCallback { listener.onDesktopSize(w, h) }
    }

    private fun checkRect(x: Int, y: Int, w: Int, h: Int) {
        if (x + w > fbWidth || y + h > fbHeight) {
            throw ProtocolException("矩形 $x,$y ${w}x$h 超出帧缓冲 ${fbWidth}x$fbHeight")
        }
    }

    // ============================================================
    // 编码解码
    // ============================================================

    /** Raw：w*h 个 4 字节像素。逐行读，避免为一个整屏矩形一次性开几 MB 的临时数组。 */
    private fun decodeRaw(x: Int, y: Int, w: Int, h: Int) {
        val need = w * 4
        if (rowBuf.size < need) rowBuf = ByteArray(need)
        val buf = rowBuf
        val px = pixels
        for (row in 0 until h) {
            readFully(buf, 0, need)
            var di = (y + row) * fbWidth + x
            var si = 0
            for (col in 0 until w) {
                px[di++] = OPAQUE or
                    ((buf[si + 2].toInt() and 0xFF) shl 16) or
                    ((buf[si + 1].toInt() and 0xFF) shl 8) or
                    (buf[si].toInt() and 0xFF)
                si += 4
            }
        }
    }

    /**
     * CopyRect：屏幕内搬块（滚动、拖窗口）。
     *
     * 源区和目标区**可能重叠**：往下搬的时候必须从最后一行开始拷，否则先写的行会盖掉
     * 还没读的源行，结果就是熟悉的「拖影/条纹」。同一行内的水平重叠不用管 ——
     * System.arraycopy 对同一数组的重叠区间有 memmove 语义，是安全的。
     */
    private fun decodeCopyRect(x: Int, y: Int, w: Int, h: Int) {
        val srcX = readU16()
        val srcY = readU16()
        if (srcX + w > fbWidth || srcY + h > fbHeight) {
            throw ProtocolException("CopyRect 源区 $srcX,$srcY 超出帧缓冲")
        }
        val px = pixels
        val stride = fbWidth
        if (y > srcY) {
            for (row in h - 1 downTo 0) {
                System.arraycopy(px, (srcY + row) * stride + srcX, px, (y + row) * stride + x, w)
            }
        } else {
            for (row in 0 until h) {
                System.arraycopy(px, (srcY + row) * stride + srcX, px, (y + row) * stride + x, w)
            }
        }
    }

    /**
     * ZRLE：矩形被切成 64x64 的瓦片，每瓦片一个 subencoding，整体再过一遍 zlib。
     *
     * 两个致命细节：
     *  1. zlib 流是**整条连接共用一个** [inflater]（服务端那边也是一个 deflater 从头压到尾），
     *     每个矩形只是这条流上的一段。每个矩形新建 Inflater = 从第二个矩形起全是垃圾。
     *  2. 在我们强制的 32bpp/depth24 格式下，ZRLE 的 CPIXEL 是**压缩过的 3 字节**（丢掉没用的
     *     最高字节），不是 4 字节。按 4 字节读会立刻错位。
     */
    private fun decodeZrle(x: Int, y: Int, w: Int, h: Int) {
        val len = readU32()
        if (len > MAX_ZRLE_CHUNK) throw ProtocolException("ZRLE 数据块过大：$len")
        val n = len.toInt()
        if (n == 0) return
        if (zChunk.size < n) zChunk = ByteArray(n)
        readFully(zChunk, 0, n)
        inflater.setInput(zChunk, 0, n)

        var ty = 0
        while (ty < h) {
            val th = if (h - ty < TILE) h - ty else TILE
            var tx = 0
            while (tx < w) {
                val tw = if (w - tx < TILE) w - tx else TILE
                decodeZrleTile(x + tx, y + ty, tw, th)
                tx += TILE
            }
            ty += TILE
        }

        // 矩形收尾自检：解出来的字节应该刚好用完。还剩说明我们的瓦片解析和服务端不一致，
        // 继续下去只会静默画错，不如当场炸出来。
        if (zPos != zLim) {
            throw ProtocolException("ZRLE 矩形解码后剩 ${zLim - zPos} 字节未消费")
        }
        drainInflaterInput()
    }

    private fun decodeZrleTile(x: Int, y: Int, tw: Int, th: Int) {
        val total = tw * th
        when (val sub = zReadByte()) {
            0 -> { // 原始瓦片：tw*th 个 CPIXEL
                val need = total * 3
                zRead(tileBuf, 0, need)
                var si = 0
                for (row in 0 until th) {
                    var di = (y + row) * fbWidth + x
                    for (col in 0 until tw) {
                        pixels[di++] = cpixelAt(tileBuf, si)
                        si += 3
                    }
                }
            }
            1 -> { // 纯色
                val c = zReadCPixel()
                for (row in 0 until th) {
                    val base = (y + row) * fbWidth + x
                    Arrays.fill(pixels, base, base + tw, c)
                }
            }
            in 2..16 -> { // 调色板 + 位打包索引
                readPalette(sub)
                // 索引位宽只有三档；注意**每行末尾补齐到字节边界**，
                // 不补的话从第二行起所有像素都会偏，表现为斜条纹。
                val bits = if (sub == 2) 1 else if (sub <= 4) 2 else 4
                val mask = (1 shl bits) - 1
                for (row in 0 until th) {
                    var di = (y + row) * fbWidth + x
                    var cur = 0
                    var avail = 0
                    for (col in 0 until tw) {
                        if (avail == 0) {
                            cur = zReadByte()
                            avail = 8
                        }
                        avail -= bits
                        pixels[di++] = palette[(cur shr avail) and mask]
                    }
                    // 行末剩下的 bit 直接丢弃 —— 下一行从新的字节开始。
                }
            }
            128 -> { // 纯 RLE
                var done = 0
                while (done < total) {
                    val c = zReadCPixel()
                    val run = readRunLength()
                    if (done + run > total) throw ProtocolException("ZRLE RLE 游程越过瓦片边界")
                    fillRun(x, y, tw, done, run, c)
                    done += run
                }
            }
            // 17..127 是空洞（调色板最多 16 色），129 被规范明确定义为非法值：
            // 走到这儿说明流已经错位了，早报早好。
            in 17..129 -> throw ProtocolException("ZRLE subencoding $sub 非法")
            else -> { // 130..255：调色板 RLE，N = sub-128（2..127）
                val n = sub - 128
                readPalette(n)
                var done = 0
                while (done < total) {
                    val b = zReadByte()
                    val idx = b and 0x7F
                    if (idx >= n) throw ProtocolException("ZRLE 调色板索引越界：$idx/$n")
                    // 高位为 1 才跟游程长度；否则就是单个像素。
                    val run = if (b >= 128) readRunLength() else 1
                    if (done + run > total) throw ProtocolException("ZRLE 调色板游程越过瓦片边界")
                    fillRun(x, y, tw, done, run, palette[idx])
                    done += run
                }
            }
        }
    }

    private fun readPalette(n: Int) {
        for (i in 0 until n) palette[i] = zReadCPixel()
    }

    /** 游程长度：一串 255 表示继续累加，遇到 <255 的字节结束，实际长度 = 累加和 + 1。 */
    private fun readRunLength(): Int {
        var run = 1
        while (true) {
            val b = zReadByte()
            run += b
            if (b != 255) return run
            if (run > MAX_RUN) throw ProtocolException("ZRLE 游程长度异常")
        }
    }

    /** 把瓦片内第 [start] 个像素起的 [count] 个像素填成 [color]（按瓦片宽度折行）。 */
    private fun fillRun(x: Int, y: Int, tw: Int, start: Int, count: Int, color: Int) {
        var idx = start
        var remain = count
        while (remain > 0) {
            val row = idx / tw
            val col = idx % tw
            val n = if (remain < tw - col) remain else tw - col
            val base = (y + row) * fbWidth + x + col
            Arrays.fill(pixels, base, base + n, color)
            idx += n
            remain -= n
        }
    }

    /** CPIXEL 在我们这个像素格式下是 3 字节，顺序 [B,G,R]。 */
    private fun cpixelAt(b: ByteArray, i: Int): Int =
        OPAQUE or
            ((b[i + 2].toInt() and 0xFF) shl 16) or
            ((b[i + 1].toInt() and 0xFF) shl 8) or
            (b[i].toInt() and 0xFF)

    private fun zReadCPixel(): Int {
        zRead(cpixBuf, 0, 3)
        return cpixelAt(cpixBuf, 0)
    }

    // ---- 流式解压读取器 ----
    // 一次 inflate 不保证给够本次要的字节，所以统一走「不够就再 inflate」的小读取器，
    // 而不是假设「setInput 之后一次 inflate 就能拿到整个矩形」。

    private fun zReadByte(): Int {
        if (zPos == zLim) zRefill()
        return zOut[zPos++].toInt() and 0xFF
    }

    private fun zRead(dst: ByteArray, off: Int, len: Int) {
        var d = off
        var remain = len
        while (remain > 0) {
            if (zPos == zLim) zRefill()
            val n = if (remain < zLim - zPos) remain else zLim - zPos
            System.arraycopy(zOut, zPos, dst, d, n)
            zPos += n
            d += n
            remain -= n
        }
    }

    private fun zRefill() {
        zPos = 0
        zLim = 0
        while (zLim == 0) {
            if (inflater.finished()) throw ProtocolException("ZRLE：zlib 流已结束但解码还要数据")
            if (inflater.needsInput()) throw ProtocolException("ZRLE：本矩形的压缩数据用完了但瓦片还没解完")
            if (inflater.needsDictionary()) throw ProtocolException("ZRLE：需要预置字典（服务端不该这么做）")
            val n = try {
                inflater.inflate(zOut, 0, zOut.size)
            } catch (e: DataFormatException) {
                throw ProtocolException("ZRLE zlib 数据损坏：${e.message}")
            }
            zLim = n
        }
    }

    /**
     * 把本矩形输入里剩下的字节喂完。
     *
     * zlib 每个矩形结尾是一个 Z_SYNC_FLUSH 标记（00 00 FF FF），它不产生任何输出，
     * 所以我们「拿够字节就停」的时候它往往还躺在输入缓冲里没被消费。
     * 而 Java 的 `Inflater.setInput` 会**直接丢弃上一段没消费完的输入** ——
     * 下一个矩形就从半个标记开始解，必然是垃圾。所以这里主动再空转几次把它吃掉。
     */
    private fun drainInflaterInput() {
        var guard = 0
        while (!inflater.needsInput() && !inflater.finished() && guard++ < 8) {
            val n = try {
                inflater.inflate(zOut, 0, zOut.size)
            } catch (e: DataFormatException) {
                throw ProtocolException("ZRLE 收尾时 zlib 数据损坏：${e.message}")
            }
            if (n > 0) throw ProtocolException("ZRLE：矩形之后还解出 $n 字节，解码器与服务端不同步")
            if (n == 0) break
        }
    }

    // ============================================================
    // 读写原语
    // ============================================================

    /** InputStream.read 不保证读满，必须自己循环 —— 这是网络代码最常见的一类隐性 bug。 */
    private fun readFully(b: ByteArray, off: Int, len: Int) {
        var n = 0
        while (n < len) {
            val r = ins.read(b, off + n, len - n)
            if (r < 0) throw EOFException("连接被服务端关闭")
            n += r
        }
    }

    private fun readU8(): Int {
        val r = ins.read()
        if (r < 0) throw EOFException("连接被服务端关闭")
        return r
    }

    private fun readU16(): Int {
        val hi = readU8()
        val lo = readU8()
        return (hi shl 8) or lo
    }

    private fun readI32(): Int {
        val a = readU8()
        val b = readU8()
        val c = readU8()
        val d = readU8()
        return (a shl 24) or (b shl 16) or (c shl 8) or d
    }

    /** RFB 的长度字段是无符号 32 位，用 Long 接，免得大长度被读成负数绕过校验。 */
    private fun readU32(): Long = readI32().toLong() and 0xFFFFFFFFL

    private fun skipFully(n: Long) {
        var remain = n
        while (remain > 0) {
            val want = if (remain < skipBuf.size) remain.toInt() else skipBuf.size
            readFully(skipBuf, 0, want)
            remain -= want
        }
    }

    /** u32 长度 + UTF-8 字节。坏字节由 String(ByteArray, Charset) 自动替换成 U+FFFD，不会抛。 */
    private fun readString(maxLen: Int): String {
        val len = readU32()
        if (len > maxLen) throw ProtocolException("字符串字段过长：$len")
        if (len == 0L) return ""
        val b = ByteArray(len.toInt())
        readFully(b, 0, b.size)
        return String(b, StandardCharsets.UTF_8)
    }

    private fun putU16(off: Int, v: Int) {
        txBuf[off] = ((v shr 8) and 0xFF).toByte()
        txBuf[off + 1] = (v and 0xFF).toByte()
    }

    private fun putU32(off: Int, v: Int) {
        txBuf[off] = ((v shr 24) and 0xFF).toByte()
        txBuf[off + 1] = ((v shr 16) and 0xFF).toByte()
        txBuf[off + 2] = ((v shr 8) and 0xFF).toByte()
        txBuf[off + 3] = (v and 0xFF).toByte()
    }

    /** 调用前必须持 [writeLock]。 */
    private fun buildUpdateRequest(incremental: Boolean, w: Int, h: Int) {
        txBuf[0] = MSG_FB_UPDATE_REQUEST
        txBuf[1] = if (incremental) 1.toByte() else 0.toByte()
        putU16(2, 0)
        putU16(4, 0)
        putU16(6, w)
        putU16(8, h)
    }

    /** IO 线程用：写失败就抛，由 runIo 的兜底转成 onError。调用前必须持 [writeLock]。 */
    private fun writeIo(len: Int) {
        val o = outs ?: throw IOException("连接尚未建立")
        o.write(txBuf, 0, len)
        o.flush()
    }

    private fun writeIoBytes(b: ByteArray) {
        synchronized(writeLock) {
            val o = outs ?: throw IOException("连接尚未建立")
            o.write(b)
            o.flush()
        }
    }

    /**
     * UI 线程用：写失败**不**在这里报错，只把 socket 关掉。
     * 读循环会立刻醒来走统一的错误路径 —— 这样 onError 永远只从 IO 线程发出一次。
     * 调用前必须持 [writeLock]。
     */
    private fun writeFromUi(len: Int) {
        try {
            writeIo(len)
        } catch (_: IOException) {
            closeSocketQuietly()
        }
    }

    // ============================================================
    // 收尾
    // ============================================================

    private fun closeSocketQuietly() {
        val s = socket
        if (s != null) {
            try {
                s.close()
            } catch (_: IOException) {
            }
        }
    }

    private fun reportError(message: String) {
        if (!errorNotified.compareAndSet(false, true)) return
        safeCallback { listener.onError(message) }
    }

    private fun notifyClosed() {
        if (!closedNotified.compareAndSet(false, true)) return
        safeCallback { listener.onClosed() }
    }

    /**
     * 回调用 try/catch 包住：上层是 UI 代码，它抛异常不该把协议线程打死
     * （更不该让 onClosed 收不到，那样上层会永远显示「连接中」）。
     * InterruptedException 不吞 —— 吞了就等于把中断信号弄丢。
     */
    private inline fun safeCallback(block: () -> Unit) {
        try {
            block()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw e
        } catch (_: Exception) {
            // 忽略上层回调自己的异常
        }
    }

    private fun describe(t: Throwable): String = when (t) {
        is ProtocolException -> t.message ?: "协议错误"
        is EOFException -> "连接被服务端关闭"
        is java.net.SocketTimeoutException -> "连接 $host:$port 超时"
        is java.net.ConnectException -> "连不上 $host:$port（VNC 服务端没起来？）"
        else -> t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
    }

    /** 内部用：凡是「流已经没法同步了」的情况都抛这个，统一转成一句人话给上层。 */
    private class ProtocolException(message: String) : IOException(message)

    private companion object {
        const val CONNECT_TIMEOUT_MS = 10_000

        // 客户端 → 服务端
        const val MSG_SET_PIXEL_FORMAT: Byte = 0
        const val MSG_SET_ENCODINGS: Byte = 2
        const val MSG_FB_UPDATE_REQUEST: Byte = 3
        const val MSG_KEY_EVENT: Byte = 4
        const val MSG_POINTER_EVENT: Byte = 5

        // 服务端 → 客户端
        const val SRV_FRAMEBUFFER_UPDATE = 0
        const val SRV_SET_COLOUR_MAP = 1
        const val SRV_BELL = 2
        const val SRV_SERVER_CUT_TEXT = 3

        const val SEC_NONE = 1
        const val SEC_VNC_AUTH = 2

        const val ENC_RAW = 0
        const val ENC_COPY_RECT = 1
        const val ENC_ZRLE = 16
        const val PSEUDO_DESKTOP_SIZE = -223
        const val PSEUDO_LAST_RECT = -224

        const val TILE = 64

        /** 0xFF000000：alpha 恒不透明。写成负十六进制字面量是为了让它是编译期常量。 */
        const val OPAQUE = -0x1000000
        const val OPAQUE_BLACK = -0x1000000

        // 上限都是「远端说了算的长度」的护栏：不设就是一个远端可触发的 OOM。
        const val MAX_DIM = 8192
        const val MAX_NAME_LEN = 64 * 1024
        const val MAX_REASON_LEN = 64 * 1024
        const val MAX_CUT_TEXT = 64L * 1024 * 1024
        const val MAX_ZRLE_CHUNK = 32L * 1024 * 1024
        const val MAX_RUN = 16_777_216
    }
}
