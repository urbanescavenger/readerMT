package io.legado.app.help.update

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import java.io.File

/**
 * 安装已下载的更新包(仿 BiliMT):FileProvider 授权 + 未知来源兜底。
 */
object ApkInstaller {

    sealed class Result {
        object Started : Result()
        object NeedsUnknownSourcesPermission : Result()
        data class Failed(val message: String) : Result()
    }

    fun canInstallPackages(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.packageManager.canRequestPackageInstalls()
        } else {
            true
        }
    }

    fun buildUnknownSourcesIntent(context: Context): Intent {
        return Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
            data = Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    fun startInstall(activity: Activity, file: File): Result {
        return try {
            if (!canInstallPackages(activity)) {
                return Result.NeedsUnknownSourcesPermission
            }
            val staged = stageCopy(activity, file)
            val uri = FileProvider.getUriForFile(
                activity,
                "${activity.packageName}.fileProvider",
                staged
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            activity.startActivity(intent)
            Result.Started
        } catch (e: Exception) {
            Result.Failed(e.message ?: e.javaClass.simpleName)
        }
    }

    /**
     * 部分定制安装器会在流程结束后删掉输入文件,因此交给安装器的始终是
     * cacheDir 里的一次性副本;filesDir 里的原包保留,安装失败可重装而不必重下。
     */
    private fun stageCopy(context: Context, source: File): File {
        val dir = File(context.cacheDir, "updates/install").apply { mkdirs() }
        dir.listFiles()?.forEach { it.deleteRecursively() }
        val target = File(dir, source.name)
        source.copyTo(target, overwrite = true)
        return target
    }

}
