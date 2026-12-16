package io.legado.app.help.update

import io.legado.app.help.coroutine.Coroutine
import kotlinx.coroutines.CoroutineScope

object AppUpdate {

    /** 在线更新来源:本项目 GitHub 仓库(Release 资产名为 readerMT-<tag>.apk) */
    const val REPO_OWNER = "urbanescavenger"
    const val REPO_NAME = "readerMT"

    val gitHubUpdate: AppUpdateInterface by lazy {
        AppUpdateGitHub
    }

    data class UpdateInfo(
        val tagName: String,
        val versionName: String,
        val versionCode: Long,
        val updateLog: String,
        val downloadUrl: String,
        val fileName: String,
        val assetSize: Long
    )

    interface AppUpdateInterface {
        fun check(scope: CoroutineScope): Coroutine<UpdateInfo>
    }

    /**
     * 把 GitHub tag(如 `v1.2.3` / `v1.2.3-beta.1`)解析成 versionCode。
     *
     * 算法必须与 `app/build.gradle` 里的 `appVersionCode` 以及
     * `.github/workflows/android-build.yml` 的 `parse_version_code` 完全一致:
     *   major*1_000_000 + minor*100_000 + patch*1_000 + labelOrder*100 + index
     */
    fun parseTagVersionCode(tag: String): Long {
        val cleaned = tag.trim().removePrefix("v").removePrefix("V")
        val match = Regex("""(\d+)\.(\d+)\.(\d+)(?:-([a-zA-Z]+)\.(\d+))?""").matchEntire(cleaned)
            ?: return 0L
        val (major, minor, patch, label, index) = match.destructured
        val labelOrder = when (label.lowercase()) {
            "alpha" -> 1L
            "beta" -> 2L
            "rc" -> 3L
            else -> 0L
        }
        return (major.toLongOrNull() ?: 0L) * 1_000_000L +
            (minor.toLongOrNull() ?: 0L) * 100_000L +
            (patch.toLongOrNull() ?: 0L) * 1_000L +
            labelOrder * 100L +
            (index.toLongOrNull() ?: 0L)
    }

}
