package me.ykrank.s1next.util

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.text.format.Formatter
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.FileProvider
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.ykrank.s1next.BuildConfig
import me.ykrank.s1next.R
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Fork: Check the self-use release and download its APK in-app with slow-proxy fallback. */
object ForkUpdate {
    private const val PROXY_ORIGIN = "https://gh.19890704.xyz"
    private const val PROXY_GITHUB_PREFIX = "$PROXY_ORIGIN/github/"
    private const val RELEASE_ROOT = "https://github.com/tiger-git2022/s1-next/releases/"
    private const val PROXY_RELEASE_ROOT = "${PROXY_GITHUB_PREFIX}tiger-git2022/s1-next/releases/"
    private const val RELEASES_URL = RELEASE_ROOT + "latest"
    private const val UPDATE_JSON_URL = "$RELEASES_URL/download/update.json"
    private const val PROXY_UPDATE_JSON_URL = "${PROXY_RELEASE_ROOT}latest/download/update.json"
    private const val APK_MIME = "application/vnd.android.package-archive"
    private const val PREFS = "fork_update"
    private const val VERSION_CODE = "version_code"
    private const val APK_NAME = "apk_name"

    private const val PROXY_MIN_SPEED_BYTES_PER_SEC = 200L * 1024
    private const val PROXY_SLOW_WARMUP_SECONDS = 8
    private const val SPEED_WINDOW_SECONDS = 5
    private const val DIRECT_PROBE_TIMEOUT_SECONDS = 10L

    private val downloadScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val normalClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }
    private val directProbeClient by lazy {
        normalClient.newBuilder()
            .connectTimeout(DIRECT_PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(DIRECT_PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
    }

    private sealed interface DownloadState {
        data object Idle : DownloadState
        data class Running(val versionCode: Long, val bytes: Long, val total: Long) : DownloadState
        data class Completed(val versionCode: Long, val apk: File) : DownloadState
        data class Failed(val versionCode: Long, val message: String) : DownloadState
    }

    private val downloadState = MutableStateFlow<DownloadState>(DownloadState.Idle)
    private var downloadJob: Job? = null

    val enabled: Boolean get() = BuildConfig.BUILD_TYPE == "custom"

    private data class Release(val tag: String, val notes: String, val versionCode: Long, val apkUrl: String?)

    internal fun toDirectGithubUrl(url: String): String? =
        if (url.startsWith(PROXY_GITHUB_PREFIX)) {
            "https://github.com/" + url.removePrefix(PROXY_GITHUB_PREFIX)
        } else {
            null
        }

    internal fun shouldAbortSlowProxy(seconds: Int, speedBytesPerSec: Long): Boolean =
        seconds >= PROXY_SLOW_WARMUP_SECONDS && speedBytesPerSec < PROXY_MIN_SPEED_BYTES_PER_SEC

    private class ProxySlowException(speed: Long) : IOException("Proxy download too slow ($speed B/s)")

    fun currentVersionName(context: Context): String =
        context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()

    private fun currentVersionCode(context: Context): Long {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode
        else @Suppress("DEPRECATION") info.versionCode.toLong()
    }

    suspend fun check(activity: FragmentActivity) {
        val currentCode = currentVersionCode(activity)
        val activeState = downloadState.value
        if (activeState is DownloadState.Running && activeState.versionCode > currentCode) {
            observeDownload(activity)
            return
        }
        val readyApk = findDownloadedApk(activity, currentCode)
        if (readyApk != null) {
            val uri = apkUri(activity, readyApk)
            if (uri != null) {
                showInstall(activity, uri)
                return
            }
        }
        Toast.makeText(activity, R.string.fork_update_checking, Toast.LENGTH_SHORT).show()
        val release = withContext(Dispatchers.IO) { runCatching { fetch() } }.getOrElse {
            AlertDialog.Builder(activity)
                .setTitle(R.string.fork_update_failed)
                .setMessage(activity.getString(R.string.fork_update_failed_message, it.message ?: it.javaClass.simpleName))
                .setPositiveButton(R.string.fork_update_open_releases) { _, _ -> openReleasePage(activity) }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
            return
        }
        if (release.versionCode <= currentCode) {
            Toast.makeText(activity, activity.getString(R.string.fork_update_latest, "v" + currentVersionName(activity)),
                Toast.LENGTH_SHORT).show()
            return
        }
        val canDownload = release.apkUrl != null
        AlertDialog.Builder(activity)
            .setTitle(activity.getString(R.string.fork_update_found, release.tag, "v" + currentVersionName(activity)))
            .setMessage(release.notes.ifBlank { activity.getString(R.string.fork_update_no_notes) })
            .setPositiveButton(if (canDownload) R.string.fork_update_download else R.string.fork_update_open_releases) { _, _ ->
                val url = release.apkUrl
                if (url != null) {
                    startDownload(activity.applicationContext, release.versionCode, url)
                    activity.lifecycleScope.launch { observeDownload(activity) }
                } else {
                    openReleasePage(activity)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun startDownload(appContext: Context, versionCode: Long, apkUrl: String) {
        if (downloadJob?.isActive == true) return
        val dir = File(appContext.cacheDir, "updates").apply { mkdirs() }
        val fileName = "s1next-$versionCode.apk"
        val target = File(dir, fileName)
        if (target.isFile && target.length() > 0) {
            saveDownloadedMeta(appContext, versionCode, fileName)
            downloadState.value = DownloadState.Completed(versionCode, target)
            return
        }
        dir.listFiles()?.forEach { it.delete() }
        val partial = File(dir, "$fileName.part")
        downloadState.value = DownloadState.Running(versionCode, 0L, -1L)

        downloadJob = downloadScope.launch {
            try {
                downloadApkToFile(apkUrl, partial, versionCode)
                ensureActive()
                if (!partial.renameTo(target)) throw IOException("无法保存安装包")
                saveDownloadedMeta(appContext, versionCode, fileName)
                downloadState.value = DownloadState.Completed(versionCode, target)
            } catch (e: CancellationException) {
                partial.delete()
                downloadState.value = DownloadState.Idle
                throw e
            } catch (e: Exception) {
                partial.delete()
                downloadState.value = DownloadState.Failed(versionCode, e.message ?: e.javaClass.simpleName)
            }
        }
    }

    private suspend fun downloadApkToFile(apkUrl: String, partial: File, versionCode: Long) {
        val directUrl = toDirectGithubUrl(apkUrl)
        if (directUrl == null) {
            downloadFrom(apkUrl, partial, versionCode, abortIfSlowProxy = false, directProbe = false)
            return
        }
        try {
            downloadFrom(apkUrl, partial, versionCode, abortIfSlowProxy = true, directProbe = false)
        } catch (e: CancellationException) {
            throw e
        } catch (_: ProxySlowException) {
            // Keep already-downloaded bytes and resume from GitHub directly; if GitHub is unreachable (no VPN),
            // return to the proxy without the slow-proxy speed floor so the download still finishes.
            try {
                downloadFrom(directUrl, partial, versionCode, abortIfSlowProxy = false, directProbe = true)
            } catch (directError: CancellationException) {
                throw directError
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                downloadFrom(apkUrl, partial, versionCode, abortIfSlowProxy = false, directProbe = false)
            }
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            partial.delete()
            downloadState.value = DownloadState.Running(versionCode, 0L, -1L)
            downloadFrom(directUrl, partial, versionCode, abortIfSlowProxy = false, directProbe = false)
        }
    }

    private suspend fun downloadFrom(
        url: String,
        partial: File,
        versionCode: Long,
        abortIfSlowProxy: Boolean,
        directProbe: Boolean,
    ) {
        var retriedAfterRangeError = false
        while (true) {
            val saved = if (partial.isFile) partial.length() else 0L
            val retryFromStart = downloadOnce(
                url = url,
                partial = partial,
                saved = saved,
                versionCode = versionCode,
                abortIfSlowProxy = abortIfSlowProxy,
                directProbe = directProbe,
            )
            if (!retryFromStart) return
            if (retriedAfterRangeError) throw IOException("HTTP 416")
            retriedAfterRangeError = true
            partial.delete()
            downloadState.value = DownloadState.Running(versionCode, 0L, -1L)
        }
    }

    private suspend fun downloadOnce(
        url: String,
        partial: File,
        saved: Long,
        versionCode: Long,
        abortIfSlowProxy: Boolean,
        directProbe: Boolean,
    ): Boolean = coroutineScope {
        val client = if (directProbe) directProbeClient else normalClient
        val request = Request.Builder()
            .url(url)
            .apply {
                if (saved > 0) header("Range", "bytes=$saved-")
            }
            .build()
        val call = client.newCall(request)
        val bytesThisAttempt = AtomicLong(0L)
        val abortedForSlowProxy = AtomicBoolean(false)
        val slowAbortSpeed = AtomicLong(0L)
        val cancelHandle = coroutineContext.job.invokeOnCompletion { cause ->
            if (cause != null) call.cancel()
        }
        val slowWatchdog = if (abortIfSlowProxy) {
            launch {
                val samples = ArrayDeque<Long>()
                var seconds = 0
                while (true) {
                    delay(1_000L)
                    seconds++
                    samples.addLast(bytesThisAttempt.get())
                    if (samples.size > SPEED_WINDOW_SECONDS + 1) samples.removeFirst()
                    if (samples.size <= SPEED_WINDOW_SECONDS) continue
                    val speed = (samples.last() - samples.first()) / SPEED_WINDOW_SECONDS
                    if (shouldAbortSlowProxy(seconds, speed)) {
                        slowAbortSpeed.set(speed)
                        abortedForSlowProxy.set(true)
                        call.cancel()
                        break
                    }
                }
            }
        } else {
            null
        }

        try {
            call.execute().use { response ->
                if (response.code == 416 && saved > 0) return@coroutineScope true
                val append = saved > 0 && response.code == 206
                if (response.code != 200 && !append) throw IOException("HTTP ${response.code}")
                val startOffset = if (append) saved else 0L
                val body = response.body
                val contentLength = body.contentLength()
                val totalLength = if (contentLength > 0) startOffset + contentLength else -1L
                var lastReportMs = 0L
                body.byteStream().use { input ->
                    FileOutputStream(partial, append).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            ensureActive()
                            if (abortedForSlowProxy.get()) throw ProxySlowException(slowAbortSpeed.get())
                            val read = input.read(buffer)
                            if (read < 0) break
                            output.write(buffer, 0, read)
                            val received = bytesThisAttempt.addAndGet(read.toLong())
                            val now = System.currentTimeMillis()
                            if (now - lastReportMs >= 200L || (contentLength > 0 && received == contentLength)) {
                                lastReportMs = now
                                downloadState.value = DownloadState.Running(
                                    versionCode = versionCode,
                                    bytes = startOffset + received,
                                    total = totalLength,
                                )
                            }
                        }
                    }
                }
                if (contentLength > 0 && bytesThisAttempt.get() != contentLength) {
                    if (abortedForSlowProxy.get()) throw ProxySlowException(slowAbortSpeed.get())
                    throw IOException("Incomplete download (${bytesThisAttempt.get()} / $contentLength)")
                }
            }
            false
        } catch (e: IOException) {
            ensureActive()
            if (abortedForSlowProxy.get()) throw ProxySlowException(slowAbortSpeed.get())
            throw e
        } finally {
            slowWatchdog?.cancel()
            cancelHandle.dispose()
        }
    }

    private suspend fun observeDownload(activity: FragmentActivity) {
        val padding = (24 * activity.resources.displayMetrics.density).toInt()
        val progress = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            isIndeterminate = true
        }
        val status = TextView(activity)
        val panel = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding, padding, 0)
            addView(progress, LinearLayout.LayoutParams(-1, -2))
            addView(status)
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.fork_update_downloading)
            .setView(panel)
            .setNegativeButton(R.string.fork_update_background, null)
            .setNeutralButton(R.string.fork_update_cancel_download) { _, _ -> cancelDownload(activity) }
            .show()
        try {
            while (dialog.isShowing) {
                when (val state = downloadState.value) {
                    is DownloadState.Completed -> {
                        dialog.dismiss()
                        val uri = apkUri(activity, state.apk)
                        if (uri != null) showInstall(activity, uri) else showDownloadError(activity, "")
                        return
                    }
                    is DownloadState.Failed -> {
                        dialog.dismiss()
                        downloadState.value = DownloadState.Idle
                        showDownloadError(activity, state.message)
                        return
                    }
                    is DownloadState.Idle -> {
                        dialog.dismiss()
                        return
                    }
                    is DownloadState.Running -> {
                        val bytes = Formatter.formatShortFileSize(activity, state.bytes.coerceAtLeast(0))
                        val percent = if (state.total > 0) (100.0 * state.bytes / state.total).toInt().coerceIn(0, 100) else null
                        progress.isIndeterminate = percent == null
                        if (percent != null) progress.progress = percent
                        status.text = when {
                            percent == null -> bytes
                            else -> activity.getString(R.string.fork_update_progress, percent, bytes,
                                Formatter.formatShortFileSize(activity, state.total))
                        }
                    }
                }
                delay(250)
            }
        } finally {
            if (dialog.isShowing) dialog.dismiss()
        }
    }

    private fun cancelDownload(context: Context) {
        downloadJob?.cancel()
        downloadJob = null
        downloadState.value = DownloadState.Idle
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply()
        File(context.cacheDir, "updates").listFiles()?.forEach { it.delete() }
    }

    private fun saveDownloadedMeta(context: Context, versionCode: Long, fileName: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong(VERSION_CODE, versionCode)
            .putString(APK_NAME, fileName)
            .apply()
    }

    private fun findDownloadedApk(context: Context, currentCode: Long): File? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val savedCode = prefs.getLong(VERSION_CODE, 0L)
        val savedName = prefs.getString(APK_NAME, null)
        if (savedCode > currentCode && !savedName.isNullOrEmpty()) {
            val file = File(File(context.cacheDir, "updates"), savedName)
            if (file.isFile && file.length() > 0) return file
        }
        return null
    }

    private fun apkUri(context: Context, apk: File): Uri? =
        runCatching {
            FileProvider.getUriForFile(context, "${context.packageName}.forkupdate.fileprovider", apk)
        }.getOrNull()

    private fun showInstall(activity: FragmentActivity, uri: Uri) {
        val dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.fork_update_downloaded)
            .setMessage(R.string.fork_update_install_help)
            .setPositiveButton(R.string.fork_update_install, null)
            .setNegativeButton(android.R.string.cancel, null)
            .show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            try {
                if (!activity.packageManager.canRequestPackageInstalls()) {
                    activity.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.fromParts("package", activity.packageName, null)))
                    return@setOnClickListener
                }
                activity.startActivity(Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, APK_MIME)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                dialog.dismiss()
            } catch (e: RuntimeException) {
                showDownloadError(activity, e.localizedMessage.orEmpty())
            }
        }
    }

    private fun showDownloadError(activity: FragmentActivity, detail: String) {
        AlertDialog.Builder(activity)
            .setTitle(R.string.fork_update_download_error)
            .setMessage(activity.getString(R.string.fork_update_download_error_help, detail))
            .setPositiveButton(R.string.fork_update_open_releases) { _, _ -> openReleasePage(activity) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun fetch(): Release =
        runCatching { fetchFrom(PROXY_UPDATE_JSON_URL, useProxy = true) }
            .getOrElse { fetchFrom(UPDATE_JSON_URL, useProxy = false) }

    private fun fetchFrom(url: String, useProxy: Boolean): Release {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 15000
            conn.readTimeout = 15000
            conn.instanceFollowRedirects = true
            val code = conn.responseCode
            if (code != HttpURLConnection.HTTP_OK) throw IOException("HTTP $code")
            val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            val assets = json.optJSONArray("assets")
            val rawApk = (0 until (assets?.length() ?: 0)).asSequence()
                .mapNotNull { assets?.optJSONObject(it)?.optString("browser_download_url") }
                .firstOrNull {
                    (it.startsWith(RELEASE_ROOT + "download/") || it.startsWith(PROXY_RELEASE_ROOT + "download/")) &&
                        it.endsWith(".apk")
                }
            val apk = if (useProxy && rawApk != null && rawApk.startsWith("https://github.com/")) {
                "$PROXY_ORIGIN/github/${rawApk.removePrefix("https://github.com/")}"
            } else {
                rawApk
            }
            return Release(json.optString("tag_name"), json.optString("body").trim(), json.getLong("version_code"), apk)
        } finally {
            conn.disconnect()
        }
    }

    private fun openReleasePage(context: Context) {
        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(RELEASES_URL))) }
    }
}
