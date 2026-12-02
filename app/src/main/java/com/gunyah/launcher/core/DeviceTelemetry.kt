package com.gunyah.launcher.core

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager

/**
 * v1.9.114：设备实时读数——CPU 频率/占用、电池电量、温度。
 * 电量/电池温度走系统 BatteryManager（无需 ROOT，省电且实时）；
 * CPU 频率与 SoC 温度走 sysfs（ROOT 一次 su 批量读取）。
 * 全部读取放在调用方后台线程，返回纯数据，不碰 UI。
 */
object DeviceTelemetry {

    data class Info(
        val cpuMaxGHz: String = "—",   // 最大核当前频率，如 3.2GHz
        val cpuUsage: Int = -1,        // CPU 占用百分比（-1 表示未知）
        val batteryPct: Int = -1,      // 电量百分比
        val charging: Boolean = false, // 是否充电中
        val batteryTempC: Int = -1,    // 电池温度 摄氏度（BatteryManager，用户关注项）
        val socTempC: Int = -1,        // SoC/CPU 峰值温度 摄氏度（仅回退/高温判断用）
    ) {
        /** 右上角滚动显示：CPU 3.2GHz/35% · 电池 78% · 38°C */
        fun compact(): String {
            val cpu = if (cpuUsage >= 0) "$cpuMaxGHz/$cpuUsage%" else cpuMaxGHz
            val bat = if (batteryPct >= 0) "${batteryPct}%" + (if (charging) "+" else "") else "—"
            val tmp = if (batteryTempC >= 0) batteryTempC else socTempC
            val tmpStr = if (tmp >= 0) "${tmp}°C" else "—"
            return "CPU $cpu · 电池 $bat · $tmpStr"
        }

        /** 高温判断：电池与 SoC 取较高者 */
        fun maxTempC(): Int = maxOf(batteryTempC, socTempC)
    }

    /** 在后台线程调用，返回实时读数；任何读取失败都用「—」占位，不抛异常。 */
    fun read(context: Context): Info {
        // 1) 电池：系统广播（sticky），一次拿到电量/充电状态/温度
        var pct = -1
        var charging = false
        var battTempC = -1
        runCatching {
            val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
            val battery: Intent? = context.registerReceiver(null, filter)
            if (battery != null) {
                val level = battery.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                val scale = battery.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
                if (level >= 0 && scale > 0) pct = level * 100 / scale
                val plugged = battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
                charging = plugged != 0
                val t = battery.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1)
                if (t > 0) battTempC = t / 10
            }
        }

        // 2) CPU 频率 + 温度 + 占用：ROOT 一次批量读取
        var cpuGHz = "—"
        var usage = -1
        var socTemp = -1
        runCatching {
            val d = "\$"
            val script = """
                # 取所有在线 CPU 当前频率的最大值（kHz）
                maxf=0
                for f in /sys/devices/system/cpu/cpu*/cpufreq/scaling_cur_freq; do
                  [ -r "${d}f" ] || continue
                  v=${d}(cat "${d}f" 2>/dev/null)
                  case "${d}v" in ''|*[!0-9]*) continue;; esac
                  [ "${d}v" -gt "${d}maxf" ] 2>/dev/null && maxf=${d}v
                done
                echo "FREQ_MAX=${d}maxf"
                # 取最大 CPU 温度（毫摄氏度）
                maxt=0
                for z in /sys/class/thermal/thermal_zone*; do
                  ty=${d}(cat "${d}z/type" 2>/dev/null)
                  case "${d}ty" in *cpu*|*CPU*|*soc*|*SOC*) ;; *) continue;; esac
                  v=${d}(cat "${d}z/temp" 2>/dev/null)
                  case "${d}v" in ''|*[!0-9]*) continue;; esac
                  [ "${d}v" -gt "${d}maxt" ] 2>/dev/null && maxt=${d}v
                done
                echo "SOC_TEMP=${d}maxt"
                # CPU 占用：从 /proc/stat 取两次快照（0.2s 间隔）
                read _ u1 n1 s1 i1 _ < /proc/stat
                sleep 0.2
                read _ u2 n2 s2 i2 _ < /proc/stat
                d1=${d}((u1+n1+s1)); d2=${d}((u2+n2+s2)); di=${d}((i2-i1))
                dt=${d}((d2-d1+di))
                if [ "${d}dt" -gt 0 ]; then echo "CPU_USE=${d}(( (d2-d1) * 100 / dt ))"; fi
            """.trimIndent()
            val out = RootShell.exec(script, timeoutMs = 12000).stdout
            fun grab(key: String): String? =
                Regex("(?m)^$key=(.*)$").find(out)?.groupValues?.get(1)?.trim()
            grab("FREQ_MAX")?.toLongOrNull()?.let {
                if (it > 0) {
                    val g = it / 1_000_000.0
                    cpuGHz = if (g >= 10) String.format("%.0fGHz", g) else String.format("%.1fGHz", g)
                }
            }
            grab("SOC_TEMP")?.toIntOrNull()?.let {
                if (it > 0) socTemp = if (it > 1000) it / 1000 else it / 10
            }
            grab("CPU_USE")?.toIntOrNull()?.let { if (it in 0..100) usage = it }
        }

        // 电池温度与 SoC 温度独立返回：显示以电池温度为准，SoC 仅作高温兜底
        return Info(cpuGHz, usage, pct, charging, battTempC, socTemp)
    }
}
