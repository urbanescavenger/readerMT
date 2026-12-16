package io.legado.app.help.update

import androidx.annotation.Keep
import com.google.gson.annotations.SerializedName
import io.legado.app.BuildConfig
import io.legado.app.constant.AndroidAppConst
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.coroutine.Coroutine
import io.legado.app.help.http.newCallResponse
import io.legado.app.help.http.okHttpClient
import io.legado.app.utils.GSON
import io.legado.app.utils.fromJsonArray
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import java.io.IOException

/**
 * 在线更新(仿 BiliMT):从本项目 GitHub Releases 找最新版本。
 *
 * 规则:
 * - 分页拉 releases(每页 30,避免大响应 504),对 5xx/网络错指数退避重试;
 * - 用 tag 解析 versionCode 与当前安装包比较;
 * - 稳定版(versionName 不含 `-`)只接收非预发布 tag,预发布用户可收到更新的预发布/稳定版;
 * - 资产取 release 下第一个 `.apk`(CI 产物 readerMT-<tag>.apk)。
 *
 * debug 包(包名 .debug)与 release 包(.release)是两条独立升级链,debug 不支持在线更新。
 */
@Keep
@Suppress("unused")
object AppUpdateGitHub : AppUpdate.AppUpdateInterface {

    private const val PAGE_SIZE = 30
    private const val MAX_ATTEMPTS = 3
    private const val RETRY_BASE_DELAY_MS = 800L

    private data class Candidate(
        val tagName: String,
        val versionCode: Long,
        val release: GhRelease,
        val asset: GhAsset
    )

    @Keep
    private data class GhRelease(
        @SerializedName("tag_name") val tagName: String? = null,
        val body: String? = null,
        val draft: Boolean = false,
        val prerelease: Boolean = false,
        val assets: List<GhAsset>? = null
    )

    @Keep
    private data class GhAsset(
        @SerializedName("name") val name: String? = null,
        @SerializedName("size") val size: Long = 0L,
        @SerializedName("browser_download_url") val browserDownloadUrl: String? = null
    )

    private suspend fun fetchAllReleases(): List<GhRelease> {
        val all = mutableListOf<GhRelease>()
        var page = 1
        while (true) {
            val url = "https://api.github.com/repos/${AppUpdate.REPO_OWNER}/${AppUpdate.REPO_NAME}" +
                "/releases?per_page=$PAGE_SIZE&page=$page"
            val body = githubRequest(url)
            val arr = GSON.fromJsonArray<GhRelease>(body).getOrElse {
                throw NoStackTraceException("解析版本信息失败:${it.localizedMessage}")
            }
            if (arr.isEmpty()) break
            all.addAll(arr)
            if (arr.size < PAGE_SIZE) break
            page++
        }
        return all
    }

    private suspend fun githubRequest(url: String): String {
        var attempt = 0
        while (true) {
            attempt++
            try {
                val response = okHttpClient.newCallResponse {
                    url(url)
                    header("Accept", "application/vnd.github+json")
                    header("User-Agent", "readerMT-Android")
                }
                val code = response.code
                if (response.isSuccessful) {
                    val body = response.body?.string().orEmpty()
                    response.close()
                    return body
                }
                response.close()
                if (code in 500..599 && attempt < MAX_ATTEMPTS) {
                    delay(RETRY_BASE_DELAY_MS * attempt)
                    continue
                }
                throw NoStackTraceException("获取新版本出错($code)")
            } catch (e: IOException) {
                if (attempt < MAX_ATTEMPTS) {
                    delay(RETRY_BASE_DELAY_MS * attempt)
                    continue
                }
                throw NoStackTraceException("获取新版本出错:${e.localizedMessage}")
            }
        }
    }

    private suspend fun findLatest(): AppUpdate.UpdateInfo {
        if (BuildConfig.DEBUG) {
            throw NoStackTraceException("开发版不支持在线更新,请安装 release 包")
        }
        val installed = AndroidAppConst.appInfo
        // 安装版本含 '-' 视为预发布用户,允许接收更新的预发布/稳定版
        val allowPrerelease = installed.versionName.contains("-")
        var best: Candidate? = null
        for (release in fetchAllReleases()) {
            if (release.draft) continue
            val tag = release.tagName.orEmpty().trim()
            if (tag.isEmpty()) continue
            val isPrerelease = release.prerelease || tag.contains("-")
            if (!allowPrerelease && isPrerelease) continue
            val versionCode = AppUpdate.parseTagVersionCode(tag)
            if (versionCode <= 0L) continue
            if (best != null && versionCode <= best.versionCode) continue
            val asset = release.assets.orEmpty().firstOrNull {
                it.name?.endsWith(".apk", ignoreCase = true) == true &&
                    !it.browserDownloadUrl.isNullOrEmpty()
            } ?: continue
            best = Candidate(tag, versionCode, release, asset)
        }
        val candidate = best ?: throw NoStackTraceException("已是最新版本")
        if (candidate.versionCode <= installed.versionCode) {
            throw NoStackTraceException("已是最新版本")
        }
        return AppUpdate.UpdateInfo(
            tagName = candidate.tagName,
            versionName = candidate.tagName.removePrefix("v").removePrefix("V"),
            versionCode = candidate.versionCode,
            updateLog = candidate.release.body.orEmpty().ifBlank { "无更新说明" },
            downloadUrl = candidate.asset.browserDownloadUrl!!,
            fileName = candidate.asset.name!!,
            assetSize = candidate.asset.size
        )
    }

    override fun check(scope: CoroutineScope): Coroutine<AppUpdate.UpdateInfo> {
        return Coroutine.async(scope) {
            findLatest()
        }.timeout(20000)
    }

}
