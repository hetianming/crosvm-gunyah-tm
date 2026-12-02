package com.gunyah.launcher.core

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager

/**
 * v1.9.116：设备实时读数——电池温度 + CPU/GPU 占用百分比。
 * 电池温度走系统 BatteryManager（无需 ROOT）；CPU/GPU 占用走 ROOT 一次 su 批量读取。
 * 全部读取在调用方后台线程，返回纯数据，不碰 UI。
 */
object DeviceTelemetry {

    data class Info(
        val cpuUsage: Int = -1,     // CPU 占用百分比（-1 未知）
        val gpuUsage: Int = -1,     // GPU 占用百分比（-1 未知）
        val batteryTempC: Int = -1, // 电池温度 摄氏度
    ) {
        /** 右上角滚动显示：电池 38°C · CPU 31% · GPU 45% */
        fun compact(): String {
            val tmp = if (batteryTempC >= 0) "${batteryTempC}°C" else "—"
            val cpu = if (cpuUsage >= 0) "$cpuUsage%" else "—"
            val gpu = if (gpuUsage >= 0) "$gpuUsage%" else "—"
            return "电池 $tmp · CPU $cpu · GPU $gpu"
        }
    }

    /** 在后台线程调用，返回实时读数；读取失败用「—」占位，不抛异常。 */
    fun read(context: Context): Info {
        // 1) 电池温度：系统广播（sticky），无需 ROOT
        var battTempC = -1
        runCatching {
            val battery: Intent? = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            if (battery != null) {
                val t = battery.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1)
                if (t > 0) battTempC = t / 10
            }
        }

        // 2) CPU / GPU 占用：ROOT 一次批量读取
        var cpu = -1
        var gpu = -1
        runCatching {
            val d = "\$"
            val script = """
                # CPU 占用：/proc/stat 两次快照（0.2s 间隔）
                read _ u1 n1 s1 i1 _ < /proc/stat
                sleep 0.2
                read _ u2 n2 s2 i2 _ < /proc/stat
                d1=${d}((u1+n1+s1)); d2=${d}((u2+n2+s2)); di=${d}((i2-i1))
                dt=${d}((d2-d1+di))
                if [ "${d}dt" -gt 0 ]; then echo "CPU_USE=${d}(( (d2-d1) * 100 / dt ))"; fi
                # GPU 占用：多路径探测（高通 Adreno / Mali / 通用 devfreq / MTK），取最大值
                gpumax=0
                for f in \
                  /sys/class/kgsl/kgsl-3d0/gpu_busy_percentage \
                  /sys/kernel/gpu/gpu_busy \
                  /sys/class/devfreq/*gpu*/utilization \
                  /sys/class/misc/mali0/device/utilization \
                  /sys/devices/platform/ged/gpu_utilization \
                  /sys/kernel/ged/hal/gpu_utilization; do
                  for g in ${d}f; do
                    [ -r "${d}g" ] || continue
                    v=${d}(cat "${d}g" 2>/dev/null)
                    case "${d}v" in ''|*[!0-9]*) continue;; esac
                    [ "${d}v" -gt 100 ] && v=100
                    [ "${d}v" -gt "${d}gpumax" ] 2>/dev/null && gpumax=${d}v
                  done
                done
                echo "GPU_USE=${d}gpumax"
            """.trimIndent()
            val out = RootShell.exec(script, timeoutMs = 12000).stdout
            fun grab(key: String): String? =
                Regex("(?m)^$key=(.*)$").find(out)?.groupValues?.get(1)?.trim()
            grab("CPU_USE")?.toIntOrNull()?.let { if (it in 0..100) cpu = it }
            grab("GPU_USE")?.toIntOrNull()?.let { if (it in 0..100) gpu = it }
        }

        return Info(cpu, gpu, battTempC)
    }
}
