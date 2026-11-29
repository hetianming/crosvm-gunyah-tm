package com.gunyah.launcher

import android.animation.ObjectAnimator
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.gunyah.launcher.core.GunyahManager
import com.gunyah.launcher.core.RootShell
import com.gunyah.launcher.ui.Glass
import com.gunyah.launcher.ui.GlassBackgroundView

/**
 * 首次启动向导（v1.9.87）：一步一个界面、类 OS 开机导向。
 *
 * 步骤：欢迎 → ROOT → 内核环境 → 工具链 → 大页池(按内存自适应 5G/8G) → 重启生效 → 功能说明 → 主页。
 * 五项核心（ROOT / Gunyah 节点 / 内核模块 / 工具链 / 大页池）全部就绪才放行；
 * Magisk 内核模块与大页池刷入/改档后必须重启手机才生效，故设独立「重启生效」步骤：
 *   - 立即重启手机 / 我已重启，验证并继续（复检五项，全过才进功能说明）
 * 用 SharedPreferences 记录当前步骤与 reboot_pending，重启回来自动回到该步继续。
 */
class OnboardingActivity : Activity() {

    companion object {
        const val PREF_ONBOARD = "gunyah_onboard"
        const val KEY_DONE = "done"
        const val KEY_STAGE = "stage"
        const val KEY_REBOOT_PENDING = "reboot_pending"

        private const val STEP_WELCOME = 0
        private const val STEP_ROOT = 1
        private const val STEP_KERNEL = 2
        private const val STEP_TOOLCHAIN = 3
        private const val STEP_HUGEPAGE = 4
        private const val STEP_REBOOT = 5
        private const val STEP_GUIDE = 6
        private const val STEP_COUNT = 7

        fun isDone(ctx: Context): Boolean =
            ctx.getSharedPreferences(PREF_ONBOARD, Context.MODE_PRIVATE).getBoolean(KEY_DONE, false)

        private fun markDone(ctx: Context) =
            ctx.getSharedPreferences(PREF_ONBOARD, Context.MODE_PRIVATE).edit()
                .putBoolean(KEY_DONE, true).putInt(KEY_STAGE, STEP_WELCOME)
                .putBoolean(KEY_REBOOT_PENDING, false).apply()
    }

    /** 五项核心的一次快照，判定口径与主页 runDiagnostics 一致。 */
    private data class Snapshot(
        val rootOk: Boolean,
        val gunyahOk: Boolean,
        val modules: Int,
        val toolOk: Boolean,
        val hp: GunyahManager.HpModuleInfo,
        val poolTargetPages: Int,   // v1.9.92：按本机内存自适应的池目标页数
    ) {
        val allReady: Boolean get() = rootOk && gunyahOk && modules >= 2 && toolOk && hp.loaded
        val poolReady: Boolean get() = hp.loaded && hp.poolWantMB >= poolTargetPages
        // v1.9.94：目标页数已达标，但实测池 < 目标 —— 说明改了目标还没重启，需重启才真正预留
        val poolNeedReboot: Boolean get() =
            poolReady && hp.poolAvailMB >= 0 && hp.poolAvailMB < poolTargetPages * 2
    }

    private class StatusRow(val root: LinearLayout, val dot: View, val state: TextView)

    private lateinit var prefs: android.content.SharedPreferences
    private lateinit var rootView: FrameLayout
    private lateinit var dotsBox: LinearLayout     // 顶部固定：进度点
    private lateinit var scrollView: ScrollView    // 中部：可滚动内容
    private lateinit var contentBox: LinearLayout  // 滚动内容体（垂直居中）
    private lateinit var actionBox: LinearLayout   // 底部固定：操作按钮

    private var step = STEP_WELCOME
    private var renderGen = 0
    private var lastSnap: Snapshot? = null
    private var bindSnap: ((Snapshot) -> Unit)? = null
    private var attempt = 0
    private var installing = false
    // v1.9.93：大页池档位自动设置只在本步尝试一次，避免 probe 反复触发
    private var poolAutoSetAttempted = false

    private val retryTick = Runnable { if (!isFinishing && (step == STEP_ROOT || step == STEP_KERNEL)) probe() }
    // v1.9.91：改用 View 自带的 post/remove 队列。原先的独立 Handler 字段在部分机型
    // 经 R8 优化后于 onCreate 阶段为 null，重启回来渲染「重启生效」页调用 postDelayed
    // 直接 NPE 闪退（见 crash.log）。rootView 在 setContentView 后必然非 null。
    private fun cancelRetry() {
        if (::rootView.isInitialized) rootView.removeCallbacks(retryTick)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (isDone(this)) { enterMain(); return }

        prefs = getSharedPreferences(PREF_ONBOARD, Context.MODE_PRIVATE)
        step = prefs.getInt(KEY_STAGE, STEP_WELCOME).coerceIn(0, STEP_COUNT - 1)

        val uiMode = resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK
        Glass.isLight = uiMode == android.content.res.Configuration.UI_MODE_NIGHT_NO
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val wic = androidx.core.view.WindowInsetsControllerCompat(window, window.decorView)
            wic.isAppearanceLightStatusBars = Glass.isLight
            wic.isAppearanceLightNavigationBars = Glass.isLight
        }
        androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, false)

        val bg = GlassBackgroundView(this, Glass.isLight)

        // 三段式：中部可滚动内容（垂直居中）/ 进度点位于底部按钮上方 / 底部固定按钮
        scrollView = ScrollView(this).apply {
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_NEVER
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        contentBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(22f), dp(12f), dp(22f), dp(12f))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        scrollView.addView(contentBox)
        dotsBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(8f), 0, dp(2f))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        actionBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22f), dp(4f), dp(22f), dp(22f))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }

        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(30f), 0, dp(14f))
            addView(scrollView)
            addView(dotsBox)
            addView(actionBox)
        }
        rootView = FrameLayout(this).apply {
            addView(bg, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(column, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        setContentView(rootView)
        render()
    }

    private fun dp(v: Float) = (v * resources.displayMetrics.density).toInt()

    private fun saveStage() = prefs.edit().putInt(KEY_STAGE, step).apply()
    private fun setRebootPending(v: Boolean) = prefs.edit().putBoolean(KEY_REBOOT_PENDING, v).apply()
    private fun rebootPending(): Boolean = prefs.getBoolean(KEY_REBOOT_PENDING, false)

    private fun goto(next: Int) {
        cancelRetry()
        step = next
        attempt = 0
        installing = false
        saveStage()
        render()
    }

    // ---------------- 通用 UI 组件 ----------------

    private fun progressDots(current: Int): LinearLayout {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        for (i in 0 until STEP_COUNT) {
            val done = i < current
            val cur = i == current
            val size = if (cur) dp(10f) else dp(6f)
            row.addView(View(this).apply {
                layoutParams = LinearLayout.LayoutParams(size, size).apply { marginStart = dp(5f); marginEnd = dp(5f) }
                background = Glass.dot(when {
                    done -> Glass.statusOk()
                    cur -> Glass.indicator()
                    else -> Glass.divider()
                })
            })
        }
        return row
    }

    private fun iconBubble(emoji: String): View {
        val tv = TextView(this).apply { text = emoji; textSize = 42f; gravity = Gravity.CENTER }
        return FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(86f), dp(86f)).apply { gravity = Gravity.CENTER; bottomMargin = dp(12f) }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(if (Glass.isLight) 0x33FFFFFF else 0x22FFFFFF.toInt())
                setStroke(dp(1f), if (Glass.isLight) 0x5590B4D8.toInt() else 0x55FFFFFF)
            }
            addView(tv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER))
        }
    }

    /** 每步头部：圆形图标 + 标题 + 副标题（进度点已固定在底部按钮上方 dotsBox）。 */
    private fun LinearLayout.stepHeader(emoji: String, title: String, sub: String, progressIndex: Int) {
        addView(iconBubble(emoji).also { Glass.animateLogo(this@OnboardingActivity, it, true) })
        addView(TextView(this@OnboardingActivity).apply {
            text = title
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 25f)
            setTextColor(Glass.textPrimary())
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        })
        addView(TextView(this@OnboardingActivity).apply {
            text = sub
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
            setTextColor(Glass.textHint())
            gravity = Gravity.CENTER
            setPadding(0, dp(5f), 0, dp(16f))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        })
    }

    private fun glassCard(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = Glass.panel(this@OnboardingActivity, 18f)
        setPadding(dp(15f), dp(14f), dp(15f), dp(14f))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(10f)
        }
    }

    private fun cardText(text: String, size: Float = 13.5f, color: Int = Glass.textLog()): TextView =
        TextView(this).apply { this.text = text; setTextSize(TypedValue.COMPLEX_UNIT_DIP, size); setTextColor(color) }

    private fun makeStatusRow(label: String): StatusRow {
        val dot = View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(11f), dp(11f)) }
        val name = TextView(this).apply {
            text = label
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f)
            setTextColor(Glass.textPrimary())
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(11f) }
        }
        val state = TextView(this).apply {
            text = "检测中…"
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f)
            setTextColor(Glass.textHint())
            gravity = Gravity.END
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(7f), 0, dp(7f))
            addView(dot); addView(name); addView(state)
        }
        return StatusRow(root, dot, state)
    }

    private fun setStatus(row: StatusRow, ok: Boolean?, text: String) {
        val c = when (ok) { true -> Glass.statusOk(); false -> Glass.statusBad(); null -> Glass.indicator() }
        row.dot.background = Glass.dot(c)
        row.state.text = text
        row.state.setTextColor(c)
    }

    private fun mainButton(text: String, onClick: (Button) -> Unit): Button = Button(this).apply {
        this.text = text
        background = Glass.outlinedButton(this@OnboardingActivity, 26f)
        setTextColor(Glass.indicator())
        setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16f)
        typeface = Typeface.DEFAULT_BOLD
        isAllCaps = false
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52f)).apply { topMargin = dp(6f) }
        Glass.crystalTouch(this)
        setOnClickListener { onClick(this@apply) }
    }

    private fun ghostButton(text: String, onClick: () -> Unit): Button = Button(this).apply {
        this.text = text
        background = null
        setTextColor(Glass.textHint())
        setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
        isAllCaps = false
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6f) }
        setOnClickListener { onClick() }
    }

    private fun hProgressBar(): ProgressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
        max = 100
        progressTintList = ColorStateList.valueOf(Glass.indicator())
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(8f)).apply { topMargin = dp(10f) }
    }

    // ---------------- 检测 ----------------

    private fun diagnose(): Snapshot {
        val rootOk = runCatching { RootShell.available(10000) }.getOrDefault(false)
        val gunyahOk = runCatching { GunyahManager.gunyahDevReady() }.getOrDefault(false)
        val loaded = runCatching { GunyahManager.loadedModules() }.getOrDefault(emptySet())
        val mods = loaded.count { k ->
            k.contains("gunyah") || k.contains("unmovable") ||
                    k.contains("nproc_guard") || k.contains("udmabuf")
        }
        val toolOk = runCatching { GunyahManager.isToolchainReady(this) }.getOrDefault(false)
        val hp = runCatching { GunyahManager.hpModuleInfo() }.getOrDefault(GunyahManager.HpModuleInfo())
        val poolTargetPages = runCatching { GunyahManager.poolTargetPagesByRam() }.getOrDefault(2560)
        return Snapshot(rootOk, gunyahOk, mods, toolOk, hp, poolTargetPages)
    }

    private fun probe() {
        val gen = renderGen
        Thread {
            val s = diagnose()
            runOnUiThread {
                if (gen != renderGen || isFinishing) return@runOnUiThread
                lastSnap = s
                bindSnap?.invoke(s)
            }
        }.start()
    }

    /** 需要等待授权/系统加载的步骤：有限次自动重检。 */
    private fun autoRetryIfNeed(ok: Boolean) {
        if (!ok && attempt < 6) {
            attempt++
            rootView.postDelayed(retryTick, 4000L)
        }
    }

    // ---------------- 渲染分发 ----------------

    private fun render() {
        cancelRetry()
        bindSnap = null
        renderGen++
        dotsBox.removeAllViews()
        dotsBox.addView(progressDots(step))
        contentBox.removeAllViews()
        actionBox.removeAllViews()
        when (step) {
            STEP_WELCOME -> contentBox.renderWelcome()
            STEP_ROOT -> contentBox.renderRoot()
            STEP_KERNEL -> contentBox.renderKernel()
            STEP_TOOLCHAIN -> contentBox.renderToolchain()
            STEP_HUGEPAGE -> contentBox.renderHugepage()
            STEP_REBOOT -> contentBox.renderReboot()
            STEP_GUIDE -> contentBox.renderGuide()
        }
        ObjectAnimator.ofFloat(contentBox, View.ALPHA, 0.35f, 1f).apply { duration = 300 }.start()
    }

    // ---------------- 第 1 步：欢迎 ----------------

    private fun LinearLayout.renderWelcome() {
        stepHeader("🚀", "GunyahLauncher", "初始化向导 · 一步完成环境配置", 0)
        val c = glassCard()
        c.addView(cardText("首次使用需配置运行环境。向导会依次检测 ROOT、内核、工具链与大页池内存，全部就绪后进入主页。"))
        c.addView(cardText("大页池会按本机运行内存自动定档（24GB→8G / 16GB→5G）。Magisk 内核模块与大页池刷入后需重启手机生效。", 13f, Glass.statusWarn()).apply {
            setPadding(0, dp(9f), 0, 0)
        })
        addView(c)
        actionBox.addView(mainButton("开始配置  →") { goto(STEP_ROOT) })
    }

    // ---------------- 第 2 步：ROOT ----------------

    private fun LinearLayout.renderRoot() {
        stepHeader("🔑", "ROOT 权限", "第 1 / 5 项检测 · 环境检测", 1)
        val c = glassCard()
        val r = makeStatusRow("Magisk / KernelSU 授权")
        c.addView(r.root)
        c.addView(cardText("没有 ROOT 无法加载内核模块、刷入大页池模块与启动虚拟机。请在 Magisk / KernelSU 中授予本应用 ROOT 后重试。", 12.5f).apply {
            setPadding(0, dp(8f), 0, 0)
        })
        addView(c)
        var next: Button? = null
        fun refresh(s: Snapshot) {
            setStatus(r, s.rootOk, if (s.rootOk) "已授权 ✓" else "未授权")
            if (s.rootOk) {
                next?.isEnabled = true
                next?.text = "下一步  →"
            } else {
                next?.isEnabled = true
                next?.text = "重新检测"
                autoRetryIfNeed(false)
            }
        }
        bindSnap = ::refresh
        next = mainButton("检测中…") {
            val s = lastSnap
            if (s?.rootOk == true) goto(STEP_KERNEL)
            else { it.text = "检测中…"; it.isEnabled = false; probe() }
        }
        actionBox.addView(next)
        probe()
    }

    // ---------------- 第 3 步：内核环境 ----------------

    private fun LinearLayout.renderKernel() {
        stepHeader("⚙️", "内核环境", "第 2 / 5 项检测 · 环境检测", 2)
        val c = glassCard()
        val dev = makeStatusRow("/dev/gunyah 设备节点")
        val mod = makeStatusRow("关键内核模块")
        c.addView(dev.root); c.addView(mod.root)
        c.addView(cardText("需要 gunyah 内核模块与 gunyah / unmovable / nproc_guard / udmabuf 中至少 2 个已加载。", 12.5f).apply {
            setPadding(0, dp(8f), 0, 0)
        })
        addView(c)
        var loader: Button? = null
        var next: Button? = null
        fun refresh(s: Snapshot) {
            setStatus(dev, s.gunyahOk, if (s.gunyahOk) "就绪 ✓" else "缺失")
            setStatus(mod, s.modules >= 2, "${s.modules} 个已加载")
            val ok = s.gunyahOk && s.modules >= 2
            loader?.visibility = if (ok || !s.rootOk) View.GONE else View.VISIBLE
            if (ok) { next?.text = "下一步  →"; next?.isEnabled = true }
            else { next?.text = "重新检测"; next?.isEnabled = true; autoRetryIfNeed(false) }
        }
        bindSnap = ::refresh
        loader = mainButton("加载内核模块") {
            if (installing) return@mainButton
            installing = true
            it.text = "正在加载…"
            Thread {
                runCatching { GunyahManager.autoLoadModules(this@OnboardingActivity) }
                runOnUiThread { installing = false; probe() }
            }.start()
        }.also { it.visibility = View.GONE; actionBox.addView(it) }
        next = mainButton("检测中…") {
            val s = lastSnap
            if (s?.gunyahOk == true && s.modules >= 2) goto(STEP_TOOLCHAIN)
            else { it.isEnabled = false; probe() }
        }
        actionBox.addView(next)
        probe()
    }

    // ---------------- 第 4 步：工具链 ----------------

    private fun LinearLayout.renderToolchain() {
        stepHeader("📦", "运行工具链", "第 3 / 5 项检测 · 在线下载", 3)
        val c = glassCard()
        val complete = makeStatusRow("核心文件完整性")
        val detail = makeStatusRow("crosvm / 固件 / 显示库 / 模块")
        c.addView(complete.root); c.addView(detail.root)
        addView(c)
        var download: Button? = null
        var next: Button? = null
        var bar: ProgressBar? = null
        var note: TextView? = null
        fun refresh(s: Snapshot) {
            if (installing) return // 下载中不覆盖进度文案
            setStatus(complete, s.toolOk, if (s.toolOk) "齐全 ✓" else "缺失")
            setStatus(detail, s.toolOk, if (s.toolOk) "已就绪" else "需要下载")
            download?.visibility = if (s.toolOk) View.GONE else View.VISIBLE
            next?.visibility = if (s.toolOk) View.VISIBLE else View.GONE
        }
        bindSnap = ::refresh
        download = mainButton("下载工具链") {
            if (installing) return@mainButton
            installing = true
            bar?.visibility = View.VISIBLE
            download?.visibility = View.GONE
            next?.visibility = View.GONE
            Thread {
                val (ok, msg) = GunyahManager.downloadAndExtract(
                    this@OnboardingActivity,
                    onProgress = { cur, total ->
                        runOnUiThread {
                            val pct = if (total > 0) (cur * 100 / total).toInt().coerceIn(0, 100) else 0
                            bar?.progress = pct
                            note?.text = if (total > 0) "已下载 ${cur / 1048576} / ${total / 1048576} MB（$pct%）" else "已下载 ${cur / 1048576} MB"
                        }
                    },
                    onState = { s -> runOnUiThread { note?.text = s } },
                )
                runOnUiThread {
                    installing = false
                    bar?.visibility = View.GONE
                    if (ok) { note?.text = "工具链下载完成，正在校验…"; probe() }
                    else { note?.text = "下载失败：$msg"; download?.visibility = View.VISIBLE }
                }
            }.start()
        }
        actionBox.addView(download)
        bar = hProgressBar().also { it.visibility = View.GONE; actionBox.addView(it) }
        note = cardText("首次下载约需几分钟，请保持网络畅通。", 12f, Glass.textHint()).also {
            it.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8f) }
            actionBox.addView(it)
        }
        next = mainButton("下一步  →") { goto(STEP_HUGEPAGE) }.also { it.visibility = View.GONE; actionBox.addView(it) }
        probe()
    }

    // ---------------- 第 5 步：大页池（按本机内存自适应 5G/8G） ----------------

    private fun LinearLayout.renderHugepage() {
        val tierPages = runCatching { GunyahManager.poolTargetPagesByRam() }.getOrDefault(2560)
        val tierGB = tierPages * 2 / 1024
        poolAutoSetAttempted = false   // 每次进入本步允许自动设池一次
        stepHeader("🧠", "${tierGB}GB 大页池内存", "第 4 / 5 项检测 · 关键", 4)
        val c = glassCard()
        val mod = makeStatusRow("大页池 Magisk 模块")
        val pool = makeStatusRow("连续内存池")
        c.addView(mod.root); c.addView(pool.root)
        c.addView(cardText("已按本机运行内存自动定档，推荐 ${tierGB}G 连续 2MB 大页，避免虚拟机卡在 MEM_ACCEPT。模块刷入或改池后都需重启手机，在开机早期预留。", 12.5f).apply {
            setPadding(0, dp(8f), 0, 0)
        })
        // v1.9.94：显眼的橙色加粗提示——池目标已设为 5G/8G，但实测还是旧值，必须重启才生效
        val rebootHint = cardText("", 14f, Glass.statusWarn()).apply {
            typeface = Typeface.DEFAULT_BOLD
            visibility = View.GONE
            setPadding(0, dp(12f), 0, dp(2f))
            setCompoundDrawablesWithIntrinsicBounds(0, 0, 0, 0)
        }
        c.addView(rebootHint)
        addView(c)
        var install: Button? = null
        var next: Button? = null
        var bar: ProgressBar? = null
        var note: TextView? = null
        fun refresh(s: Snapshot) {
            if (installing) return
            val hp = s.hp
            val targetPages = s.poolTargetPages
            val targetGB = targetPages * 2 / 1024
            setStatus(mod, hp.loaded, when {
                hp.loaded -> "已加载 ✓"
                hp.installed -> "待重启生效"
                else -> "未安装"
            })
            // v1.9.94：目标已设但实测不足 → 橙色「待重启」，并给显眼提示，别让用户误以为已生效
            setStatus(pool, if (s.poolNeedReboot) null else s.poolReady, when {
                s.poolNeedReboot -> "⚠ 待重启生效 · 实测 ${hp.poolAvailMB} MB"
                s.poolReady && hp.poolAvailMB >= 0 -> "已就绪 ${hp.poolAvailMB} MB"
                s.poolReady -> "已预留 ${hp.poolWantMB * 2} MB"
                hp.installed && hp.loaded -> "池偏小，需设为 ${targetGB}G"
                else -> "未就绪"
            })
            if (s.poolNeedReboot) {
                rebootHint.text = "⚠️ 大页池目标已设为 ${targetGB}G，但当前仅 ${hp.poolAvailMB}MB 生效。\n必须重启手机，开机时才会按 ${targetGB}G 预留连续内存——请点下方「重启使大页池生效」。"
                rebootHint.visibility = View.VISIBLE
            } else {
                rebootHint.visibility = View.GONE
            }
            install?.visibility = if (hp.installed) View.GONE else View.VISIBLE
            // v1.9.93：模块已装但池档位不对 → 自动设池，不用用户看提示手动点。
            // 设池只写 settings.prop，必须重启才预留，故设完自动带到「重启生效」步骤。
            val needAutoSet = hp.installed && hp.poolWantMB < targetPages
            next?.visibility = if (s.poolReady) View.VISIBLE else View.GONE
            next?.text = if (s.poolNeedReboot) "重启使大页池生效  →" else "下一步  →"
            next?.setTextColor(if (s.poolNeedReboot) Glass.statusWarn() else Glass.indicator())
            if (needAutoSet && !poolAutoSetAttempted && !installing) {
                poolAutoSetAttempted = true
                installing = true
                install?.visibility = View.GONE
                next?.visibility = View.GONE
                bar?.visibility = View.VISIBLE
                note?.text = "检测到池档位需调整，正在自动设为 ${targetGB}G…"
                Thread {
                    val (ok, msg) = GunyahManager.ensurePoolSizedFor(targetPages * 2)
                    runOnUiThread {
                        installing = false
                        bar?.visibility = View.GONE
                        if (ok) {
                            setRebootPending(true)
                            note?.text = "池已按本机内存自动设为 ${targetGB}G（${targetPages}页），请重启生效。"
                            goto(STEP_REBOOT)
                        } else {
                            note?.text = "自动设池失败：$msg（稍后重试或重启应用）"
                        }
                    }
                }.start()
            }
        }
        bindSnap = ::refresh
        install = mainButton("安装大页池模块 (${tierGB}G)") {
            if (installing) return@mainButton
            installing = true
            bar?.visibility = View.VISIBLE
            install?.visibility = View.GONE
            next?.visibility = View.GONE
            Thread {
                val (ok, msg) = GunyahManager.installHpModule(
                    this@OnboardingActivity,
                    onState = { s -> runOnUiThread { note?.text = s } },
                    onProgress = { cur, total ->
                        runOnUiThread {
                            val pct = if (total > 0) (cur * 100 / total).toInt().coerceIn(0, 100) else 0
                            bar?.progress = pct
                        }
                    },
                )
                runOnUiThread {
                    installing = false
                    bar?.visibility = View.GONE
                    if (ok && msg == "INSTALL_OK_REBOOT") {
                        setRebootPending(true)
                        note?.text = "模块已安装，池已按本机内存设为 ${tierGB}G（${tierPages}页）。需重启手机生效。"
                        goto(STEP_REBOOT)
                    } else {
                        note?.text = "安装失败：$msg"
                        install?.visibility = View.VISIBLE
                    }
                }
            }.start()
        }
        actionBox.addView(install)
        bar = hProgressBar().also { it.visibility = View.GONE; actionBox.addView(it) }
        note = cardText("", 12f, Glass.textHint()).also {
            it.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8f) }
            actionBox.addView(it)
        }
        next = mainButton("下一步  →") {
            val s = lastSnap
            // v1.9.94：实测池不足（待重启）必须标记 rebootPending，进重启页显示引导
            if (s?.poolNeedReboot == true || s?.hp?.loaded != true) setRebootPending(true)
            goto(STEP_REBOOT)
        }.also { actionBox.addView(it) }
        probe()
    }

    // ---------------- 第 6 步：重启生效 ----------------

    private fun LinearLayout.renderReboot() {
        stepHeader("🔄", "重启生效", "第 5 / 5 项检测 · 最后一步", 5)
        val needReboot = rebootPending()
        if (needReboot) {
            val c = glassCard()
            c.addView(cardText("Magisk 内核模块与大页池（按本机内存定档）已经刷入。这类内核级改动必须重启手机，才能在开机早期加载模块并预留连续内存。", 13.5f))
            c.addView(cardText("请点「立即重启手机」。重启后重新打开本应用，会停留在本页——必须手动点「我已重启，验证并继续」，确认大页池已按新档位生效后才会继续。不重启，新池内存不会生效。", 13f, Glass.statusWarn()).apply {
                setPadding(0, dp(9f), 0, 0)
            })
            addView(c)
            val note = cardText("", 12f, Glass.textHint()).also {
                it.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6f) }
                actionBox.addView(it)
            }
            fun verifyReboot(btn: Button) {
                btn.isEnabled = false
                btn.text = "正在验证…"
                note.text = "正在复检五项核心…"
                val gen = renderGen
                Thread {
                    val s = diagnose()
                    runOnUiThread {
                        if (gen != renderGen || isFinishing) return@runOnUiThread
                        // v1.9.95：必须同时满足五项就绪 + 大页池实测达标（已按新档位预留），
                        // 否则不放行，提示具体未就绪项。
                        if (s.allReady && !s.poolNeedReboot) {
                            setRebootPending(false)
                            Toast.makeText(this@OnboardingActivity, "✓ 全部环境已就绪", Toast.LENGTH_SHORT).show()
                            goto(STEP_GUIDE)
                        } else {
                            note.text = if (s.allReady && s.poolNeedReboot)
                                "大页池尚未按新档位生效：目标已设，但实测仅 ${s.hp.poolAvailMB}MB。请确认已重启手机，稍候再验证。"
                            else
                                "仍有项未就绪（ROOT / 内核 / 工具链 / 大页池），请确认已重启并稍候再试。"
                            btn.isEnabled = true
                            btn.text = "我已重启，验证并继续"
                        }
                    }
                }.start()
            }
            actionBox.addView(mainButton("立即重启手机") {
                GunyahManager.rebootDevice()
                note.text = "正在重启…重启后请重新打开本应用。"
            })
            val verifyBtn = mainButton("我已重启，验证并继续") { verifyReboot(it) }
            actionBox.addView(verifyBtn)
            actionBox.addView(ghostButton("暂不重启，进入主页（内核模块与大页池不会生效）") { enterMain() })
            // v1.9.95：不再自动复检跳过。必须停留本页，由用户手动点「我已重启，验证并继续」
            // 才检测放行——避免 2.5s 自动跳过后，用户误以为没重启也能用上新池内存。
        } else {
            val c = glassCard()
            c.addView(cardText("✓ 五项核心全部就绪", 16f, Glass.statusOk()).apply { typeface = Typeface.DEFAULT_BOLD })
            c.addView(cardText("ROOT、Gunyah 节点、内核模块、工具链与大页池内存均已就绪，可以开始使用。", 13f).apply {
                setPadding(0, dp(8f), 0, 0)
            })
            addView(c)
            actionBox.addView(mainButton("下一步：功能说明  →") { goto(STEP_GUIDE) })
        }
    }

    // ---------------- 第 7 步：功能说明 ----------------

    private fun LinearLayout.renderGuide() {
        stepHeader("📖", "功能速览", "最后一步 · 开始使用", 6)
        val items = listOf(
            "① 环境状态" to "首页状态卡实时显示 ROOT / Gunyah 设备 / 内核模块 / 大页池 / 工具链 / 运行状态，绿色即就绪，缺项直接告诉你点哪里修。",
            "② 工具链" to "在线一键下载 crosvm + UEFI 固件 + 显示库 + 内核模块，多线路测速，下载后严格校验完整性。",
            "③ 大页内存" to "按本机运行内存自动定档（24GB→8G / 16GB→5G）连续大页，避免 VM 卡在 MEM_ACCEPT。装模块 → 设池并重启 → 重启后确认已就绪。",
            "④ 镜像与系统盘" to "导入 PE 镜像 / 成品 qcow2、新建空白盘、解包 vmpkg，指定 C 盘或 PE 启动目标。",
            "⑤ vmpkg 备份" to "兼容 DroidVM 官方的 ZSTD 压缩格式，成品盘可打包备份 / 解包还原。",
            "⑥ 显示与输入" to "原生显示直通 + 内置键盘 + 鼠键桥接；显示异常先切回 simplefb，要 3D 再切 GPU DRM。",
            "⑦ 启动控制台" to "点「启动」进入控制台实时看 boot.log，UEFI 起来后自动切入显示器。",
            "⑧ 使用顺序" to "环境就绪 → 选启动目标 → 启动 → 进系统后到 Windows 显示设置把缩放调到 150%/200% 让按钮变大。",
        )
        items.forEach { (h, body) ->
            val card = glassCard()
            card.addView(cardText(h, 14f, Glass.indicator()).apply { typeface = Typeface.DEFAULT_BOLD })
            card.addView(cardText(body, 12.5f, Glass.textLog()).apply { setPadding(0, dp(4f), 0, 0) })
            addView(card)
        }
        actionBox.addView(mainButton("开始使用  →") { markDone(this@OnboardingActivity); enterMain() })
    }

    private fun enterMain() {
        startActivity(Intent(this, MainActivity::class.java))
        finish()
    }

    override fun onDestroy() {
        cancelRetry()
        super.onDestroy()
    }
}
