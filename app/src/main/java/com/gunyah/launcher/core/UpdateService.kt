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
 * 应用自更新前台服务（v1.9.111）。
 *
 * 下载 APK → 校验 → ROOT 静默安装，全程在前台服务里跑：
 *  - 切后台/锁屏不被系统回收；
 *  - 灵动岛（Android 16 实时更新）显示下载进度；
 *  - 广播状态给 [MainActivity]，弹框同步进度与结果；
 *  - 下载完成后自动 pm install -r 覆盖安装，无需用户确认。
 */
class UpdateService : Service() {

    companion object {
        const val TAG = "UpdateService"
        const val ACTION_START = "com.gunyah.launcher.update.START"
        const val ACTION_CANCEL = "com.gunyah.launcher.update.CANCEL"
        const val ACTION_STATE = "com.gunyah.launcher.update.STATE"
        const val EXTRA_TAG = "tag"
        const val EXTRA_VERSION = "version"
        const val EXTRA_URL = "url"
        const val EXTRA_SIZE = "size"
        const val CHANNEL_ID = "app_update"
        const val NOTIF_ID = 20240602

        @Volatile var running = false
        @Volatile var phase = ""
        @Volatile var phaseMsg = ""
        @Volatile var percent = 0
        @Volatile var version = ""
        @Volatile var error = ""
        val cancelled = AtomicBoolean(false)

        fun start(ctx: Context, info: AppUpdater.UpdateInfo) {
            val i = Intent(ctx, UpdateService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_TAG, info.tag)
                putExtra(EXTRA_VERSION, info.versionName)
                putExtra(EXTRA_URL, info.url)
                putExtra(EXTRA_SIZE, info.size)
            }
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }

        fun cancel(ctx: Context) {
            ctx.startService(Intent(ctx, UpdateService::class.java).apply { action = ACTION_CANCEL })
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
                phase = "cancelled"; phaseMsg = "正在取消…"
                broadcast(); updateNotification()
            }
            ACTION_START -> {
                if (running) return START_NOT_STICKY
                val url = intent.getStringExtra(EXTRA_URL) ?: return START_NOT_STICKY
                val tag = intent.getStringExtra(EXTRA_TAG) ?: "update"
                version = intent.getStringExtra(EXTRA_VERSION) ?: tag
                val size = intent.getLongExtra(EXTRA_SIZE, 0L)
                cancelled.set(false)
                phase = "downloading"; phaseMsg = "正在下载更新包…"
                percent = 0; error = ""
                running = true
                acquireWakeLock()
                startForegroundCompat()
                Thread {
                    doUpdate(tag, url, size)
                }.apply { isDaemon = false; name = "app-update" }.start()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        runCatching { wakeLock?.release() }
        wakeLock = null
        super.onDestroy()
    }

    private fun doUpdate(tag: String, url: String, size: Long) {
        try {
            broadcast(); updateNotification()
            val info = AppUpdater.UpdateInfo(
                tag = tag,
                versionName = version,
                body = "",
                url = url,
                size = size,
            )
            val target = File(cacheDir, "update_${tag.replace(Regex("[^A-Za-z0-9._-]"), "_")}.apk")

            val apk = AppUpdater.download(
                info = info,
                target = target,
                cancelled = cancelled,
                onProgress = { done, total ->
                    percent = if (total > 0) (done * 100 / total).toInt().coerceIn(0, 100) else 0
                    broadcast(); updateNotification()
                },
                onState = { s -> phaseMsg = s; broadcast(); updateNotification() },
            )

            if (cancelled.get()) { finishCancelled(); return }
            if (apk == null) {
                phase = "failed"; error = "下载或校验失败，请重试"
                phaseMsg = error
                broadcast(); updateNotification()
                finishCommon(); return
            }

            phase = "installing"; phaseMsg = "正在安装更新…"; percent = 100
            broadcast(); updateNotification()
            Log.i(TAG, "开始静默安装: ${apk.absolutePath} (${apk.length()} bytes)")
            val r = AppUpdater.install(apk)
            if (cancelled.get()) { finishCancelled(); return }

            if (AppUpdater.installSucceeded(r)) {
                phase = "done"; phaseMsg = "安装完成，正在重启应用…"; error = ""
                broadcast(); updateNotification()
                Log.i(TAG, "更新安装成功: $version")
            } else {
                phase = "failed"
                error = r.stderr.take(160).ifBlank { r.stdout.take(160) }.ifBlank { "静默安装失败" }
                phaseMsg = "安装失败：$error"
                broadcast(); updateNotification()
                Log.w(TAG, "更新安装失败: $error")
            }
            // 安装成功会杀掉本进程，finishCommon 可能来不及；这里仍尝试收尾
            finishCommon()
        } catch (e: Exception) {
            Log.w(TAG, "更新异常: ${e.message}", e)
            if (cancelled.get()) { finishCancelled(); return }
            phase = "failed"; error = e.message?.take(120) ?: "未知错误"
            phaseMsg = "失败：$error"
            broadcast(); updateNotification()
            finishCommon()
        }
    }

    private fun finishCancelled() {
        runCatching { cacheDir.listFiles { f -> f.name.startsWith("update_") && f.name.endsWith(".apk") }
            ?.forEach { it.delete() } }
        phase = "cancelled"; phaseMsg = "已取消更新"
        broadcast(); updateNotification()
        finishCommon()
    }

    private fun finishCommon() {
        running = false
        try { stopForeground(Service.STOP_FOREGROUND_REMOVE) } catch (_: Exception) {}
        stopSelf()
    }

    private fun acquireWakeLock() {
        val pm = getSystemService(PowerManager::class.java) ?: return
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "gunyah:app_update")
            .apply { setReferenceCounted(false); acquire(10 * 60 * 1000L) }
    }

    // ---------------- 通知 ----------------

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < 26) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val ch = NotificationChannel(CHANNEL_ID, "应用更新", NotificationManager.IMPORTANCE_HIGH).apply {
            description = "GunyahVM 应用更新下载与安装进度"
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
            Intent(this, UpdateService::class.java).apply { action = ACTION_CANCEL },
            piFlag(),
        )
        val title = "更新 GunyahVM $version"
        val text = when (phase) {
            "installing" -> "正在安装更新…"
            "done" -> "安装完成，正在重启…"
            "cancelled" -> "已取消更新"
            "failed" -> "更新失败：$error"
            else -> "$percent% · 下载更新包"
        }
        val b = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(phase in setOf("downloading", "installing"))
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setContentIntent(open)
            .setWhen(System.currentTimeMillis())

        if (phase in setOf("downloading", "installing")) {
            b.addAction(R.drawable.ic_stat_download, "取消", cancel)
        }

        if (Build.VERSION.SDK_INT >= 36) {
            try {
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

    private fun broadcast() {
        val i = Intent(ACTION_STATE).setPackage(packageName).apply {
            putExtra("phase", phase)
            putExtra("phaseMsg", phaseMsg)
            putExtra("percent", percent)
            putExtra("version", version)
            putExtra("error", error)
        }
        sendBroadcast(i)
    }
}
