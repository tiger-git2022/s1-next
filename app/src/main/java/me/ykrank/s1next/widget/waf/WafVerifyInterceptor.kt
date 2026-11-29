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
internal class WafVerifyInterceptor(
    private val host: AppHostUrl,
    private val verifier: S1WafVerifier,
    private val userAgentProvider: WafUserAgentProvider,
    private val needVerifyMessage: String = DEFAULT_NEED_VERIFY_MESSAGE,
    private val verifyFailedMessage: String = DEFAULT_VERIFY_FAILED_MESSAGE,
) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val originalRequest = chain.request()
        if (!WafChallengeDetector.isTargetHost(originalRequest.url, host)) {
            return chain.proceed(originalRequest)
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

        val verifyUrl = WafChallengeDetector.buildVerifyUrl(preparedRequest.url, host)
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
        const val DEFAULT_NEED_VERIFY_MESSAGE = "论坛需要安全验证，请重试"
        const val DEFAULT_VERIFY_FAILED_MESSAGE = "安全验证尚未生效，请重试"

        internal fun prepareForumRequest(request: Request, userAgent: String): Request {
            val builder = request.newBuilder()
            var changed = false
            if (request.header("User-Agent").isNullOrBlank()) {
                builder.header("User-Agent", userAgent)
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
 * Fork（tiger-git2022）：图片客户端对主站附件同样携带一致的 User-Agent，但不主动弹验证页。
 */
internal class WafUserAgentInterceptor(
    private val host: AppHostUrl,
    private val userAgentProvider: WafUserAgentProvider,
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (!WafChallengeDetector.isTargetHost(request.url, host) ||
            !request.header("User-Agent").isNullOrBlank()
        ) {
            return chain.proceed(request)
        }
        return chain.proceed(
            request.newBuilder()
                .header("User-Agent", userAgentProvider.getUserAgent())
                .build()
        )
    }
}
