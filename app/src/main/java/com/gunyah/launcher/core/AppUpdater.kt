package com.gunyah.launcher.core

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.gunyah.launcher.BuildConfig
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipFile

/**
 * 应用自更新核心（v1.9.111）。
 *
 * 参考 DSU-Sideloader 的方案：启动时从 GitHub Release 检测新版本，有更新才提示，
 * 下载 APK 后借 ROOT 静默安装（pm install -r），无需跳转应用商店或系统安装器。
 *
 * 设计要点：
 *  - 检测：GitHub API 多端点竞速（直连 + 国内代理兜底），谁先返回合法 Release 用谁；
 *  - 版本比较：解析 tag（v1.9.111）与本地 BuildConfig.VERSION_NAME 逐段比较；
 *  - 下载：单文件断点续传（APK 仅 ~2.7MB，无需分片），多线路兜底；
 *  - 校验：asset.size 大小 + ZIP 完整性（classes.dex / AndroidManifest.xml）双校验；
 *  - 安装：ROOT pm install -r 覆盖安装（签名须与旧版一致）。
 */
object AppUpdater {
    private const val TAG = "AppUpdater"
    private const val OWNER_REPO = "hetianming/crosvm-gunyah-tm"
    private const val UA = "GunyahVM-Updater/1.0 (Linux; Android)"

    private const val SP = "gunyah_update"
    private const val K_SKIPPED = "skipped_tag"     // 用户点「跳过此版本」记下的 tag
    private const val K_LAST_CHECK = "last_check_ms"

    const val STATE_NO_UPDATE = 0
    const val STATE_AVAILABLE = 1
    const val STATE_FAILED = 2

    data class UpdateInfo(
        val tag: String,          // v1.9.111
        val versionName: String,  // 1.9.111
        val body: String,         // 更新日志（Markdown）
        val url: String,          // APK 直链
        val size: Long,           // 字节数
    )

    data class CheckResult(
        val state: Int,
        val info: UpdateInfo? = null,
        val message: String = "",
    )

    // ---------------- 版本检测 ----------------

    /** 后台线程检测，结果在主线程回调。 */
    fun check(context: Context, cb: (CheckResult) -> Unit) {
        Thread {
            val result = doCheck(context)
            Handler(Looper.getMainLooper()).post { cb(result) }
        }.apply { isDaemon = true; name = "update-check" }.start()
    }

    private fun doCheck(context: Context): CheckResult {
        val raw = httpGetFirst(apiUrls())
        if (raw.isNullOrBlank()) {
            return CheckResult(
                STATE_FAILED,
                message = "未能获取更新信息（无 Release 或网络异常），请稍后重试。"
            )
        }
        val info = try {
            parseRelease(raw)
        } catch (e: Exception) {
            Log.w(TAG, "解析 Release 失败: ${e.message}")
            null
        } ?: return CheckResult(
            STATE_FAILED,
            message = "未能获取更新信息（无 Release 或网络异常），请稍后重试。"
        )

        val sp = context.getSharedPreferences(SP, Context.MODE_PRIVATE)
        sp.edit().putLong(K_LAST_CHECK, System.currentTimeMillis()).apply()

        val local = versionValue(BuildConfig.VERSION_NAME)
        val remote = versionValue(info.versionName)
        if (remote <= local) return CheckResult(STATE_NO_UPDATE)

        // 用户已跳过的版本不再反复弹；出现更新的版本才会再次提示
        if (sp.getString(K_SKIPPED, "") == info.tag) return CheckResult(STATE_NO_UPDATE)

        return CheckResult(STATE_AVAILABLE, info)
    }

    fun skipThisVersion(context: Context, tag: String) {
        context.getSharedPreferences(SP, Context.MODE_PRIVATE)
            .edit().putString(K_SKIPPED, tag).apply()
    }

    /** 手动「检查更新」时清除跳过标记，确保能重新提示当前版本。 */
    fun clearSkip(context: Context) {
        context.getSharedPreferences(SP, Context.MODE_PRIVATE)
            .edit().remove(K_SKIPPED).apply()
    }

    // ---------------- 下载 + 校验 ----------------

    /**
     * 下载 APK（单文件断点续传，多线路兜底）。返回校验通过的 File，失败返回 null。
     * [onProgress] 回调 (已完成字节, 总字节)；[onState] 回调中文状态描述。
     */
    fun download(
        info: UpdateInfo,
        target: File,
        cancelled: AtomicBoolean,
        onProgress: (Long, Long) -> Unit,
        onState: (String) -> Unit,
    ): File? {
        target.parentFile?.mkdirs()
        val total = if (info.size > 0) info.size else probeLength(info.url)
        if (total <= 0L) {
            onState("无法获取更新包大小，请检查网络后重试")
            return null
        }

        // 已有完整文件且校验通过 → 直接复用（断点/秒传）
        if (target.exists() && target.length() == total && verify(target, total)) {
            onProgress(total, total)
            return target
        }

        var from = if (target.exists()) target.length() else 0L
        if (from >= total) { runCatching { target.delete() }; from = 0L }

        val urls = candidateUrls(info.url)
        var lastErr = ""
        onState("正在下载更新包…")
        for (base in urls) {
            if (cancelled.get()) return null
            var conn: HttpURLConnection? = null
            try {
                conn = URL(base).openConnection() as HttpURLConnection
                conn.requestMethod = "GET"
                conn.connectTimeout = 15000
                conn.readTimeout = 30000
                conn.setRequestProperty("User-Agent", UA)
                conn.setRequestProperty("Accept-Encoding", "identity")
                if (from > 0L) conn.setRequestProperty("Range", "bytes=$from-")
                val code = conn.responseCode
                if (code !in 200..299) {
                    lastErr = "HTTP $code"
                    continue
                }
                // 服务器忽略 Range 返回 200 时须从头覆盖，避免文件损坏
                val start = if (code == 206) from else 0L
                val raf = RandomAccessFile(target, "rw")
                raf.use { f ->
                    f.seek(start)
                    conn!!.inputStream.use { ins ->
                        val buf = ByteArray(128 * 1024)
                        var done = start
                        while (!cancelled.get()) {
                            val r = ins.read(buf)
                            if (r < 0) break
                            f.write(buf, 0, r)
                            done += r
                            onProgress(done, total)
                        }
                    }
                }
                if (cancelled.get()) return null
                if (verify(target, total)) {
                    onProgress(total, total)
                    return target
                }
                lastErr = "更新包校验失败"
                runCatching { target.delete() }
                from = 0L
            } catch (e: Exception) {
                lastErr = e.message?.take(100) ?: "网络错误"
                runCatching { conn?.disconnect() }
            }
        }
        onState("下载失败：${lastErr.ifBlank { "未知错误" }}")
        return null
    }

    /** 大小 + ZIP 完整性双校验，防止半包/损坏包装上后变砖。 */
    private fun verify(file: File, expected: Long): Boolean {
        if (!file.exists() || file.length() != expected) return false
        return try {
            ZipFile(file).use { z ->
                z.getEntry("AndroidManifest.xml") != null && z.getEntry("classes.dex") != null
            }
        } catch (_: Exception) {
            false
        }
    }

    /** ROOT 静默覆盖安装。调用方需确保签名与旧版一致。 */
    fun install(apk: File): ShellResult {
        val p = RootShell.shEscape(apk.absolutePath)
        RootShell.exec("chmod 0644 '$p'", timeoutMs = 10_000)
        return RootShell.exec("pm install -r '$p'", timeoutMs = 180_000)
    }

    fun installSucceeded(r: ShellResult): Boolean =
        r.success && (r.stdout.contains("Success", ignoreCase = true) || r.stdout.contains("Successfully"))

    // ---------------- 工具 ----------------

    private fun apiUrls(): List<String> {
        val path = "repos/$OWNER_REPO/releases/latest"
        return listOf(
            "https://api.github.com/$path",
            "https://gh-proxy.com/https://api.github.com/$path",
            "https://ghfast.top/https://api.github.com/$path",
            "https://ghproxy.net/https://api.github.com/$path",
        )
    }

    private fun candidateUrls(raw: String): List<String> = listOf(
        raw,
        "https://gh-proxy.com/$raw",
        "https://ghfast.top/$raw",
        "https://ghproxy.net/$raw",
    ).distinct()

    private fun httpGetFirst(urls: List<String>): String? {
        for (u in urls) {
            try {
                val s = httpGet(u, 12_000)
                if (!s.isNullOrBlank() && s.contains("tag_name")) return s
            } catch (_: Exception) {
            }
        }
        return null
    }

    private fun httpGet(url: String, timeoutMs: Int): String? {
        var conn: HttpURLConnection? = null
        try {
            conn = URL(url).openConnection() as HttpURLConnection
            conn.requestMethod = "GET"
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.setRequestProperty("User-Agent", UA)
            conn.setRequestProperty("Accept", "application/vnd.github+json")
            val code = conn.responseCode
            if (code !in 200..299) return null
            return conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (_: Exception) {
            return null
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    private fun probeLength(url: String): Long {
        for (u in candidateUrls(url)) {
            var conn: HttpURLConnection? = null
            try {
                conn = URL(u).openConnection() as HttpURLConnection
                conn.requestMethod = "HEAD"
                conn.connectTimeout = 10_000
                conn.readTimeout = 10_000
                conn.setRequestProperty("User-Agent", UA)
                val len = conn.getHeaderFieldLong("Content-Length", -1L)
                conn.disconnect()
                if (len > 0L) return len
            } catch (_: Exception) {
                runCatching { conn?.disconnect() }
            }
        }
        return -1L
    }

    private fun parseRelease(json: String): UpdateInfo? {
        val o = JSONObject(json)
        val tag = o.optString("tag_name", "")
        if (tag.isBlank()) return null
        var url = ""
        var size = 0L
        val assets = o.optJSONArray("assets")
        if (assets != null) {
            for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                if (a.optString("name", "").endsWith(".apk", ignoreCase = true)) {
                    url = a.optString("browser_download_url", "")
                    size = a.optLong("size", 0L)
                    break
                }
            }
        }
        if (url.isBlank()) return null
        val version = tag.removePrefix("v").removePrefix("V")
        return UpdateInfo(
            tag = tag,
            versionName = version,
            body = o.optString("body", ""),
            url = url,
            size = size,
        )
    }

    /** 把 "1.9.111" 逐级放大成可比较整数：1*1e10 + 9*1e5 + 111。 */
    private fun versionValue(s: String): Long {
        val nums = Regex("\\d+").findAll(s).map { it.value.toLongOrNull() ?: 0L }.toList()
        var v = 0L
        for (i in 0..2) {
            v = v * 100_000L + nums.getOrElse(i) { 0L }.coerceIn(0, 99_999L)
        }
        return v
    }
}
