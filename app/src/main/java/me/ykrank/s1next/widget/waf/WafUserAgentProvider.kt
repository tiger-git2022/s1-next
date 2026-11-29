package me.ykrank.s1next.widget.waf

import android.content.Context
import android.webkit.WebSettings

/**
 * Fork（tiger-git2022）：统一提供本机 WebView 默认 User-Agent，保证安全验证页与 OkHttp 请求使用相同 UA。
 */
open class WafUserAgentProvider(private val context: Context?) {

    @Volatile
    private var cachedUserAgent: String? = null

    open fun getUserAgent(): String {
        cachedUserAgent?.let { return it }
        synchronized(this) {
            cachedUserAgent?.let { return it }
            val resolved = context?.let { ctx ->
                runCatching { WebSettings.getDefaultUserAgent(ctx) }.getOrNull()
            }?.takeIf { it.isNotBlank() } ?: FALLBACK_USER_AGENT
            cachedUserAgent = resolved
            return resolved
        }
    }

    companion object {
        const val FALLBACK_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
    }
}
