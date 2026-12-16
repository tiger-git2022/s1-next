package me.ykrank.s1next.widget.waf

import android.webkit.CookieManager as WebKitCookieManager
import me.ykrank.s1next.data.api.Api
import java.net.CookieStore
import java.net.HttpCookie
import java.net.URI

/**
 * Fork（tiger-git2022）：在 OkHttp 的 CookieStore 与 WebView CookieManager 之间按字段合并同步 Cookie，
 * 避免清空已有论坛登录态，也避免同一 Cookie 名产生重复条目或带引号的 Version=1 格式。
 */
object WafCookieSync {

    fun parseCookieHeader(cookieHeader: String?): List<Pair<String, String>> {
        if (cookieHeader.isNullOrBlank()) return emptyList()
        val result = ArrayList<Pair<String, String>>()
        for (segment in cookieHeader.split(';')) {
            val trimmed = segment.trim()
            if (trimmed.isEmpty()) continue
            val eqIndex = trimmed.indexOf('=')
            if (eqIndex <= 0) continue
            val name = trimmed.substring(0, eqIndex).trim()
            val value = trimmed.substring(eqIndex + 1).trim()
            if (name.isEmpty()) continue
            result.add(name to value)
        }
        return result
    }

    fun cookieDomainForHost(host: String): String {
        val lower = host.lowercase()
        return if (lower == Api.BASE_HOST || lower.endsWith(".${Api.BASE_HOST}")) {
            ".${Api.BASE_HOST}"
        } else {
            lower
        }
    }

    /** 仅收集属于论坛目标域名的 HTTP(S) URL，防止误导出外部第三方站点 Cookie */
    fun collectTargetCookieUrls(
        verifyUrl: String,
        currentUrl: String?,
        targetHost: String,
        configuredBaseHost: String?,
    ): List<String> {
        val urls = LinkedHashSet<String>()
        urls.add("https://${Api.BASE_HOST}/")
        if (WafChallengeDetector.isTargetHost(targetHost, configuredBaseHost)) {
            urls.add("https://$targetHost/")
        }
        fun addIfTarget(rawUrl: String?) {
            if (rawUrl.isNullOrBlank()) return
            val uri = runCatching { URI.create(rawUrl) }.getOrNull() ?: return
            val scheme = uri.scheme?.lowercase() ?: return
            val host = uri.host ?: return
            if ((scheme == "http" || scheme == "https") &&
                WafChallengeDetector.isTargetHost(host, configuredBaseHost)
            ) {
                urls.add(rawUrl)
            }
        }
        addIfTarget(verifyUrl)
        addIfTarget(currentUrl)
        return urls.toList()
    }

    /**
     * 将 WebView 导出的 Cookie 头合并进 OkHttp 使用的 [CookieStore]。
     * 不会调用 removeAll()，原有未变更的论坛登录 Cookie 会完整保留。
     */
    fun mergeCookiesIntoStore(
        cookieStore: CookieStore,
        host: String,
        cookieHeaders: List<String>,
    ): Int {
        val merged = LinkedHashMap<String, Pair<String, String>>()
        for (header in cookieHeaders) {
            for ((name, value) in parseCookieHeader(header)) {
                merged[name.lowercase()] = name to value
            }
        }
        if (merged.isEmpty()) return 0

        val targetUri = URI.create("https://$host/")
        val domain = cookieDomainForHost(host)
        var syncedCount = 0

        for ((_, pair) in merged) {
            val (name, value) = pair
            val existingForHost = cookieStore.get(targetUri)
                .filter { it.name.equals(name, ignoreCase = true) }

            val alreadyExact = existingForHost.size == 1 &&
                existingForHost[0].let { existing ->
                    existing.value == value &&
                        existing.version == 0 &&
                        !existing.hasExpired() &&
                        (existing.path.isNullOrEmpty() || existing.path == "/")
                }
            if (alreadyExact) {
                syncedCount++
                continue
            }

            // 清理所有 URI 桶中同名的旧 Cookie，防止出现重复 acw_tc / cdn_sec_tc
            if (existingForHost.isNotEmpty()) {
                val allUris = ArrayList(cookieStore.urIs).apply { add(targetUri) }
                for (existing in existingForHost) {
                    for (storedUri in allUris) {
                        cookieStore.remove(storedUri, existing)
                    }
                }
            }

            val cookie = HttpCookie(name, value).apply {
                this.domain = domain
                this.path = "/"
                // 必须用 Netscape Version 0，否则 JavaNetCookieJar 会给值加双引号导致 WAF 拒绝
                this.version = 0
                this.maxAge = -1L
                this.discard = false
            }
            cookieStore.add(targetUri, cookie)
            syncedCount++
        }
        return syncedCount
    }

    /**
     * Fork：阿里云 ESA / Cloudflare 等边缘安全临时凭证 Cookie。
     * 这些 Cookie 仅在验证通过后从 WebView 同步到 OkHttp；反向同步（OkHttp -> WebView）时跳过，
     * 避免把已被拦截失效的旧 WAF Cookie 写回 WebView 污染新一轮验证会话。
     */
    private val wafEphemeralExactNames = setOf(
        "acw_tc",
        "acw_sc__v2",
        "acw_sc__v3",
        "cdn_sec_tc",
        "ssxmod_itna",
        "ssxmod_itna2",
        "tfstk",
        "cf_clearance",
        "__cf_bm",
    )

    private val wafEphemeralPrefixes = listOf(
        "acw_sc__",
        "esa_",
        "aliyun_waf_",
        "waf_",
    )

    fun isWafEphemeralCookie(name: String): Boolean {
        val lower = name.trim().lowercase()
        if (lower.isEmpty()) return false
        if (lower in wafEphemeralExactNames) return true
        return wafEphemeralPrefixes.any { lower.startsWith(it) }
    }

    internal fun buildWebViewCookieLine(cookie: HttpCookie, urlHost: String?): String {
        val path = cookie.path?.takeIf { it.isNotEmpty() } ?: "/"
        val domain = cookie.domain?.trim()?.takeIf { it.isNotEmpty() }
        val includeDomain = domain != null &&
            urlHost != null &&
            HttpCookie.domainMatches(domain, urlHost) &&
            domain.startsWith(".")
        return buildString {
            append(cookie.name)
            append('=')
            append(cookie.value)
            if (includeDomain) {
                append("; Domain=")
                append(domain)
            }
            append("; Path=")
            append(path)
        }
    }

    /** 将 OkHttp 中已有的站点登录 Cookie 预写入 WebView，跳过已失效的旧 WAF 临时 Cookie */
    fun syncStoreToWebView(cookieStore: CookieStore, targetUrls: List<String>) {
        val webCookieManager = runCatching { WebKitCookieManager.getInstance() }.getOrNull() ?: return
        webCookieManager.setAcceptCookie(true)
        for (url in targetUrls.distinct()) {
            val uri = runCatching { URI.create(url) }.getOrNull() ?: continue
            val cookies = cookieStore.get(uri)
            for (cookie in cookies) {
                if (cookie.hasExpired()) continue
                if (isWafEphemeralCookie(cookie.name)) continue
                val cookieLine = buildWebViewCookieLine(cookie, uri.host)
                webCookieManager.setCookie(url, cookieLine)
            }
        }
        webCookieManager.flush()
    }

    /** 将 WebView 验证后拿到的所有 Cookie（含 HttpOnly）同步回 OkHttp CookieStore */
    fun syncWebViewToStore(cookieStore: CookieStore, urls: List<String>, host: String): Int {
        val webCookieManager = runCatching { WebKitCookieManager.getInstance() }.getOrNull() ?: return 0
        webCookieManager.flush()
        val headers = urls.distinct().mapNotNull { url ->
            webCookieManager.getCookie(url)?.takeIf { it.isNotBlank() }
        }
        return mergeCookiesIntoStore(cookieStore, host, headers)
    }
}
