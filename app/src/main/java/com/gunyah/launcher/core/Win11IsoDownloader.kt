package com.gunyah.launcher.core

import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 官方 Windows 11 ARM64 ISO 下载引擎（v1.9.98）。
 *
 * 微软下载页背后是 software-download-connector API，受 Sentinel 反爬保护，
 * 直链是 24h 临时签名链接。这里复刻真实浏览器的三步握手（页面 cookie →
 * vlscppe 白名单 → ov-df 挑战应答），再按 edition=3816(ARM64) 列语言 SKU、
 * 签发官方直链。实测普通 Android HttpURLConnection 即可通过握手，无需特殊 TLS 指纹。
 *
 * 下载用多线程 HTTP Range 分段（微软 CDN 单连接限速 ~500KB/s，多连接叠加提速），
 * 写 .part 临时文件，全部完成后合并校验长度，失败自动重试。
 */
object Win11IsoDownloader {
    private const val TAG = "Win11IsoDownloader"

    private const val PAGE = "https://www.microsoft.com/zh-cn/software-download/windows11arm64"
    private const val API = "https://www.microsoft.com/software-download-connector/api/"
    const val REFERER = "https://www.microsoft.com/software-download/windows11"
    private const val ORG_ID = "y6jn8c31"
    private const val INSTANCE_ID = "560dc9f3-1aa5-4a2f-b63c-9e18f8d0e175"
    private const val PROFILE = "606624d44113"
    private const val EDITION_ARM64 = "3816"
    private const val LOCALE = "zh-cn"
    private const val UA = "Mozilla/5.0 (Linux; Android 14; Arm64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/122.0.0.0 Mobile Safari/537.36"

    /** 常用语言优先展示（其余语言折叠）。name 对应 API 的 Language 字段。 */
    val FEATURED = listOf("Chinese (Simplified)", "Chinese (Traditional)", "English", "Japanese", "Korean")
    val LANG_ZH = mapOf(
        "Chinese (Simplified)" to "简体中文",
        "Chinese (Traditional)" to "繁体中文",
        "English" to "英语（美国）",
        "Japanese" to "日语",
        "Korean" to "朝鲜语",
        "German" to "德语",
        "French" to "法语",
        "Spanish" to "西班牙语",
        "Russian" to "俄语",
        "Italian" to "意大利语",
    )

    data class Sku(val id: Int, val language: String, val label: String)
    data class SignedLink(val uri: String, val fileName: String, val expires: String)

    // ---------------- 签发 ----------------
    // v1.9.107：全链路普通 HttpURLConnection（需加速器开全局海外出口）。
    // 握手/列 SKU/签发都走普通连接，去掉 Cronet 以减小体积。

    private val BASE_HEADERS = mapOf(
        "Accept-Language" to "zh-CN,zh;q=0.9,en;q=0.8",
        "Accept" to "application/json, text/plain, */*",
    )

    /** 普通 HTTP（HttpURLConnection）——握手、列 SKU 用。 */
    private fun getPlain(url: String, referer: Boolean = false): String {
        val c = (URL(url).openConnection() as HttpURLConnection)
        c.apply {
            requestMethod = "GET"
            connectTimeout = 20000
            readTimeout = 30000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", UA)
            BASE_HEADERS.forEach { (k, v) -> setRequestProperty(k, v) }
            if (referer) setRequestProperty("Referer", REFERER)
        }
        try {
            val code = c.responseCode
            val stream = if (code in 200..299) c.inputStream else (c.errorStream ?: c.inputStream)
            return stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            c.disconnect()
        }
    }

    /**
     * v1.9.107：去掉 Cronet（体积从 5.4MB 回落到 ~2.6MB）。
     * 签发走普通 HttpURLConnection——需手机加速器开全局（海外出口）才能过 Sentinel。
     */
    private fun getForSign(url: String): String = getPlain(url, referer = true)

    /** 握手/列 SKU 的通用 GET（普通连接）。 */
    private fun get(url: String, referer: Boolean = false): String = getPlain(url, referer)

    /** 三步握手，返回可用的 sessionID；失败抛异常。整个流程是纯 GET，约 1~3 秒。 */
    fun handshake(): String {
        val sid = UUID.randomUUID().toString()
        // 1) 访问页面拿 cookie
        get(PAGE)
        // 2) vlscppe 白名单
        get("https://vlscppe.microsoft.com/tags?org_id=$ORG_ID&session_id=$sid")
        // 3) ov-df 挑战应答
        val js = get("https://ov-df.microsoft.com/mdt.js?instanceId=$INSTANCE_ID&PageId=si&session_id=$sid")
        val w = Regex("[?&]w=([A-F0-9]+)").find(js)?.groupValues?.get(1)
        val rt = Regex("rticks=\"?\\+?(\\d+)").find(js)?.groupValues?.get(1)
        if (w == null || rt == null) throw RuntimeException("ov-df 挑战解析失败")
        get("https://ov-df.microsoft.com/?session_id=$sid&CustomerId=$INSTANCE_ID&PageId=si&w=$w&mdt=${System.currentTimeMillis()}&rticks=$rt")
        return sid
    }

    /** 列出 ARM64 可用的语言 SKU。 */
    fun listSkus(sid: String): List<Sku> {
        val url = "${API}getskuinformationbyproductedition?profile=$PROFILE&ProductEditionId=$EDITION_ARM64" +
                "&SKU=undefined&friendlyFileName=undefined&Locale=$LOCALE&sessionID=$sid"
        val json = get(url)
        val d = JSONObject(json)
        val errs = d.optJSONArray("Errors")
        if (errs != null && errs.length() > 0) throw RuntimeException("SKU 接口被拒: ${errs.optJSONObject(0)?.optString("Value")}")
        val arr = d.optJSONArray("Skus") ?: return emptyList()
        val out = mutableListOf<Sku>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val lang = o.optString("Language")
            if (lang.isBlank()) continue
            out.add(Sku(o.optInt("Id"), lang, LANG_ZH[lang] ?: lang))
        }
        // 常用语言排前面
        return out.sortedWith(compareBy({ idxOf(it.language) }, { it.label }))
    }

    private fun idxOf(lang: String): Int {
        val i = FEATURED.indexOf(lang)
        return if (i < 0) 100 else i
    }

    /** 签发官方直链（Sentinel 保护的接口，必须带 Referer）。 */
    fun signLink(sid: String, sku: Int): SignedLink {
        val url = "${API}GetProductDownloadLinksBySku?profile=$PROFILE&ProductEditionId=undefined" +
                "&SKU=$sku&friendlyFileName=undefined&Locale=$LOCALE&sessionID=$sid"
        val json = getForSign(url)
        val d = JSONObject(json)
        val opts = d.optJSONArray("ProductDownloadOptions")
        if (opts == null || opts.length() == 0) {
            val errs = d.optJSONArray("Errors")
            val msg = if (errs != null && errs.length() > 0) errs.optJSONObject(0)?.optString("Value") else json.take(120)
            throw RuntimeException("签发失败: $msg")
        }
        val first = opts.optJSONObject(0)!!
        val uri = first.optString("Uri")
        if (uri.isBlank()) throw RuntimeException("签发返回的直链为空")
        val fileName = uri.substringBefore("?").substringAfterLast('/')
            .ifBlank { "Win11_ARM64_${sku}.iso" }
        return SignedLink(uri, fileName, d.optString("DownloadExpirationDatetime"))
    }

    /** 一步到位：握手 + 签发。带一次重试（Sentinel 偶发拒绝时换 session）。 */
    fun signOnce(sku: Int): SignedLink {
        var last: Exception? = null
        repeat(3) { attempt ->
            try {
                val sid = handshake()
                Thread.sleep(800) // 模拟浏览器两接口之间的间隔，利于过 Sentinel
                return signLink(sid, sku)
            } catch (e: Exception) {
                last = e
                Log.w(TAG, "签发第 ${attempt + 1} 次失败: ${e.message}")
                Thread.sleep(2000)
            }
        }
        throw last ?: RuntimeException("签发失败")
    }

    // ---------------- 下载 ----------------

    /**
     * 多线程 HTTP Range 分段下载官方 ISO。
     * @param onProgress (已下载字节, 总字节)
     * @param onState 阶段文字
     * @param cancelled 取消标志，外部置 true 后各段线程会退出
     * @return 成功返回目标文件，失败返回 null
     */
    fun download(
        uri: String,
        target: File,
        threads: Int = 16,
        resumeKey: String = "",
        onProgress: (Long, Long) -> Unit,
        onState: (String) -> Unit,
        cancelled: AtomicBoolean,
    ): File? {
        target.parentFile?.mkdirs()
        // 旧版单文件 .part 作废（新版用分片 .p0/.p1...）
        runCatching { File(target.absolutePath + ".part").delete() }

        // 1) 取文件总大小（Range 探测）
        onState("正在获取镜像信息…")
        val total = probeLength(uri)
        if (total <= 0L) {
            onState("无法获取镜像大小，请检查网络后重试")
            return null
        }

        // 分片目录：以 resumeKey 区分不同 ISO，避免换源后续传错文件
        val segDir = File(target.parentFile, "_segments_${safeName(resumeKey.ifBlank { target.name })}")
        segDir.mkdirs()
        val n = threads.coerceIn(1, 32)
        val chunk = total / n
        val done = AtomicLong(0)
        val failed = AtomicBoolean(false)
        val threadsList = mutableListOf<Thread>()

        // 断点续传：统计已完成的片段字节
        val segFiles = (0 until n).map { File(segDir, "p$it") }
        segFiles.forEach { f -> if (f.exists()) done.addAndGet(f.length().coerceAtMost(chunk + 1)) }

        onState("开始下载官方镜像（${n} 线程加速）…")
        for (i in 0 until n) {
            val start = chunk * i
            val end = if (i == n - 1) total - 1 else chunk * (i + 1) - 1
            val segFile = segFiles[i]
            val t = Thread {
                var c: HttpURLConnection? = null
                try {
                    if (segFile.exists() && segFile.length() == end - start + 1L) return@Thread // 该段已完成
                    // 单段内部重试 3 次（网络抖动时不必整段重来）
                    var ok = false
                    for (attempt in 0 until 3) {
                        if (cancelled.get() || failed.get()) break
                        try {
                            val already = if (segFile.exists()) segFile.length() else 0L
                            val from = start + already
                            c = (URL(uri).openConnection() as HttpURLConnection)
                            c.requestMethod = "GET"
                            c.connectTimeout = 20000
                            c.readTimeout = 45000
                            c.setRequestProperty("User-Agent", UA)
                            c.setRequestProperty("Range", "bytes=$from-$end")
                            c.setRequestProperty("Accept-Encoding", "identity")
                            val code = c.responseCode
                            if (code !in 200..299) throw RuntimeException("段 $i HTTP $code")
                            RandomAccessFile(segFile, "rw").use { f ->
                                f.seek(already)
                                c!!.inputStream.use { ins ->
                                    val buf = ByteArray(256 * 1024)
                                    var pos = from
                                    while (!cancelled.get() && !failed.get()) {
                                        val want = (end - pos + 1).coerceAtMost(buf.size.toLong()).toInt()
                                        if (want <= 0) break
                                        val read = ins.read(buf, 0, want)
                                        if (read < 0) break
                                        f.write(buf, 0, read)
                                        pos += read
                                        done.addAndGet(read.toLong())
                                        if (pos > end) break
                                    }
                                }
                            }
                            if (segFile.length() == end - start + 1L) { ok = true; break }
                        } catch (e: Exception) {
                            if (!cancelled.get()) Log.w(TAG, "段 $i 第 ${attempt + 1} 次失败: ${e.message?.take(60)}")
                        } finally {
                            c?.disconnect()
                        }
                        if (!cancelled.get()) Thread.sleep(800L * (attempt + 1))
                    }
                    if (!ok && !cancelled.get()) failed.set(true)
                } catch (e: Exception) {
                    if (!cancelled.get()) Log.w(TAG, "段 $i 异常: ${e.message?.take(60)}")
                    failed.set(true)
                }
            }
            t.isDaemon = true
            threadsList.add(t)
            t.start()
        }

        // 进度上报线程
        val reporter = Thread {
            while (threadsList.any { it.isAlive } && !cancelled.get()) {
                onProgress(done.get().coerceAtMost(total), total)
                try { Thread.sleep(400) } catch (_: InterruptedException) { break }
            }
        }
        reporter.isDaemon = true
        reporter.start()
        try { for (t in threadsList) t.join() } catch (_: Exception) {}
        try { reporter.join(500) } catch (_: Exception) {}
        onProgress(done.get().coerceAtMost(total), total)

        if (cancelled.get()) {
            // 用户主动取消：清掉分片缓存（符合"取消即清缓存"约定）
            segFiles.forEach { runCatching { it.delete() } }
            segDir.delete()
            onState("已取消下载")
            return null
        }
        // 校验所有分片
        if (failed.get() || segFiles.any { !it.exists() || it.length() != (endOf(it.name, chunk, total, n) - startOf(it.name, chunk) + 1L) }) {
            // 保留已完成分片供下次续传，仅提示重试
            onState("部分分片未完成，重新选择可续传")
            return null
        }
        // 合并分片到目标文件
        onState("正在合并镜像文件…")
        if (target.exists()) target.delete()
        try {
            FileOutputStream(target).use { out ->
                segFiles.forEach { f -> f.inputStream().use { ins -> ins.copyTo(out) } }
            }
        } catch (e: Exception) {
            Log.w(TAG, "合并失败: ${e.message}")
            onState("合并失败，请重试")
            return null
        }
        if (target.length() != total) {
            target.delete()
            onState("下载不完整，请重试")
            return null
        }
        segFiles.forEach { runCatching { it.delete() } }
        segDir.delete()
        return target
    }

    private fun startOf(name: String, chunk: Long): Long = name.removePrefix("p").toIntOrNull()?.let { chunk * it } ?: 0L
    private fun endOf(name: String, chunk: Long, total: Long, n: Int): Long {
        val i = name.removePrefix("p").toIntOrNull() ?: 0
        return if (i == n - 1) total - 1 else chunk * (i + 1) - 1
    }
    private fun safeName(s: String): String = s.replace(Regex("[^A-Za-z0-9._-]"), "_").take(80)

    private fun probeLength(uri: String): Long {
        var c: HttpURLConnection? = null
        return try {
            c = (URL(uri).openConnection() as HttpURLConnection)
            c.requestMethod = "GET"
            c.connectTimeout = 20000
            c.readTimeout = 20000
            c.setRequestProperty("User-Agent", UA)
            c.setRequestProperty("Range", "bytes=0-0")
            val code = c.responseCode
            val cr = c.getHeaderField("Content-Range")
            if (code == 206 && cr != null && cr.contains("/")) {
                cr.substringAfterLast('/').toLongOrNull() ?: -1L
            } else {
                c.contentLengthLong
            }
        } catch (e: Exception) {
            Log.w(TAG, "probeLength: ${e.message}")
            -1L
        } finally {
            c?.disconnect()
        }
    }

    /** 用户可见的 ISO 保存目录（文件管理器里看到的路径）。 */
    const val PUBLIC_ISO_DIR = "/storage/emulated/0/GunyahLauncher/disks/ISO"
    private const val REAL_ISO_DIR = "/data/media/0/GunyahLauncher/disks/ISO"

    /**
     * 把下载好的 ISO 从 app 私有临时目录搬运到公共目录（root）。
     * /storage/emulated/0 是 FUSE 挂载，app 进程直接写会 EPERM；必须走 root 写
     * 真实路径 /data/media/0，再 chown media_rw 让 FUSE 视图可写。同分区 mv 是瞬时 rename。
     * @return 用户可见的完整路径（写进配置/UI 展示用）。
     */
    fun publishIso(tmp: File, fileName: String): String {
        val realDir = REAL_ISO_DIR
        val realPath = "$realDir/$fileName"
        val visiblePath = "$PUBLIC_ISO_DIR/$fileName"
        val r = RootShell.exec(buildString {
            append("mkdir -p '${RootShell.shEscape(realDir)}'\n")
            // 整条链路都要归 media_rw，否则 FUSE 视图下这个目录只读
            append("chown media_rw:media_rw '/data/media/0/GunyahLauncher' " +
                    "'/data/media/0/GunyahLauncher/disks' '${RootShell.shEscape(realDir)}' 2>/dev/null\n")
            append("chmod 0775 '/data/media/0/GunyahLauncher' " +
                    "'/data/media/0/GunyahLauncher/disks' '${RootShell.shEscape(realDir)}' 2>/dev/null\n")
            append("rm -f '${RootShell.shEscape(realPath)}'\n")
            append("mv '${RootShell.shEscape(tmp.absolutePath)}' '${RootShell.shEscape(realPath)}'\n")
            append("chown media_rw:media_rw '${RootShell.shEscape(realPath)}' 2>/dev/null\n")
            append("chmod 0666 '${RootShell.shEscape(realPath)}' 2>/dev/null\n")
        }, timeoutMs = 600000)
        if (!r.success) throw RuntimeException("搬运到公共目录失败: ${r.stderr.take(100)}")
        return visiblePath
    }

    /** 格式化字节数为可读大小。 */
    fun humanSize(bytes: Long): String = when {
        bytes >= 1024L * 1024 * 1024 -> String.format("%.2f GB", bytes / (1024.0 * 1024 * 1024))
        bytes >= 1024L * 1024 -> String.format("%.0f MB", bytes / (1024.0 * 1024))
        else -> "${bytes / 1024} KB"
    }
}
