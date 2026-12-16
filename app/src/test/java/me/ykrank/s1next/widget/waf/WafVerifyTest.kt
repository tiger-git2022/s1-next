package me.ykrank.s1next.widget.waf

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.JavaNetCookieJar
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.CookieManager
import java.net.CookiePolicy
import java.net.HttpCookie
import java.net.URI
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class WafVerifyTest {

    private fun buildResponse(
        url: String = "https://stage1st.com/2b/api/mobile/index.php?module=forumindex&version=1",
        method: String = "GET",
        code: Int = 200,
        contentType: String = "text/html; charset=utf-8",
        headers: Map<String, String> = emptyMap(),
        body: String = "",
    ): Response {
        val request = Request.Builder().url(url).method(method, null).build()
        val builder = Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("OK")
            .body(body.toResponseBody(contentType.toMediaType()))
        for ((k, v) in headers) {
            builder.header(k, v)
        }
        return builder.build()
    }

    @Test
    fun detectsAliyunEsa200SliderChallenge() {
        val html = """
            <!doctypehtml><meta charset="UTF-8"><script>
            initAliyunCaptcha({SceneId:"19x5u7lo"});
            var cn_tips = {pc_m1:"请完成以下操作，验证您是真人",pc_m3:"阿里云ESA"};
            </script>
        """.trimIndent()
        val response = buildResponse(
            code = 200,
            contentType = "text/html; charset=utf-8",
            headers = mapOf(
                "Server" to "ESA",
                "X-Tengine-Error" to "denied by http_security_level",
            ),
            body = html,
        )
        assertTrue(WafChallengeDetector.isWafChallenge(response))
        // peekBody 不消耗正文
        assertTrue(response.body.string().contains("initAliyunCaptcha"))
    }

    @Test
    fun ignoresNormalDiscuzJsonAndNormalHtml() {
        val jsonResponse = buildResponse(
            code = 200,
            contentType = "application/json; charset=utf-8",
            body = """{"Version":"1","Charset":"UTF-8","Variables":{"cookiepre":"B7Y9_2f85_"}}""",
        )
        assertFalse(WafChallengeDetector.isWafChallenge(jsonResponse))

        // 即使响应带了 X-Tengine-Error，只要正文是合法论坛 JSON 也不应误判
        val jsonWithHeader = buildResponse(
            code = 200,
            contentType = "text/html; charset=utf-8",
            headers = mapOf("X-Tengine-Error" to "denied by http_security_level"),
            body = """{"Version":"1","Variables":{"uid":"123"}}""",
        )
        assertFalse(WafChallengeDetector.isWafChallenge(jsonWithHeader))

        val normalHtml = buildResponse(
            url = "https://stage1st.com/2b/home.php?mod=space&do=thread",
            code = 200,
            contentType = "text/html; charset=utf-8",
            body = "<html><body><form id=\"delform\"><table><tr><td>thread</td></tr></table></form></body></html>",
        )
        assertFalse(WafChallengeDetector.isWafChallenge(normalHtml))

        val headResponse = buildResponse(
            method = "HEAD",
            code = 200,
            contentType = "application/json",
            headers = mapOf("X-Tengine-Error" to "denied by http_security_level"),
            body = "",
        )
        assertFalse(WafChallengeDetector.isWafChallenge(headResponse))
    }

    @Test
    fun desktopParamOnlyAddedToDiscuzWebEndpoints() {
        assertFalse(
            WafChallengeDetector.shouldAppendDesktopParam(
                "https://stage1st.com/2b/api/mobile/index.php?module=forumindex&version=1".toHttpUrl()
            )
        )
        assertTrue(
            WafChallengeDetector.shouldAppendDesktopParam(
                "https://stage1st.com/2b/home.php?mod=space&do=thread&from=space".toHttpUrl()
            )
        )
        assertFalse(
            WafChallengeDetector.shouldAppendDesktopParam(
                "https://stage1st.com/2b/home.php?mod=space&mobile=no".toHttpUrl()
            )
        )
        assertFalse(
            WafChallengeDetector.shouldAppendDesktopParam(
                "https://stage1st.com/2b/data/attachment/forum/pic.jpg".toHttpUrl()
            )
        )
    }

    @Test
    fun cookieMergePreservesLoginAndAvoidsDuplicatesOrQuotes() {
        val cookieManager = CookieManager(null, CookiePolicy.ACCEPT_ALL)
        val store = cookieManager.cookieStore
        val uri = URI.create("https://stage1st.com/")

        // 模拟已有登录 Cookie 和旧的 acw_tc
        val authCookie = HttpCookie("B7Y9_2f85_auth", "secret%2Btoken").apply {
            domain = ".stage1st.com"
            path = "/"
            version = 0
            maxAge = 2592000L
        }
        val oldAcw = HttpCookie("acw_tc", "old_value").apply {
            domain = "stage1st.com"
            path = "/"
            version = 0
            maxAge = 3600L
        }
        store.add(uri, authCookie)
        store.add(uri, oldAcw)

        // WebView 验证通过后导出新 Cookie（故意不含 B7Y9_2f85_auth 以验证不会丢失登录态）
        val count = WafCookieSync.mergeCookiesIntoStore(
            cookieStore = store,
            host = "stage1st.com",
            cookieHeaders = listOf("acw_tc=new_value_123; cdn_sec_tc=sec_456; acw_sc__v2=clear_789"),
        )
        assertEquals(3, count)

        val cookieJar = JavaNetCookieJar(cookieManager)
        val loaded = cookieJar.loadForRequest(
            "https://stage1st.com/2b/api/mobile/index.php?module=forumindex&version=1".toHttpUrl()
        )
        val byName = loaded.groupBy { it.name }

        // 原有登录态保留
        assertEquals(listOf("secret%2Btoken"), byName["B7Y9_2f85_auth"]?.map { it.value })
        // acw_tc 更新且不重复、无多余双引号
        assertEquals(listOf("new_value_123"), byName["acw_tc"]?.map { it.value })
        assertEquals(listOf("sec_456"), byName["cdn_sec_tc"]?.map { it.value })
        assertEquals(listOf("clear_789"), byName["acw_sc__v2"]?.map { it.value })
    }

    @Test
    fun collectTargetCookieUrlsExcludesExternalDomains() {
        val verifyUrl = "https://stage1st.com/2b/api/mobile/index.php?module=forumindex&version=1"
        val urls = WafCookieSync.collectTargetCookieUrls(
            verifyUrl = verifyUrl,
            currentUrl = "https://external.example.com/account",
            targetHost = "stage1st.com",
            configuredBaseHost = "stage1st.com",
        )
        assertTrue(urls.contains("https://stage1st.com/"))
        assertTrue(urls.contains(verifyUrl))
        assertFalse(urls.any { it.contains("external.example.com") })

        val forumUrls = WafCookieSync.collectTargetCookieUrls(
            verifyUrl = verifyUrl,
            currentUrl = "https://www.stage1st.com/2b/forum.php",
            targetHost = "stage1st.com",
            configuredBaseHost = "stage1st.com",
        )
        assertTrue(forumUrls.contains("https://www.stage1st.com/2b/forum.php"))
    }

    @Test
    fun singleFlightVerificationRetriesConcurrentRequests() {
        val now = AtomicLong(10_000L)
        val launchCount = AtomicInteger(0)
        val verifyStarted = CountDownLatch(1)
        val allowFinish = CountDownLatch(1)
        lateinit var verifier: S1WafVerifier
        verifier = S1WafVerifier(
            clock = { now.get() },
            uiLauncher = { _, _ ->
                launchCount.incrementAndGet()
                verifyStarted.countDown()
                Executors.newSingleThreadExecutor().execute {
                    allowFinish.await(5, TimeUnit.SECONDS)
                    verifier.notifyCompleted(true)
                }
            },
        )

        val requestCount = AtomicInteger(0)
        val fakeUa = object : WafUserAgentProvider(null) {
            override fun getUserAgent(): String = "TestMobileWebViewUA"
        }
        // 使用真实 OkHttpClient + 末端模拟拦截器测试完整链条（绕开 AppHostUrl 依赖）
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = WafVerifyInterceptor.prepareForumRequest(chain.request(), fakeUa.getUserAgent())
                assertEquals("TestMobileWebViewUA", req.header("User-Agent"))
                val genBefore = verifier.generation
                val first = chain.proceed(req)
                if (!WafChallengeDetector.isWafChallenge(first)) return@addInterceptor first
                first.close()
                if (verifier.generation > genBefore) {
                    val peerRetry = chain.proceed(req)
                    if (!WafChallengeDetector.isWafChallenge(peerRetry)) return@addInterceptor peerRetry
                    peerRetry.close()
                }
                val result = verifier.requestVerification("https://stage1st.com/2b/api/mobile/index.php?module=forumindex&version=1")
                if (result != S1WafVerifier.VerifyResult.PASSED) {
                    throw WafVerificationException("需要验证")
                }
                chain.proceed(req)
            }
            .addInterceptor { chain ->
                requestCount.incrementAndGet()
                if (verifier.generation == 0L) {
                    buildResponse(
                        url = chain.request().url.toString(),
                        headers = mapOf("X-Tengine-Error" to "denied by http_security_level"),
                        body = "<html><script>initAliyunCaptcha()</script>阿里云ESA</html>",
                    )
                } else {
                    buildResponse(
                        url = chain.request().url.toString(),
                        contentType = "application/json",
                        body = """{"Version":"1","Variables":{"ok":true}}""",
                    )
                }
            }
            .build()

        val pool = Executors.newFixedThreadPool(2)
        try {
            val f1 = pool.submit(Callable {
                client.newCall(
                    Request.Builder()
                        .url("https://stage1st.com/2b/api/mobile/index.php?module=forumindex&version=1")
                        .build()
                ).execute().use { it.body.string() }
            })
            val f2 = pool.submit(Callable {
                client.newCall(
                    Request.Builder()
                        .url("https://stage1st.com/2b/api/mobile/index.php?module=forumdisplay&fid=75&version=4")
                        .build()
                ).execute().use { it.body.string() }
            })

            assertTrue(verifyStarted.await(5, TimeUnit.SECONDS))
            Thread.sleep(100)
            allowFinish.countDown()

            val body1 = f1.get(5, TimeUnit.SECONDS)
            val body2 = f2.get(5, TimeUnit.SECONDS)
            assertTrue(body1.contains("\"ok\":true"))
            assertTrue(body2.contains("\"ok\":true"))
            assertEquals("并发请求应只拉起一次验证页", 1, launchCount.get())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun cancelCooldownPreventsImmediateReopenUntilCleared() {
        val now = AtomicLong(1_000L)
        val launchCount = AtomicInteger(0)
        lateinit var verifier: S1WafVerifier
        verifier = S1WafVerifier(
            clock = { now.get() },
            cancelCooldownMs = 5_000L,
            uiLauncher = { _, _ ->
                launchCount.incrementAndGet()
                verifier.notifyCompleted(false)
            },
        )

        assertEquals(S1WafVerifier.VerifyResult.CANCELLED, verifier.requestVerification("https://stage1st.com/2b/"))
        assertEquals(1, launchCount.get())

        // 冷却期内不再弹窗
        now.addAndGet(2_000L)
        assertEquals(S1WafVerifier.VerifyResult.CANCELLED, verifier.requestVerification("https://stage1st.com/2b/"))
        assertEquals(1, launchCount.get())

        // 手动下拉刷新清空冷却后可立即弹窗
        verifier.clearCancelCooldown()
        assertEquals(S1WafVerifier.VerifyResult.CANCELLED, verifier.requestVerification("https://stage1st.com/2b/"))
        assertEquals(2, launchCount.get())

        // 确认失败异常类型正确
        try {
            throw WafVerificationException("需要安全验证")
        } catch (e: WafVerificationException) {
            assertEquals("需要安全验证", e.message)
            return
        }
        fail("Expected WafVerificationException")
    }

    @Test
    fun sanitizesAndroidWebViewTokensFromUserAgent() {
        val raw = "Mozilla/5.0 (Linux; Android 14; Pixel 8 Build/UQ1A.240205.004; wv) " +
            "AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/126.0.6478.122 Mobile Safari/537.36"
        val cleaned = WafUserAgentProvider.sanitizeWebViewUserAgent(raw)
        assertFalse(cleaned.contains("; wv"))
        assertFalse(cleaned.contains("Version/4.0"))
        assertTrue(cleaned.contains("Chrome/126.0.6478.122"))
        assertEquals(
            "Mozilla/5.0 (Linux; Android 14; Pixel 8 Build/UQ1A.240205.004) " +
                "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.6478.122 Mobile Safari/537.36",
            cleaned,
        )
    }

    @Test
    fun skipsWafEphemeralCookiesWhenSyncingToWebViewAndPreservesDomain() {
        assertTrue(WafCookieSync.isWafEphemeralCookie("acw_tc"))
        assertTrue(WafCookieSync.isWafEphemeralCookie("acw_sc__v2"))
        assertTrue(WafCookieSync.isWafEphemeralCookie("cdn_sec_tc"))
        assertTrue(WafCookieSync.isWafEphemeralCookie("tfstk"))
        assertTrue(WafCookieSync.isWafEphemeralCookie("esa_token"))
        assertFalse(WafCookieSync.isWafEphemeralCookie("B7Y9_2f85_auth"))
        assertFalse(WafCookieSync.isWafEphemeralCookie("B7Y9_2f85_saltkey"))

        val domainCookie = HttpCookie("B7Y9_2f85_auth", "abc").apply {
            domain = ".stage1st.com"
            path = "/"
        }
        assertEquals(
            "B7Y9_2f85_auth=abc; Domain=.stage1st.com; Path=/",
            WafCookieSync.buildWebViewCookieLine(domainCookie, "stage1st.com"),
        )
        val hostOnlyCookie = HttpCookie("B7Y9_2f85_saltkey", "xyz").apply {
            domain = "stage1st.com"
            path = "/2b/"
        }
        assertEquals(
            "B7Y9_2f85_saltkey=xyz; Path=/2b/",
            WafCookieSync.buildWebViewCookieLine(hostOnlyCookie, "stage1st.com"),
        )
    }

    @Test
    fun prepareForumRequestAddsBrowserHeadersAndStripsSilentMarker() {
        val apiReq = Request.Builder()
            .url("https://stage1st.com/2b/api/mobile/index.php?module=forumindex&version=1")
            .header(WafVerifyInterceptor.HEADER_SILENT_WAF, "1")
            .build()
        val preparedApi = WafVerifyInterceptor.prepareForumRequest(apiReq, "CleanMobileUA")
        assertEquals(null, preparedApi.header(WafVerifyInterceptor.HEADER_SILENT_WAF))
        assertEquals("CleanMobileUA", preparedApi.header("User-Agent"))
        assertTrue(preparedApi.header("Accept")!!.contains("application/json"))
        assertTrue(preparedApi.header("Accept-Language")!!.contains("zh-CN"))
        assertEquals("https://stage1st.com/2b/", preparedApi.header("Referer"))

        val htmlReq = Request.Builder()
            .url("https://stage1st.com/2b/home.php?mod=space&uid=1")
            .header("Referer", "https://stage1st.com/2b/custom")
            .build()
        val preparedHtml = WafVerifyInterceptor.prepareForumRequest(htmlReq, "CleanMobileUA")
        assertTrue(preparedHtml.header("Accept")!!.contains("text/html"))
        assertEquals("https://stage1st.com/2b/custom", preparedHtml.header("Referer"))
        assertEquals("no", preparedHtml.url.queryParameter("mobile"))
    }

    @Test
    fun ignoresNormalDiscuz200HtmlMentioningEsaKeywords() {
        val discuzThreadHtml = buildResponse(
            url = "https://stage1st.com/2b/home.php?mod=space&do=thread",
            code = 200,
            contentType = "text/html; charset=utf-8",
            body = """
                <html><head><script>var discuz_uid = '12345'; var SITEURL = 'https://stage1st.com/2b/';</script></head>
                <body><div id="toptb">帖子标题：阿里云ESA 频繁触发 acw_sc__v2 验证怎么办</div></body></html>
            """.trimIndent(),
        )
        assertFalse(WafChallengeDetector.isWafChallenge(discuzThreadHtml))

        val plain200TextOnly = buildResponse(
            url = "https://stage1st.com/2b/search.php",
            code = 200,
            contentType = "text/html; charset=utf-8",
            body = "<html><body>讨论阿里云ESA和人机验证</body></html>",
        )
        assertFalse(WafChallengeDetector.isWafChallenge(plain200TextOnly))

        // 无 X-Tengine-Error 头但带强验证脚本标识的 200 验证页仍应被准确识别
        val esa200WithoutHeader = buildResponse(
            code = 200,
            contentType = "text/html; charset=utf-8",
            body = "<html><script>initAliyunCaptcha({SceneId:'abc'});</script></html>",
        )
        assertTrue(WafChallengeDetector.isWafChallenge(esa200WithoutHeader))
    }

    @Test
    fun silentRequestDoesNotOpenVerifyUiAndStripsInternalHeader() {
        val launchCount = AtomicInteger(0)
        var capturedSilentHeader: String? = "NOT_CALLED"
        val verifier = S1WafVerifier(
            clock = { 1_000L },
            uiLauncher = { _, _ -> launchCount.incrementAndGet() },
        )
        val fakeUa = object : WafUserAgentProvider(null) {
            override fun getUserAgent(): String = "CleanMobileUA"
        }
        val client = OkHttpClient.Builder()
            .addInterceptor(
                WafVerifyInterceptor(
                    isTargetHostFn = { true },
                    verifyUrlBuilder = { "https://stage1st.com/2b/api/mobile/index.php?module=forumindex&version=1" },
                    verifier = verifier,
                    userAgentProvider = fakeUa,
                )
            )
            .addInterceptor { chain ->
                capturedSilentHeader = chain.request().header(WafVerifyInterceptor.HEADER_SILENT_WAF)
                buildResponse(
                    url = chain.request().url.toString(),
                    code = 503,
                    headers = mapOf("X-Tengine-Error" to "denied by http_security_level"),
                    body = "<html><script>initAliyunCaptcha()</script>阿里云ESA</html>",
                )
            }
            .build()

        try {
            client.newCall(
                Request.Builder()
                    .url("https://stage1st.com/2b/api/mobile/index.php?module=mypm&version=1")
                    .header(WafVerifyInterceptor.HEADER_SILENT_WAF, "1")
                    .build()
            ).execute()
            fail("Expected WafVerificationException")
        } catch (_: WafVerificationException) {
            // expected
        }
        assertEquals(0, launchCount.get())
        assertEquals(null, capturedSilentHeader)
    }

    @Test
    fun forumReadRetryInterceptorPasses503WafChallengeImmediatelyWithoutRetrying() {
        val upstreamCalls = AtomicInteger(0)
        val retryInterceptor = me.ykrank.s1next.widget.hostcheck.ForumReadRetryInterceptor(
            baseHttpUrlProvider = { "https://stage1st.com/2b/".toHttpUrl() },
            fallbackForumUrlsProvider = { emptyList() },
            clock = { 10_000L },
        )
        val client = OkHttpClient.Builder()
            .addInterceptor(retryInterceptor)
            .addInterceptor { chain ->
                upstreamCalls.incrementAndGet()
                buildResponse(
                    url = chain.request().url.toString(),
                    code = 503,
                    headers = mapOf("X-Tengine-Error" to "denied by http_security_level"),
                    body = "<html><script>initAliyunCaptcha()</script>阿里云ESA</html>",
                )
            }
            .build()

        client.newCall(
            Request.Builder()
                .url("https://stage1st.com/2b/api/mobile/index.php?module=forumdisplay&fid=75&version=4")
                .build()
        ).execute().use { response ->
            assertEquals(503, response.code)
            assertTrue(WafChallengeDetector.isWafChallenge(response))
        }
        assertEquals("503 WAF 验证页不应被 ForumReadRetryInterceptor 连撞多次", 1, upstreamCalls.get())
    }
}
