package io.legado.app.help.storage

import io.legado.app.utils.compress.ZipUtils
import io.legado.app.utils.externalCache
import splitties.init.appCtx
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 打包应用日志(日志目录 + 崩溃日志 + logcat)为 zip,供本地保存或上传 WebDAV。
 * 需在 IO 线程调用(内部会执行 logcat -d 与压缩)。
 */
object LogExport {

    fun createLogZip(): File {
        val cacheDir = appCtx.externalCache
        val logFiles = File(cacheDir, "logs")
        val crashFiles = File(cacheDir, "crash")
        val logcatFile = File(cacheDir, "logcat.txt")
        dumpLogcat(logcatFile)
        val time = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.getDefault()).format(Date())
        val zipFile = File(cacheDir, "logs-$time.zip")
        zipFile.delete()
        ZipUtils.zipFiles(arrayListOf(logFiles, crashFiles, logcatFile), zipFile)
        return zipFile
    }

    private fun dumpLogcat(file: File) {
        try {
            val process = Runtime.getRuntime().exec("logcat -d")
            file.outputStream().use {
                process.inputStream.copyTo(it)
            }
        } catch (e: Exception) {
            // 拿不到 logcat 不阻塞主流程,其余日志照常打包
        }
    }

}
