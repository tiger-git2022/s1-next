package me.ykrank.s1next.widget.waf

import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.lang.ref.WeakReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Fork（tiger-git2022）：协调全应用的安全验证弹窗（单飞去重 + 取消冷却 + 跨并发请求复用）。
 */
open class S1WafVerifier(
    private val clock: () -> Long = { SystemClock.elapsedRealtime() },
    private val cancelCooldownMs: Long = DEFAULT_CANCEL_COOLDOWN_MS,
    private val waitTimeoutMs: Long = DEFAULT_WAIT_TIMEOUT_MS,
    private val uiLauncher: ((verifyUrl: String, onLaunchFailed: () -> Unit) -> Unit)? = null,
) {
    enum class VerifyResult {
        PASSED,
        CANCELLED,
        NO_FOREGROUND_UI,
        TIMEOUT,
    }

    private class VerifySession {
        val latch = CountDownLatch(1)
        val result = AtomicReference<VerifyResult>(VerifyResult.CANCELLED)

        fun complete(verifyResult: VerifyResult) {
            result.set(verifyResult)
            latch.countDown()
        }
    }

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val topActivityRef = AtomicReference<WeakReference<Activity>?>(null)
    private val inFlightSession = AtomicReference<VerifySession?>(null)
    private val generationCounter = AtomicLong(0L)
    private val cancelCooldownUntilMs = AtomicLong(0L)

    val generation: Long
        get() = generationCounter.get()

    fun onActivityActive(activity: Activity) {
        if (activity is WafVerifyActivity) return
        topActivityRef.set(WeakReference(activity))
    }

    fun onActivityInactive(activity: Activity) {
        if (activity is WafVerifyActivity) return
        val current = topActivityRef.get()
        if (current?.get() === activity) {
            topActivityRef.compareAndSet(current, null)
        }
    }

    /** 用户手动下拉刷新或点击重试时清空取消冷却，允许立即再次弹出验证页 */
    fun clearCancelCooldown() {
        cancelCooldownUntilMs.set(0L)
    }

    fun requestVerification(
        verifyUrl: String,
        isCanceled: () -> Boolean = { false },
    ): VerifyResult {
        if (isCanceled()) return VerifyResult.CANCELLED

        val existing = inFlightSession.get()
        if (existing != null) {
            return awaitSession(existing, isCanceled)
        }

        if (clock() < cancelCooldownUntilMs.get()) {
            return VerifyResult.CANCELLED
        }

        val newSession = VerifySession()
        if (!inFlightSession.compareAndSet(null, newSession)) {
            val winner = inFlightSession.get() ?: return VerifyResult.CANCELLED
            return awaitSession(winner, isCanceled)
        }

        val onLaunchFailed = {
            if (inFlightSession.compareAndSet(newSession, null)) {
                newSession.complete(VerifyResult.NO_FOREGROUND_UI)
            }
        }

        val customLauncher = uiLauncher
        if (customLauncher != null) {
            try {
                customLauncher.invoke(verifyUrl, onLaunchFailed)
            } catch (_: Throwable) {
                onLaunchFailed()
                return VerifyResult.NO_FOREGROUND_UI
            }
        } else {
            val candidate = currentForegroundActivity()
            if (candidate == null) {
                onLaunchFailed()
                return VerifyResult.NO_FOREGROUND_UI
            }
            mainHandler.post {
                val active = currentForegroundActivity() ?: candidate.takeIf { !it.isFinishing && !it.isDestroyed }
                if (active == null) {
                    onLaunchFailed()
                    return@post
                }
                val launched = runCatching {
                    WafVerifyActivity.start(active, verifyUrl)
                }.isSuccess
                if (!launched) {
                    onLaunchFailed()
                }
            }
        }

        return awaitSession(newSession, isCanceled)
    }

    fun notifyCompleted(passed: Boolean) {
        if (passed) {
            generationCounter.incrementAndGet()
            cancelCooldownUntilMs.set(0L)
        } else {
            cancelCooldownUntilMs.set(clock() + cancelCooldownMs)
        }
        val session = inFlightSession.getAndSet(null)
        session?.complete(if (passed) VerifyResult.PASSED else VerifyResult.CANCELLED)
    }

    fun openManualVerification(context: Context, verifyUrl: String) {
        clearCancelCooldown()
        WafVerifyActivity.start(context, verifyUrl)
    }

    private fun currentForegroundActivity(): Activity? {
        return topActivityRef.get()?.get()?.takeIf { !it.isFinishing && !it.isDestroyed }
    }

    private fun awaitSession(
        session: VerifySession,
        isCanceled: () -> Boolean,
    ): VerifyResult {
        val deadline = clock() + waitTimeoutMs
        while (true) {
            if (isCanceled()) {
                return VerifyResult.CANCELLED
            }
            val remainingMs = deadline - clock()
            if (remainingMs <= 0L) {
                if (inFlightSession.compareAndSet(session, null)) {
                    session.complete(VerifyResult.TIMEOUT)
                }
                return VerifyResult.TIMEOUT
            }
            val waitSliceMs = minOf(POLL_SLICE_MS, remainingMs)
            try {
                if (session.latch.await(waitSliceMs, TimeUnit.MILLISECONDS)) {
                    return session.result.get()
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return VerifyResult.CANCELLED
            }
        }
    }

    companion object {
        const val DEFAULT_CANCEL_COOLDOWN_MS = 5_000L
        const val DEFAULT_WAIT_TIMEOUT_MS = 180_000L
        private const val POLL_SLICE_MS = 250L
    }
}
