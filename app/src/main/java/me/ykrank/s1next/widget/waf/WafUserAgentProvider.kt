package me.ykrank.s1next.widget.waf

import android.content.Context
import android.webkit.WebSettings

/**
 * Fork（tiger-git2022）：统一提供清理过 WebView 标记的标准移动端 User-Agent，
 * 保证安全验证页与 OkHttp 请求使用完全一致的 UA。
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
            }?.takeIf { it.isNotBlank() }?.let(::sanitizeWebViewUserAgent) ?: FALLBACK_USER_AGENT
            cachedUserAgent = resolved
            return resolved
        }
    }

    companion object {
        private val WV_TOKEN_REGEX = Regex(";\\s*wv(?=\\))", RegexOption.IGNORE_CASE)
        private val VERSION_BEFORE_CHROME_REGEX = Regex("Version/\\d+(?:\\.\\d+)*\\s+(?=Chrome/)")

        /** 去掉 Android System WebView 默认 UA 中的 "; wv" 与 "Version/4.0 " 标记 */
        fun sanitizeWebViewUserAgent(raw: String): String {
            val cleaned = raw
                .replace(WV_TOKEN_REGEX, "")
                .replace(VERSION_BEFORE_CHROME_REGEX, "")
                .trim()
            return cleaned.ifEmpty { FALLBACK_USER_AGENT }
        }

        const val FALLBACK_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
    }
}
