package com.gunyah.launcher

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast

/**
 * 应用内网页视图：直接打开 QQ 群邀请页，绕开系统「选择浏览器」弹框。
 * 页面中的「加入群聊」会触发 mqqapi:// 等协议，这里拦截并交给 QQ 客户端处理，
 * 用户即可在 QQ 内完成申请加群。
 */
class QqGroupActivity : Activity() {

    companion object {
        const val EXTRA_URL = "qq_group_url"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val url = intent?.getStringExtra(EXTRA_URL)
            ?: "https://qm.qq.com/q/2IZxV7hNWU"
        val d = resources.displayMetrics.density
        val bg = Color.parseColor("#F4F6F9")

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
        }

        // 顶部标题栏
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.WHITE)
            setPadding((16 * d).toInt(), (12 * d).toInt(), (16 * d).toInt(), (12 * d).toInt())
        }
        bar.addView(TextView(this).apply {
            text = "QQ 讨论组"
            textSize = 16f
            setTextColor(Color.parseColor("#1E2C3A"))
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        bar.addView(TextView(this).apply {
            text = "关闭"
            textSize = 13f
            setTextColor(Color.parseColor("#2E9FE0"))
            setPadding((10 * d).toInt(), (4 * d).toInt(), 0, (4 * d).toInt())
            setOnClickListener { finish() }
        })
        root.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // 顶部细进度条
        val progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            isIndeterminate = false
        }
        root.addView(progress, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (3 * d).toInt()))

        val web = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.loadWithOverviewMode = true
            settings.useWideViewPort = true
            settings.setSupportZoom(true)
            settings.builtInZoomControls = true
            settings.displayZoomControls = false
            settings.userAgentString = settings.userAgentString + " Android"
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val u = request?.url?.toString() ?: return false
                    // 非 http(s) 协议（mqqapi/mqqopensdkapi/tencentapi 等）：交 QQ 客户端处理
                    if (!u.startsWith("http://") && !u.startsWith("https://")) {
                        runCatching {
                            val intent = android.content.Intent(android.content.Intent.ACTION_VIEW,
                                android.net.Uri.parse(u))
                            intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                            startActivity(intent)
                        }.onFailure {
                            Toast.makeText(this@QqGroupActivity, "打开 QQ 失败，请先安装 QQ", Toast.LENGTH_SHORT).show()
                        }
                        return true
                    }
                    // http(s) 继续在应用内网页加载，不弹浏览器
                    return false
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    progress.visibility = View.GONE
                }
            }
        }
        web.loadUrl(url)
        root.addView(web, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        setContentView(root)
    }

    override fun onBackPressed() {
        finish()
    }
}
