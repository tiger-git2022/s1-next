package me.ykrank.s1next.widget.waf

import me.ykrank.s1next.data.api.Api
import me.ykrank.s1next.widget.hostcheck.AppHostUrl
import okhttp3.HttpUrl
import okhttp3.MediaType
import okhttp3.Response

/**
 * Fork（tiger-git2022）：识别 Stage1st 边缘安全（阿里云 ESA / WAF）返回的人机验证拦截页。
 */
object WafChallengeDetector {

    private const val MAX_PEEK_BYTES = 32L * 1024L

    private val challengeStatusCodes = setOf(403, 405, 503, 521)

    private val challengeMarkers = listOf(
        "initAliyunCaptcha",
        "AliyunCaptcha.js",
        "CF_APP_WAF",
        "waf_nc_h5",
        "阿里云ESA",
        "Alibaba Cloud ESA",
        "请完成以下操作，验证您是真人",
        "Please complete the operation to verify that you are a real person",
        "acw_sc__v2",
        "cf-turnstile",
        "challenge-platform",
    )

    private val staticFileExtensions = setOf(
        ".png", ".jpg", ".jpeg", ".gif", ".webp", ".svg", ".ico", ".bmp",
        ".css", ".js", ".woff", ".woff2", ".ttf", ".eot",
        ".zip", ".rar", ".7z", ".pdf", ".mp4", ".mp3", ".apk",
    )

    fun isTargetHost(url: HttpUrl, baseHostUrl: AppHostUrl): Boolean {
        return isTargetHost(url.host, baseHostUrl.baseHttpUrl?.host)
    }

    fun isTargetHost(host: String, configuredBaseHost: String?): Boolean {
        if (host in Api.HOST_LIST) return true
        if (host.equals(Api.BASE_HOST, ignoreCase = true) ||
            host.endsWith(".${Api.BASE_HOST}", ignoreCase = true)
        ) {
            // 仅拦截主站/论坛域名，不误伤 static / avatar / app 子域
            return host.equals(Api.BASE_HOST, ignoreCase = true) ||
                host.equals("www.${Api.BASE_HOST}", ignoreCase = true) ||
                host.equals("bbs.${Api.BASE_HOST}", ignoreCase = true) ||
                (configuredBaseHost != null && host.equals(configuredBaseHost, ignoreCase = true))
        }
        return configuredBaseHost != null && host.equals(configuredBaseHost, ignoreCase = true)
    }

    /**
     * OkHttp 使用与 WebView 一致的移动端 User-Agent 后，Discuz 网页抓取接口（非 /api/mobile/）
     * 可能按 UA 切到手机版模板；附加 mobile=no 强制返回客户端解析所需的桌面版 HTML。
     */
    fun shouldAppendDesktopParam(url: HttpUrl): Boolean {
        val path = url.encodedPath.lowercase()
        if (path.contains("/api/mobile/")) return false
        if (url.queryParameter("mobile") != null) return false
        if (staticFileExtensions.any { path.endsWith(it) }) return false
        return true
    }

    fun isWafChallenge(response: Response): Boolean {
        if (response.request.method.equals("HEAD", ignoreCase = true)) {
            return false
        }
        val contentType = response.body.contentType()
        val isHtml = isHtmlContentType(contentType)
        val tengineError = response.header("X-Tengine-Error")
        val cfMitigated = response.header("cf-mitigated")

        if (cfMitigated.equals("challenge", ignoreCase = true)) {
            return true
        }

        val suspiciousHeader = !tengineError.isNullOrBlank()
        val suspiciousStatus = response.code in challengeStatusCodes
        if (!isHtml && !suspiciousHeader && !suspiciousStatus) {
            return false
        }

        val bodyPreview = runCatching {
            response.peekBody(MAX_PEEK_BYTES).string()
        }.getOrNull().orEmpty()

        if (bodyPreview.isBlank()) {
            return false
        }
        if (isValidForumApiJson(bodyPreview)) {
            return false
        }
        if (isChallengeBody(bodyPreview)) {
            return true
        }
        if (suspiciousHeader && isHtml &&
            (tengineError!!.contains("denied", ignoreCase = true) ||
                tengineError.contains("security", ignoreCase = true))
        ) {
            return true
        }
        return false
    }

    fun isChallengeBody(body: String): Boolean {
        if (body.isBlank()) return false
        return challengeMarkers.any { marker -> body.contains(marker, ignoreCase = true) }
    }

    fun isValidForumApiJson(text: String): Boolean {
        val trimmed = text.trimStart()
        if (!trimmed.startsWith("{")) return false
        return trimmed.contains("\"Variables\"") ||
            trimmed.contains("\"Version\"") ||
            trimmed.contains("\"Message\"")
    }

    fun buildVerifyUrl(requestUrl: HttpUrl, baseHostUrl: AppHostUrl): String {
        val base = baseHostUrl.baseHttpUrl?.toString()
            ?: Api.parseBaseUrl(requestUrl)
        return buildVerifyUrl(base)
    }

    fun buildVerifyUrl(baseUrl: String): String {
        val normalized = if (baseUrl.endsWith("/")) baseUrl else "$baseUrl/"
        return "${normalized}api/mobile/index.php?module=forumindex&version=${Api.API_VERSION_DEFAULT}"
    }

    private fun isHtmlContentType(mediaType: MediaType?): Boolean {
        if (mediaType == null) return false
        return mediaType.type.equals("text", ignoreCase = true) &&
            mediaType.subtype.equals("html", ignoreCase = true)
    }
}
