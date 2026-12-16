package io.legado.app.help.update

import android.os.SystemClock
import io.legado.app.help.http.okHttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import splitties.init.appCtx
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * 安装包下载器(仿 BiliMT):断点续传 + 指数退避重试 + 完整性校验。
 *
 * 包存在 filesDir/updates(cacheDir 会被系统随时回收,装完/重启后可能凭空消失);
 * 只有大小与远端 asset 一致才视为已下载,避免固定名旧包造成反复安装旧版本。
 */
object UpdateDownloader {

    private const val MAX_ATTEMPTS = 5
    private const val RETRY_BASE_DELAY_MS = 1_000L
    private const val COPY_BUFFER_BYTES = 64 * 1024
    private const val PROGRESS_INTERVAL_MS = 200L

    fun updatesDir(): File = File(appCtx.filesDir, "updates").apply { mkdirs() }

    fun downloadedFile(fileName: String): File = File(updatesDir(), sanitizeFileName(fileName))

    fun isDownloaded(info: AppUpdate.UpdateInfo): Boolean {
        val file = downloadedFile(info.fileName)
        if (!file.exists() || file.length() <= 0L) return false
        return info.assetSize <= 0L || file.length() == info.assetSize
    }

    suspend fun download(
        info: AppUpdate.UpdateInfo,
        onProgress: (downloaded: Long, total: Long) -> Unit = { _, _ -> }
    ): File = withContext(Dispatchers.IO) {
        val dir = updatesDir()
        val safeName = sanitizeFileName(info.fileName)
        val target = File(dir, safeName)
        val temp = File(dir, "$safeName.tmp")
        if (isDownloaded(info)) {
            return@withContext target
        }
        val client = okHttpClient.newBuilder()
            .callTimeout(
                (info.assetSize / 32L + 120_000L).coerceIn(600_000L, 1_800_000L),
                TimeUnit.MILLISECONDS
            )
            .build()
        var lastError: IOException? = null
        for (attempt in 1..MAX_ATTEMPTS) {
            if (attempt > 1) delay(RETRY_BASE_DELAY_MS * (attempt - 1))
            try {
                downloadOnce(client, info, temp, onProgress)
                if (info.assetSize > 0L && temp.length() != info.assetSize) {
                    throw IOException("下载不完整: ${temp.length()}/${info.assetSize}")
                }
                if (target.exists() && !target.delete()) {
                    throw IOException("无法替换旧安装包:$target")
                }
                if (!temp.renameTo(target)) {
                    throw IOException("无法重命名临时文件:$target")
                }
                // 只保留本次下载的安装包,避免每版累积几十 MB
                dir.listFiles()?.forEach { file ->
                    if (file != target && file.isFile) file.delete()
                }
                return@withContext target
            } catch (e: IOException) {
                // temp 留着供下一轮 Range 续传
                lastError = e
            }
        }
        throw lastError ?: IOException("下载失败")
    }

    private fun downloadOnce(
        client: OkHttpClient,
        info: AppUpdate.UpdateInfo,
        temp: File,
        onProgress: (downloaded: Long, total: Long) -> Unit
    ) {
        val existing = if (temp.exists()) temp.length() else 0L
        val base = if (existing > 0L && (info.assetSize <= 0L || existing < info.assetSize)) {
            existing
        } else {
            if (temp.exists()) temp.delete()
            0L
        }
        val requestBuilder = Request.Builder()
            .url(info.downloadUrl)
            .header("User-Agent", "readerMT-Android")
            .header("Accept", "application/octet-stream")
        if (base > 0L) {
            requestBuilder.header("Range", "bytes=$base-")
        }
        client.newCall(requestBuilder.build()).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("HTTP ${response.code}")
            }
            val resumed = response.code == 206 && base > 0L
            val start = if (resumed) base else 0L
            val total = if (info.assetSize > 0L) {
                info.assetSize
            } else {
                response.body?.contentLength() ?: -1L
            }
            val body = response.body ?: throw IOException("响应体为空")
            FileOutputStream(temp, resumed).use { output ->
                body.byteStream().use { input ->
                    val buffer = ByteArray(COPY_BUFFER_BYTES)
                    var downloaded = start
                    var lastReportAt = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        downloaded += read
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastReportAt >= PROGRESS_INTERVAL_MS) {
                            lastReportAt = now
                            onProgress(downloaded, total)
                        }
                    }
                    onProgress(downloaded, total)
                }
            }
        }
    }

    private fun sanitizeFileName(name: String): String =
        name.replace(Regex("""[^\w.\-]"""), "_")

}
