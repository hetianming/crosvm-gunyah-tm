package com.gunyah.launcher.core

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import com.gunyah.launcher.MainActivity
import com.gunyah.launcher.R
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 官方 Win11 ARM ISO 的后台下载服务（v1.9.100）。
 *
 * 之前下载跑在 Activity 的一个 Thread 里：对话框一关、Activity 一回收，下载就被 interrupt，
 * 且进度只能在对话框里看。这里改为前台服务：
 *  - Activity 被关掉/切后台，下载照样继续（Android 前台服务不会被系统回收）；
 *  - 用 Android 16 的「实时更新 / 灵动岛」通知在状态栏摄像头区域显示百分比进度
 *    （ProgressStyle + requestPromotedOngoing + shortCriticalText，低版本降级为普通进度通知）；
 *  - 收到 CANCEL 时置取消标志、清掉所有 dl_ 临时文件（含 .part），再广播让对话框回到版本列表。
 */
class IsoDownloadService : Service() {

    companion object {
        const val TAG = "IsoDownloadService"
        const val ACTION_START = "com.gunyah.launcher.iso.START"
        const val ACTION_CANCEL = "com.gunyah.launcher.iso.CANCEL"
        const val ACTION_STATE = "com.gunyah.launcher.iso.STATE"
        const val EXTRA_SKU = "sku"
        const val EXTRA_LABEL = "label"
        const val CHANNEL_ID = "iso_download"
        const val NOTIF_ID = 20240601

        // 进程内单例状态：Activity 打开对话框时据此恢复进度 UI
        @Volatile var running = false
        @Volatile var phase = ""          // signing / downloading / publishing / done / cancelled / failed / idle
        @Volatile var phaseMsg = ""
        @Volatile var percent = 0
        @Volatile var doneBytes = 0L
        @Volatile var totalBytes = 0L
        @Volatile var speedBps = 0f
        @Volatile var etaSec = -1L
        @Volatile var label = ""
        @Volatile var resultPath = ""
        @Volatile var error = ""
        val cancelled = AtomicBoolean(false)

        fun start(ctx: Context, sku: Int, label: String) {
            val i = Intent(ctx, IsoDownloadService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_SKU, sku)
                putExtra(EXTRA_LABEL, label)
            }
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }

        fun cancel(ctx: Context) {
            ctx.startService(Intent(ctx, IsoDownloadService::class.java).apply { action = ACTION_CANCEL })
        }
    }

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                cancelled.set(true)
                cleanTempFiles()
                phase = "cancelled"; phaseMsg = "正在取消并清除临时文件…"
                broadcast(); updateNotification()
            }
            ACTION_START -> {
                if (running) return START_NOT_STICKY   // 已在下载，忽略重复启动
                val sku = intent.getIntExtra(EXTRA_SKU, -1)
                val lbl = intent.getStringExtra(EXTRA_LABEL) ?: "Win11 ARM"
                if (sku < 0) return START_NOT_STICKY
                cancelled.set(false)
                phase = "signing"; phaseMsg = "正在连接微软服务器签发官方直链…"
                percent = 0; doneBytes = 0; totalBytes = 0; speedBps = 0f; etaSec = -1L
                label = lbl; resultPath = ""; error = ""
                running = true
                acquireWakeLock()
                startForegroundCompat()
                Thread { doDownload(sku) }.apply { isDaemon = false; name = "iso-download" }.start()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        runCatching { wakeLock?.release() }
        wakeLock = null
        super.onDestroy()
    }

    // ---------------- 下载主流程 ----------------

    private fun doDownload(sku: Int) {
        try {
            broadcast(); updateNotification()
            if (cancelled.get()) { finishCancelled(); return }

            val link = Win11IsoDownloader.signOnce(sku)
            if (cancelled.get()) { finishCancelled(); return }

            // 先下到 app 私有目录（真实 ext4，快），完成后 root 搬到公共目录
            val tmp = File(GunyahManager.imagesDir(this), "dl_" + link.fileName)
            runCatching { tmp.delete(); File(tmp.absolutePath + ".part").delete() }

            phase = "downloading"; phaseMsg = "开始下载（16 线程加速）…"
            broadcast(); updateNotification()

            var lastT = System.currentTimeMillis(); var lastB = 0L
            val file = Win11IsoDownloader.download(
                uri = link.uri,
                target = tmp,
                threads = 16,
                resumeKey = link.fileName,
                onProgress = { done, total ->
                    doneBytes = done; totalBytes = total
                    val now = System.currentTimeMillis()
                    if (now - lastT >= 600L) {
                        speedBps = (done - lastB) * 1000f / (now - lastT).coerceAtLeast(1L)
                        lastT = now; lastB = done
                        etaSec = if (speedBps > 1000f) ((total - done) / speedBps).toLong() else -1L
                    }
                    percent = if (total > 0) (done * 100 / total).toInt().coerceIn(0, 100) else 0
                    broadcast(); updateNotification()
                },
                onState = { s -> phaseMsg = s; broadcast(); updateNotification() },
                cancelled = cancelled,
            )

            if (cancelled.get()) { finishCancelled(); return }
            if (file == null || file.length() <= 0) {
                cleanTempFiles()
                phase = "failed"; error = "下载不完整或中断"; phaseMsg = "下载失败，请重试"
                broadcast(); updateNotification()
                finishCommon(); return
            }

            phase = "publishing"; phaseMsg = "正在保存到公共目录…"
            broadcast(); updateNotification()
            val visible = Win11IsoDownloader.publishIso(file, link.fileName)
            getSharedPreferences("gunyah_vm", Context.MODE_PRIVATE)
                .edit().putString("win11_iso", visible).apply()

            resultPath = visible
            phase = "done"; percent = 100; error = ""
            phaseMsg = "下载完成，已自动设为 Win11 安装光盘"
            broadcast(); updateNotification()
            Log.i(TAG, "ISO 下载完成: $visible")
        } catch (e: Exception) {
            Log.w(TAG, "下载异常: ${e.message}", e)
            if (cancelled.get()) {
                finishCancelled(); return
            }
            cleanTempFiles()
            phase = "failed"; error = e.message?.take(120) ?: "未知错误"
            phaseMsg = "失败：$error"
            broadcast(); updateNotification()
        } finally {
            finishCommon()
        }
    }

    private fun finishCancelled() {
        cleanTempFiles()
        phase = "cancelled"; phaseMsg = "已取消并清除下载缓存"
        broadcast(); updateNotification()
        finishCommon()
    }

    private fun finishCommon() {
        running = false
        try { stopForeground(Service.STOP_FOREGROUND_REMOVE) } catch (_: Exception) {}
        stopSelf()
    }

    /** 清掉 imagesDir 下所有 dl_ 开头的临时文件（.part 与半成品），确保取消后不留缓存。 */
    private fun cleanTempFiles() {
        runCatching {
            GunyahManager.imagesDir(this).listFiles { f -> f.name.startsWith("dl_") }
                ?.forEach { runCatching { it.delete() } }
        }
    }

    private fun acquireWakeLock() {
        val pm = getSystemService(PowerManager::class.java) ?: return
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "gunyah:iso_download")
            .apply { setReferenceCounted(false); acquire(60 * 60 * 1000L) }
    }

    // ---------------- 通知 ----------------

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < 26) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val ch = NotificationChannel(CHANNEL_ID, "镜像下载", NotificationManager.IMPORTANCE_HIGH).apply {
            description = "官方 Win11 ARM 镜像下载进度（灵动岛实时更新）"
        }
        nm.createNotificationChannel(ch)
    }

    private fun piFlag(): Int =
        if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        else PendingIntent.FLAG_UPDATE_CURRENT

    private fun startForegroundCompat() {
        val n = buildNotification()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, n)
        }
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).apply { flags = Intent.FLAG_ACTIVITY_SINGLE_TOP },
            piFlag(),
        )
        val cancel = PendingIntent.getService(
            this, 1,
            Intent(this, IsoDownloadService::class.java).apply { action = ACTION_CANCEL },
            piFlag(),
        )
        val title = "下载 Win11 ARM 镜像"
        val text = when (phase) {
            "signing" -> "正在签发官方直链…"
            "publishing" -> "正在保存到公共目录…"
            "done" -> "下载完成 · 已设为安装光盘"
            "cancelled" -> "已取消并清除下载缓存"
            "failed" -> "下载失败：$error"
            else -> "$percent% · $label"
        }
        val b = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle(title)
            .setContentText(text)
            .setSubText(label)
            .setOngoing(phase in setOf("signing", "downloading", "publishing"))
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setContentIntent(open)
            .setWhen(System.currentTimeMillis())

        if (phase in setOf("signing", "downloading", "publishing")) {
            b.addAction(R.drawable.ic_stat_download, "取消", cancel)
        }

        if (Build.VERSION.SDK_INT >= 36) {
            try {
                // Android 16：ProgressStyle + 灵动岛 chip 短文本 + 请求晋升为实时更新
                val style = Notification.ProgressStyle()
                    .setProgress(percent.coerceIn(0, 100))
                    .setStyledByProgress(true)
                b.setStyle(style)
                b.setShortCriticalText("$percent%")
            } catch (t: Throwable) {
                Log.w(TAG, "ProgressStyle 不可用: ${t.message}")
                b.setProgress(100, percent, false)
            }
            b.addExtras(Bundle().apply {
                putBoolean("android.requestPromotedOngoing", true)
                putCharSequence("android.shortCriticalText", "$percent%")
            })
        } else {
            b.setProgress(100, percent, false)
        }
        return b.build()
    }

    private fun updateNotification() {
        try {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            nm.notify(NOTIF_ID, buildNotification())
        } catch (e: Exception) {
            Log.w(TAG, "更新通知失败: ${e.message}")
        }
    }

    // ---------------- 与 Activity 通信 ----------------

    private fun broadcast() {
        val p = if (cancelled.get() && phase !in setOf("cancelled", "failed")) "cancelled" else phase
        val i = Intent(ACTION_STATE).setPackage(packageName).apply {
            putExtra("phase", p)
            putExtra("label", label)
            putExtra("phaseMsg", phaseMsg)
            putExtra("percent", percent)
            putExtra("done", doneBytes)
            putExtra("total", totalBytes)
            putExtra("speed", speedBps)
            putExtra("eta", etaSec)
            putExtra("path", resultPath)
            putExtra("error", error)
        }
        sendBroadcast(i)
    }
}
