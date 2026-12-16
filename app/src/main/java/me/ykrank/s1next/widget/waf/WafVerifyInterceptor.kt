package me.ykrank.s1next.widget.waf

import me.ykrank.s1next.widget.hostcheck.AppHostUrl
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response

/**
 * Fork（tiger-git2022）：
 * 1) 统一为论坛请求注入与验证 WebView 一致的 User-Agent，并为非 API 网页请求附加 mobile=no；
 * 2) 当响应被阿里云 ESA / WAF 拦截为人机验证页时，拉起应用内 WebView 由用户完成验证，
 *    同步 Cookie 后自动重试当前请求。
 */
internal class WafVerifyInterceptor internal constructor(
    private val isTargetHostFn: (okhttp3.HttpUrl) -> Boolean,
    private val verifyUrlBuilder: (okhttp3.HttpUrl) -> String,
    private val verifier: S1WafVerifier,
    private val userAgentProvider: WafUserAgentProvider,
    private val needVerifyMessage: String = DEFAULT_NEED_VERIFY_MESSAGE,
    private val verifyFailedMessage: String = DEFAULT_VERIFY_FAILED_MESSAGE,
) : Interceptor {

    constructor(
        host: AppHostUrl,
        verifier: S1WafVerifier,
        userAgentProvider: WafUserAgentProvider,
        needVerifyMessage: String = DEFAULT_NEED_VERIFY_MESSAGE,
        verifyFailedMessage: String = DEFAULT_VERIFY_FAILED_MESSAGE,
    ) : this(
        isTargetHostFn = { url -> WafChallengeDetector.isTargetHost(url, host) },
        verifyUrlBuilder = { url -> WafChallengeDetector.buildVerifyUrl(url, host) },
        verifier = verifier,
        userAgentProvider = userAgentProvider,
        needVerifyMessage = needVerifyMessage,
        verifyFailedMessage = verifyFailedMessage,
    )

    override fun intercept(chain: Interceptor.Chain): Response {
        val originalRequest = chain.request()
        val silent = !originalRequest.header(HEADER_SILENT_WAF).isNullOrBlank()
        if (!isTargetHostFn(originalRequest.url)) {
            val cleaned = if (silent) {
                originalRequest.newBuilder().removeHeader(HEADER_SILENT_WAF).build()
            } else {
                originalRequest
            }
            return chain.proceed(cleaned)
        }

        val preparedRequest = prepareForumRequest(originalRequest, userAgentProvider.getUserAgent())
        val genBefore = verifier.generation
        val response = chain.proceed(preparedRequest)
        if (!WafChallengeDetector.isWafChallenge(response)) {
            return response
        }

        response.close()
        if (chain.call().isCanceled()) {
            throw WafVerificationException(needVerifyMessage)
        }

        // 若该请求在途期间其他并发请求已完成验证，先用新 Cookie 直接重试一次
        if (verifier.generation > genBefore) {
            val retriedAfterPeer = chain.proceed(preparedRequest)
            if (!WafChallengeDetector.isWafChallenge(retriedAfterPeer)) {
                return retriedAfterPeer
            }
            retriedAfterPeer.close()
        }

        // 后台静默任务（如定时查私信、静默自动签到）不主动抢弹全屏验证页
        if (silent) {
            throw WafVerificationException(needVerifyMessage)
        }

        val verifyUrl = verifyUrlBuilder(preparedRequest.url)
        val result = verifier.requestVerification(verifyUrl) { chain.call().isCanceled() }
        if (result != S1WafVerifier.VerifyResult.PASSED) {
            throw WafVerificationException(needVerifyMessage)
        }

        val retried = chain.proceed(preparedRequest)
        if (WafChallengeDetector.isWafChallenge(retried)) {
            retried.close()
            throw WafVerificationException(verifyFailedMessage)
        }
        return retried
    }

    companion object {
        /** 内部标记头：标记后台静默请求，拦截器发网前会剥离，遇到 WAF 时不弹验证 UI */
        const val HEADER_SILENT_WAF = "X-S1-Waf-Silent"

        const val DEFAULT_NEED_VERIFY_MESSAGE = "论坛需要安全验证，请重试"
        const val DEFAULT_VERIFY_FAILED_MESSAGE = "安全验证尚未生效，请重试"

        private const val ACCEPT_API = "application/json, text/plain, */*"
        private const val ACCEPT_HTML =
            "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8"
        internal const val ACCEPT_IMAGE = "image/avif,image/webp,image/apng,image/*,*/*;q=0.8"
        internal const val ACCEPT_LANGUAGE = "zh-CN,zh;q=0.9,en;q=0.8"

        internal fun prepareForumRequest(request: Request, userAgent: String): Request {
            val builder = request.newBuilder()
            var changed = false
            if (request.header(HEADER_SILENT_WAF) != null) {
                builder.removeHeader(HEADER_SILENT_WAF)
                changed = true
            }
            if (request.header("User-Agent").isNullOrBlank()) {
                builder.header("User-Agent", userAgent)
                changed = true
            }
            if (request.header("Accept").isNullOrBlank()) {
                val isApi = request.url.encodedPath.lowercase().contains("/api/mobile/")
                builder.header("Accept", if (isApi) ACCEPT_API else ACCEPT_HTML)
                changed = true
            }
            if (request.header("Accept-Language").isNullOrBlank()) {
                builder.header("Accept-Language", ACCEPT_LANGUAGE)
                changed = true
            }
            if (request.header("Referer").isNullOrBlank()) {
                builder.header("Referer", "${request.url.scheme}://${request.url.host}/2b/")
                changed = true
            }
            if (WafChallengeDetector.shouldAppendDesktopParam(request.url)) {
                val desktopUrl = request.url.newBuilder()
                    .addQueryParameter("mobile", "no")
                    .build()
                builder.url(desktopUrl)
                changed = true
            }
            return if (changed) builder.build() else request
        }
    }
}

/**
 * Fork（tiger-git2022）：图片客户端对主站附件同样携带一致的 User-Agent 与常规浏览器头，但不主动弹验证页。
 */
internal class WafUserAgentInterceptor(
    private val host: AppHostUrl,
    private val userAgentProvider: WafUserAgentProvider,
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (!WafChallengeDetector.isTargetHost(request.url, host)) {
            return chain.proceed(request)
        }
        val builder = request.newBuilder()
        var changed = false
        if (request.header("User-Agent").isNullOrBlank()) {
            builder.header("User-Agent", userAgentProvider.getUserAgent())
            changed = true
        }
        if (request.header("Accept").isNullOrBlank()) {
            builder.header("Accept", WafVerifyInterceptor.ACCEPT_IMAGE)
            changed = true
        }
        if (request.header("Accept-Language").isNullOrBlank()) {
            builder.header("Accept-Language", WafVerifyInterceptor.ACCEPT_LANGUAGE)
            changed = true
        }
        if (request.header("Referer").isNullOrBlank()) {
            builder.header("Referer", "${request.url.scheme}://${request.url.host}/2b/")
            changed = true
        }
        return chain.proceed(if (changed) builder.build() else request)
    }
}
