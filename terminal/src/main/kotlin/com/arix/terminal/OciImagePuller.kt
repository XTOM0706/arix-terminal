package com.arix.terminal

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.zip.GZIPInputStream
import kotlin.coroutines.coroutineContext

/**
 * OCI / Docker 镜像拉取器 —— 把 `repo:tag` 直接变成一个可以 proot 进去的 rootfs。
 *
 * **为什么走这条路**（2026-07-25 定）：硬编码 rootfs 直链已经被上游打脸多次——Arch 官方 rootfs 涨到
 * 780MB、openSUSE 的 lxc 包下架、Alpine/Ubuntu 的点版本号写死就过期。而容器基础镜像的 `repo:tag`
 * 是上游长期维护的稳定名字，内容随上游滚，体积还小得多。新版 proot-distro 也是这么改的。
 *
 * **实现的是 Registry HTTP API v2 的只读子集**（不引第三方依赖，[DistroInstaller] 的手写 tar reader 直接复用）：
 *   1. `GET /v2/<repo>/manifests/<tag>` —— 首次多半 401，按响应头 `WWW-Authenticate: Bearer realm=…,service=…,scope=…`
 *      去 realm 换一个匿名 pull token，带上再来一次（Docker Hub / ghcr.io / quay 都是这套，不用为每家写分支）。
 *   2. 拿到的若是 **manifest list / image index**，从 `manifests[]` 里挑 `platform.os=linux` +
 *      `architecture=arm64` 那份，再取它的镜像 manifest；**挑不到就明确报错**，绝不静默装一个 x86 的跑不起来。
 *   3. `layers[]` 逐层 `GET /v2/<repo>/blobs/<digest>`，每层是一个 tar.gz，**边下边解**（不落中间文件——
 *      手表存储金贵，一个 70MB 镜像不该先占 70MB 临时文件再占一份解压后的）。
 *   4. 按 OCI 规范处理 **whiteout**：`.wh.<name>` 表示上层把下层的这个文件删了，`.wh..wh..opq` 表示
 *      整个目录以下层内容作废。不处理它的话，`debian:slim` 这类多层镜像会残留下层已删的文件。
 *
 * **国内加速**：主机名整体换成镜像站再试一遍（[cnMirrorsFor]）。镜像站同样吃上面那套 token 流程。
 *
 * 铁律（与 [DistroInstaller] 同款）：suspend 路径 `catch` 先重抛 [CancellationException]；
 * 取消/失败要删掉半截 rootfs，绝不留一个「看起来装好了其实是残的」环境。
 */
object OciImagePuller {

    private const val TAG = "OciImagePuller"

    const val DOCKER_HUB = "registry-1.docker.io"
    const val GHCR = "ghcr.io"
    const val QUAY = "quay.io"

    private const val CONNECT_TIMEOUT = 30_000
    private const val READ_TIMEOUT = 60_000
    private const val MAX_REDIRECTS = 10
    private const val USER_AGENT = "Arix-Terminal/1.0"

    /** manifest 协商：索引/清单、OCI/Docker 四种都要，不然有的仓库只回 v1 老格式。 */
    private val MANIFEST_ACCEPT = listOf(
        "application/vnd.oci.image.index.v1+json",
        "application/vnd.docker.distribution.manifest.list.v2+json",
        "application/vnd.oci.image.manifest.v1+json",
        "application/vnd.docker.distribution.manifest.v2+json",
    ).joinToString(", ")

    /**
     * 国内镜像站。**只换主机名**，路径与鉴权流程原样——这些站都是透明反代。
     * 站点会来会走，所以：任何一个不通都只是少一条回退，不影响主源；主源本身也一直在列。
     */
    private fun cnMirrorsFor(registry: String): List<String> = when (registry) {
        DOCKER_HUB -> listOf("docker.m.daocloud.io", "docker.1ms.run", "dockerproxy.net")
        GHCR -> listOf("ghcr.m.daocloud.io")
        QUAY -> listOf("quay.m.daocloud.io")
        else -> emptyList()
    }

    /** Docker Hub 的官方镜像要补 `library/` 前缀（`ubuntu` → `library/ubuntu`）。 */
    private fun normalizeRepo(registry: String, repo: String): String =
        if (registry == DOCKER_HUB && !repo.contains('/')) "library/$repo" else repo

    /**
     * 拉取 [src] 到 [rootfs]（调用方负责已清空该目录）。
     * @return null=成功；非 null=给用户看的失败原因。
     * @param onProgress 0..1（按各层 size 之和估）；拿不到大小时给 -1f。
     */
    suspend fun pull(
        src: DistroSource.Oci,
        rootfs: java.io.File,
        onProgress: (Float) -> Unit = {},
        onLog: (String) -> Unit = {},
    ): String? = withContext(Dispatchers.IO) {
        val repo = normalizeRepo(src.registry, src.repo)
        val hosts = listOf(src.registry) + cnMirrorsFor(src.registry)
        var lastErr: String? = null

        for (host in hosts) {
            coroutineContext.ensureActive()
            try {
                onLog(if (host == src.registry) "连接 $host …" else "主源不通，改用镜像 $host …")
                val session = Session(host, repo)
                val manifest = session.fetchManifest(src.tag)
                val layers = pickLayers(session, manifest)
                    ?: return@withContext "这个镜像没有 linux/arm64 版本（本机是 arm64，装了也跑不起来）。" +
                        "换一个支持 arm64 的镜像，或在「自定义镜像」里指定 ARM 版仓库。"
                onLog("共 ${layers.size} 层，开始下载解压 …")
                extractLayers(session, layers, rootfs, onProgress, onLog)
                return@withContext null
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                lastErr = e.message ?: e.javaClass.simpleName
                Log.w(TAG, "拉取失败 @$host：$lastErr")
                // 换下一个源前清掉半截内容，别让两个源的层混在一起
                runCatching { rootfs.deleteRecursively(); rootfs.mkdirs() }
            }
        }
        "拉取镜像失败：${lastErr ?: "无可用源"}"
    }

    // ============================================================
    // 一次拉取的会话：固定 host + repo，缓存 token
    // ============================================================
    private class Session(val host: String, val repo: String) {
        var token: String? = null

        fun base(): String = "https://$host"

        /**
         * 带 401→取 token→重试 的 GET。返回已连接、状态 2xx 的连接，调用方负责 disconnect。
         * 重定向手动跟（blob 常 302 到对象存储，且**跳转后不能再带 Authorization**，否则 S3 会因
         * 双重鉴权直接 400——这是拉镜像最经典的坑）。
         */
        fun open(url: String, accept: String, allowAuthRetry: Boolean = true): HttpURLConnection {
            var current = url
            var hops = 0
            var sendAuth = true
            while (true) {
                val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = CONNECT_TIMEOUT
                    readTimeout = READ_TIMEOUT
                    setRequestProperty("User-Agent", USER_AGENT)
                    setRequestProperty("Accept", accept)
                    token?.takeIf { sendAuth }?.let { setRequestProperty("Authorization", "Bearer $it") }
                }
                conn.connect()
                val code = conn.responseCode
                when {
                    code == 401 && allowAuthRetry -> {
                        val challenge = conn.getHeaderField("WWW-Authenticate")
                        runCatching { conn.disconnect() }
                        token = fetchToken(challenge)
                            ?: throw IOException("需要登录但拿不到匿名令牌（HTTP 401）")
                        // 拿到 token 后原样重来一次；再 401 就不折腾了（allowAuthRetry=false）
                        return open(url, accept, allowAuthRetry = false)
                    }
                    code in 300..399 -> {
                        val loc = conn.getHeaderField("Location") ?: throw IOException("重定向 $code 缺 Location")
                        runCatching { conn.disconnect() }
                        if (hops++ >= MAX_REDIRECTS) throw IOException("重定向次数过多")
                        val next = URL(URL(current), loc)
                        // 跨主机跳转（blob → 对象存储）不再带 Authorization
                        if (!next.host.equals(URL(current).host, ignoreCase = true)) sendAuth = false
                        current = next.toString()
                    }
                    code in 200..299 -> return conn
                    else -> {
                        val body = runCatching { conn.errorStream?.bufferedReader()?.readText()?.take(300) }.getOrNull()
                        runCatching { conn.disconnect() }
                        throw IOException("HTTP $code${if (body.isNullOrBlank()) "" else "：$body"}")
                    }
                }
            }
        }

        fun getString(url: String, accept: String): String {
            val conn = open(url, accept)
            try {
                return conn.inputStream.bufferedReader().readText()
            } finally {
                runCatching { conn.disconnect() }
            }
        }

        fun fetchManifest(ref: String): JSONObject =
            JSONObject(getString("${base()}/v2/$repo/manifests/$ref", MANIFEST_ACCEPT))

        /**
         * 按 `WWW-Authenticate` 里的 realm/service/scope 换匿名 pull 令牌。
         * 没有 challenge（少数私有反代直接 401 不给头）时，按 Docker Hub 的默认端点碰一次运气。
         */
        private fun fetchToken(challenge: String?): String? {
            val params = parseChallenge(challenge)
            val realm = params["realm"] ?: if (host.contains("docker")) "https://auth.docker.io/token" else return null
            val service = params["service"] ?: "registry.docker.io"
            val scope = params["scope"] ?: "repository:$repo:pull"
            val url = buildString {
                append(realm)
                append(if (realm.contains('?')) '&' else '?')
                append("service=").append(enc(service))
                append("&scope=").append(enc(scope))
            }
            return try {
                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = true
                    connectTimeout = CONNECT_TIMEOUT
                    readTimeout = READ_TIMEOUT
                    setRequestProperty("User-Agent", USER_AGENT)
                    setRequestProperty("Accept", "application/json")
                }
                val text = try {
                    if (conn.responseCode !in 200..299) return null
                    conn.inputStream.bufferedReader().readText()
                } finally {
                    runCatching { conn.disconnect() }
                }
                val o = JSONObject(text)
                // Docker Hub 给 "token"，ghcr/quay 有的给 "access_token"，两个都认
                o.optString("token").takeIf { it.isNotBlank() }
                    ?: o.optString("access_token").takeIf { it.isNotBlank() }
            } catch (e: Exception) {
                Log.w(TAG, "取匿名令牌失败：${e.message}")
                null
            }
        }

        private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

        /** `Bearer realm="https://…",service="registry.docker.io",scope="repository:x:pull"` → map。 */
        private fun parseChallenge(h: String?): Map<String, String> {
            if (h.isNullOrBlank()) return emptyMap()
            val body = h.substringAfter("Bearer", "").ifBlank { return emptyMap() }
            return Regex("""(\w+)="([^"]*)"""").findAll(body)
                .associate { it.groupValues[1].lowercase() to it.groupValues[2] }
        }
    }

    // ============================================================
    // manifest 解析：挑 arm64 → 取层列表
    // ============================================================
    private class Layer(val digest: String, val size: Long, val mediaType: String)

    /**
     * 从 manifest（可能是索引）里解出 arm64 的层列表。挑不到 arm64 返回 null。
     *
     * 兼容三种形态：① OCI index / Docker manifest list（有 `manifests[]`）；
     * ② 直接就是单架构镜像 manifest（有 `layers[]`）；③ 索引里嵌套索引（少见，再解一层）。
     */
    private fun pickLayers(session: Session, manifest: JSONObject): List<Layer>? {
        manifest.optJSONArray("layers")?.let { arr ->
            return (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                Layer(o.optString("digest"), o.optLong("size", -1L), o.optString("mediaType"))
            }
        }
        val list = manifest.optJSONArray("manifests") ?: return null
        var chosen: String? = null
        var chosenVariant = ""
        for (i in 0 until list.length()) {
            val o = list.optJSONObject(i) ?: continue
            val p = o.optJSONObject("platform") ?: continue
            val os = p.optString("os")
            val arch = p.optString("architecture")
            if (os != "linux") continue
            if (arch != "arm64" && arch != "aarch64") continue
            val variant = p.optString("variant")
            // v8 优先（现代 arm64 手机/手表都是 v8+）；没写 variant 的也收
            if (chosen == null || (chosenVariant != "v8" && variant == "v8")) {
                chosen = o.optString("digest"); chosenVariant = variant
            }
        }
        val digest = chosen ?: return null
        val sub = session.fetchManifest(digest)
        return pickLayers(session, sub)
    }

    // ============================================================
    // 逐层下载解压
    // ============================================================
    private suspend fun extractLayers(
        session: Session,
        layers: List<Layer>,
        rootfs: java.io.File,
        onProgress: (Float) -> Unit,
        onLog: (String) -> Unit,
    ) {
        rootfs.mkdirs()
        val total = layers.sumOf { if (it.size > 0) it.size else 0L }
        var done = 0L
        for ((idx, layer) in layers.withIndex()) {
            coroutineContext.ensureActive()
            if (layer.digest.isBlank()) continue
            val mt = layer.mediaType
            if (mt.contains("zstd")) throw IOException("这个镜像用了 zstd 压缩的层，暂不支持（换一个镜像或 tag）")
            if (mt.contains("foreign")) { onLog("跳过外部层 ${idx + 1}"); continue }

            onLog("第 ${idx + 1}/${layers.size} 层 …")
            val conn = session.open("${session.base()}/v2/${session.repo}/blobs/${layer.digest}", "*/*")
            try {
                val counted = CountingStream(conn.inputStream.buffered()) { n ->
                    val cur = done + n
                    onProgress(if (total > 0) (cur.toFloat() / total).coerceIn(0f, 1f) else -1f)
                }
                // 内容校验：digest 以前只用来拼 URL，从不比对内容。而拉不动时会自动回退到
                // 第三方镜像站（daocloud / 1ms.run / dockerproxy），等于任何一个镜像站或中间人
                // 都能把任意 rootfs 塞进手表，而它随后要被 proot 跑起来。这里边解边算、层末比对。
                val digested = DigestStream(counted, layer.digest)
                // 层几乎总是 gzip；OCI 也允许未压缩的 tar，按 mediaType 判
                val tar: InputStream = if (mt.endsWith("tar")) digested else GZIPInputStream(digested)
                DistroInstaller.extractTarStream(tar, rootfs, whiteout = true)
                digested.drain()          // gzip 可能没读到流尾，补齐才能算全量摘要
                digested.verify()
                done += if (layer.size > 0) layer.size else 0L
            } finally {
                runCatching { conn.disconnect() }
            }
        }
    }

    /**
     * 数着字节走的输入流，用来把「下了多少」喂给进度条。
     *
     * **按整数百分比节流**：gzip 默认 512 字节读一次，30MB 的层就是六万多次回调，
     * 每次都写一遍 Compose state → 整页重组打爆，进度条反而更不跟手。
     */
    private class CountingStream(ins: InputStream, val onCount: (Long) -> Unit) : FilterInputStream(ins) {
        private var count = 0L
        private var lastReported = -1L
        override fun read(): Int = super.read().also { if (it >= 0) bump(1) }
        override fun read(b: ByteArray, off: Int, len: Int): Int =
            super.read(b, off, len).also { if (it > 0) bump(it.toLong()) }

        private fun bump(n: Long) {
            count += n
            val step = count / REPORT_BYTES
            if (step != lastReported) { lastReported = step; onCount(count) }
        }

        companion object { private const val REPORT_BYTES = 256L * 1024 }
    }

    /** 边读边算 sha256，读完与 manifest 里的 digest 比对。 */
    private class DigestStream(ins: InputStream, private val expect: String) : FilterInputStream(ins) {
        private val md = java.security.MessageDigest.getInstance("SHA-256")
        override fun read(): Int = super.read().also { if (it >= 0) md.update(it.toByte()) }
        override fun read(b: ByteArray, off: Int, len: Int): Int =
            super.read(b, off, len).also { if (it > 0) md.update(b, off, it) }

        /** 把没读完的尾巴抽干（gzip 解完 tar 后常还剩几个字节没被读走）。 */
        fun drain() {
            val buf = ByteArray(8192)
            while (true) { if (read(buf, 0, buf.size) < 0) break }
        }

        fun verify() {
            val algo = expect.substringBefore(':', "sha256")
            if (algo != "sha256") return              // 别的算法（罕见）：不拦，只是不校验
            val hex = md.digest().joinToString("") { "%02x".format(it) }
            if (!expect.endsWith(hex))
                throw IOException("镜像层校验失败（内容与 digest 对不上，可能是镜像站被篡改或传输出错）")
        }
    }

    /**
     * 给「自定义镜像」页做的连通性/架构预检：只拉 manifest，不下层。
     * @return null=可用；非 null=原因。
     */
    suspend fun probe(src: DistroSource.Oci): String? = withContext(Dispatchers.IO) {
        val repo = normalizeRepo(src.registry, src.repo)
        val hosts = listOf(src.registry) + cnMirrorsFor(src.registry)
        var lastErr: String? = null
        for (host in hosts) {
            coroutineContext.ensureActive()
            try {
                val s = Session(host, repo)
                val m = s.fetchManifest(src.tag)
                return@withContext if (pickLayers(s, m) == null) "该镜像没有 linux/arm64 版本" else null
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                lastErr = e.message ?: e.javaClass.simpleName
            }
        }
        "连不上：${lastErr ?: "无可用源"}"
    }

    /** 给 Context 参数留个位（未来要按 prefs 让用户自定义镜像站时用）——现在不读 prefs，保持纯函数。 */
    @Suppress("UNUSED_PARAMETER")
    fun mirrorsInfo(ctx: Context): String = "国内加速：daocloud / 1ms.run / dockerproxy（自动回退）"
}
