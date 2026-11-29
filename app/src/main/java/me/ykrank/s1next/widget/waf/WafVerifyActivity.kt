package me.ykrank.s1next.widget.waf

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager as WebKitCookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ProgressBar
import android.widget.Toast
import com.github.ykrank.androidtools.util.L
import me.ykrank.s1next.App
import me.ykrank.s1next.R
import me.ykrank.s1next.data.api.Api
import me.ykrank.s1next.view.activity.BaseActivity
import me.ykrank.s1next.widget.hostcheck.AppHostUrl
import java.net.CookieManager
import javax.inject.Inject

/**
 * Fork（tiger-git2022）：应用内安全验证页。
 * 由用户手动完成阿里云 ESA / WAF 人机验证，通过后自动将 WebView Cookie 合并回 OkHttp 并返回原页面。
 */
class WafVerifyActivity : BaseActivity() {

    @Inject
    internal lateinit var cookieManager: CookieManager

    @Inject
    internal lateinit var baseHostUrl: AppHostUrl

    @Inject
    internal lateinit var wafVerifier: S1WafVerifier

    @Inject
    internal lateinit var wafUserAgentProvider: WafUserAgentProvider

    private var webView: WebView? = null
    private lateinit var progressBar: ProgressBar
    private lateinit var verifyUrl: String
    private lateinit var targetHost: String
    private var completed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        App.appComponent.inject(this)
        super.onCreate(savedInstanceState)
        disableDrawerIndicator()
        setContentView(R.layout.fork_activity_waf_verify)
        setupNavCrossIcon()
        setTitle(R.string.fork_waf_verify_title)

        val defaultBase = baseHostUrl.baseHttpUrl?.toString() ?: Api.BASE_URL
        verifyUrl = intent.getStringExtra(EXTRA_VERIFY_URL)
            ?.takeIf { it.isNotBlank() }
            ?: WafChallengeDetector.buildVerifyUrl(defaultBase)
        targetHost = Uri.parse(verifyUrl).host ?: baseHostUrl.baseHttpUrl?.host ?: Api.BASE_HOST

        progressBar = findViewById(R.id.waf_progress_bar)
        val view = findViewById<WebView>(R.id.waf_web_view)
        webView = view

        setupWebView(view)
        syncExistingCookiesToWebView()
        loadVerifyPage()
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.fork_menu_waf_verify, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            R.id.menu_waf_refresh -> {
                loadVerifyPage()
                true
            }
            R.id.menu_waf_done -> {
                completeAndFinish(autoDetected = false)
                true
            }
            else -> super.onOptionsItemSelected(item)
        }
    }

    override fun onDestroy() {
        if (!completed && !isChangingConfigurations) {
            wafVerifier.notifyCompleted(false)
        }
        webView?.let { view ->
            (view.parent as? ViewGroup)?.removeView(view)
            view.stopLoading()
            view.webViewClient = WebViewClient()
            view.webChromeClient = null
            view.loadUrl("about:blank")
            view.clearHistory()
            view.destroy()
        }
        webView = null
        super.onDestroy()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView(view: WebView) {
        val webCookieManager = WebKitCookieManager.getInstance()
        webCookieManager.setAcceptCookie(true)
        webCookieManager.setAcceptThirdPartyCookies(view, true)

        view.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportZoom(true)
            builtInZoomControls = false
            cacheMode = WebSettings.LOAD_DEFAULT
            javaScriptCanOpenWindowsAutomatically = true
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            userAgentString = wafUserAgentProvider.getUserAgent()
        }

        view.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) {
                if (newProgress >= 100) {
                    progressBar.visibility = View.INVISIBLE
                } else {
                    if (progressBar.visibility != View.VISIBLE) {
                        progressBar.visibility = View.VISIBLE
                    }
                    progressBar.progress = newProgress
                }
            }
        }

        view.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView,
                request: WebResourceRequest,
            ): Boolean {
                val scheme = request.url.scheme?.lowercase()
                if (scheme != "http" && scheme != "https") return true
                val host = request.url.host ?: return true
                // 顶层页面导航仅允许停留在论坛目标域名内，阻止意外跳转到外部站点
                if (request.isForMainFrame &&
                    !WafChallengeDetector.isTargetHost(host, baseHostUrl.baseHttpUrl?.host)
                ) {
                    return true
                }
                return false
            }

            override fun onPageFinished(view: WebView, url: String) {
                super.onPageFinished(view, url)
                if (completed || isFinishing || isDestroyed) return
                val host = Uri.parse(url).host ?: return
                if (!WafChallengeDetector.isTargetHost(host, baseHostUrl.baseHttpUrl?.host)) {
                    return
                }
                checkVerificationPassed(view, url)
            }
        }
    }

    private fun syncExistingCookiesToWebView() {
        runCatching {
            WafCookieSync.syncStoreToWebView(
                cookieManager.cookieStore,
                collectCookieUrls(verifyUrl),
            )
        }.onFailure { L.print(it) }
    }

    private fun loadVerifyPage() {
        webView?.loadUrl(
            verifyUrl,
            mapOf(
                "Cache-Control" to "no-cache",
                "Pragma" to "no-cache",
            ),
        )
    }

    private fun checkVerificationPassed(view: WebView, currentUrl: String) {
        view.evaluateJavascript(VERIFY_STATE_JS) { raw ->
            if (completed || isFinishing || isDestroyed) return@evaluateJavascript
            if (raw == "\"PASSED_JSON\"") {
                completeAndFinish(autoDetected = true, currentUrl = currentUrl)
            }
        }
    }

    private fun completeAndFinish(autoDetected: Boolean, currentUrl: String? = webView?.url) {
        if (completed) return
        completed = true
        runCatching {
            WafCookieSync.syncWebViewToStore(
                cookieManager.cookieStore,
                collectCookieUrls(currentUrl ?: verifyUrl),
                targetHost,
            )
        }.onFailure { L.report(it) }
        wafVerifier.notifyCompleted(true)
        if (autoDetected) {
            Toast.makeText(applicationContext, R.string.fork_waf_verify_passed, Toast.LENGTH_SHORT).show()
        }
        setResult(Activity.RESULT_OK)
        finish()
    }

    private fun collectCookieUrls(currentUrl: String): List<String> {
        return WafCookieSync.collectTargetCookieUrls(
            verifyUrl = verifyUrl,
            currentUrl = currentUrl,
            targetHost = targetHost,
            configuredBaseHost = baseHostUrl.baseHttpUrl?.host,
        )
    }

    companion object {
        private const val EXTRA_VERIFY_URL = "extra_verify_url"

        private val VERIFY_STATE_JS = """
            (function() {
                try {
                    var html = document.documentElement ? document.documentElement.innerHTML : '';
                    if (/AliyunCaptcha|initAliyunCaptcha|CF_APP_WAF|waf_nc_h5|阿里云ESA|Alibaba Cloud ESA|acw_sc__v2|cf-turnstile|challenge-platform/i.test(html)) {
                        return 'CHALLENGE';
                    }
                    var text = document.body ? (document.body.innerText || '').trim() : '';
                    if (text.length > 0 && text.charAt(0) === '{' &&
                        (text.indexOf('"Variables"') !== -1 || text.indexOf('"Version"') !== -1 || text.indexOf('"Message"') !== -1)) {
                        return 'PASSED_JSON';
                    }
                    return 'OTHER';
                } catch (e) {
                    return 'ERROR';
                }
            })()
        """.trimIndent()

        fun start(context: Context, verifyUrl: String) {
            val intent = Intent(context, WafVerifyActivity::class.java).apply {
                putExtra(EXTRA_VERIFY_URL, verifyUrl)
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
                if (context !is Activity) {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
            context.startActivity(intent)
        }
    }
}
