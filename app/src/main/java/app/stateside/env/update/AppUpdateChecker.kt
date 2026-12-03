package app.stateside.env.update

import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.Locale
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

data class ReleaseUpdateInfo(
    val tagName: String,
    val normalizedVersion: String,
    val releaseTitle: String,
    val releaseNotes: String,
    val publishedDate: String,
    val htmlUrl: String,
    val apkFileName: String?,
    val apkDownloadUrl: String?,
    val apkSizeBytes: Long,
    val apkSha256: String?,
    val hasUpdate: Boolean
) {
    val formattedSize: String
        get() = if (apkSizeBytes > 0L) {
            String.format(Locale.US, "%.1f MB", apkSizeBytes / (1024.0 * 1024.0))
        } else {
            "APK 安装包"
        }
}

sealed interface UpdateCheckUiState {
    data object Idle : UpdateCheckUiState
    data object Checking : UpdateCheckUiState
    data class UpToDate(val latestInfo: ReleaseUpdateInfo) : UpdateCheckUiState
    data class UpdateAvailable(val latestInfo: ReleaseUpdateInfo) : UpdateCheckUiState
    data class Failed(val errorMessage: String) : UpdateCheckUiState
}

/**
 * 纯按需触发的 GitHub Releases 官方源版本检查器：
 * - 绝不在后台静默轮询或自动联网；仅当用户主动点击「检查版本更新」时发起单次 HTTPS GET 请求；
 * - 不携带任何设备指纹或遥测参数，零第三方网络库依赖。
 */
object AppUpdateChecker {

    const val GITHUB_RELEASES_PAGE_URL = "https://github.com/Chiiz0/Stateside/releases"
    private const val GITHUB_LATEST_API_URL = "https://api.github.com/repos/Chiiz0/Stateside/releases/latest"

    suspend fun checkLatestRelease(currentVersionName: String): Result<ReleaseUpdateInfo> =
        withContext(Dispatchers.IO) {
            runCatching {
                val conn = (URL(GITHUB_LATEST_API_URL).openConnection() as HttpsURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 8_500
                    readTimeout = 8_500
                    instanceFollowRedirects = true
                    setRequestProperty("Accept", "application/vnd.github+json")
                    setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
                    setRequestProperty("User-Agent", "Stateside-Android/${currentVersionName.trim()}")
                }

                try {
                    val code = conn.responseCode
                    if (code != HttpURLConnection.HTTP_OK) {
                        val hint = when (code) {
                            403, 429 -> "GitHub API 访问频率受限（HTTP $code），请稍后重试或直接打开 Releases 页面查看"
                            404 -> "暂未查询到已发布的正式版本（HTTP 404）"
                            else -> "连接 GitHub Releases 服务异常（HTTP $code）"
                        }
                        error(hint)
                    }

                    val body = BufferedReader(InputStreamReader(conn.inputStream, StandardCharsets.UTF_8)).use {
                        it.readText()
                    }
                    parseReleaseJson(rawJson = body, currentVersionName = currentVersionName)
                } finally {
                    conn.disconnect()
                }
            }
        }

    fun parseReleaseJson(rawJson: String, currentVersionName: String): ReleaseUpdateInfo {
        val obj = JSONObject(rawJson)
        val rawTag = obj.optString("tag_name", "").trim()
        require(rawTag.isNotEmpty()) { "返回的版本标签为空" }

        val normalizedLatest = normalizeVersionString(rawTag)
        val title = obj.optString("name", "").trim().ifEmpty { "Stateside $rawTag" }
        val notes = obj.optString("body", "").trim().ifEmpty { "暂无详细更新说明，可前往 GitHub Release 页面查看。" }
        val publishedRaw = obj.optString("published_at", "").trim()
        val publishedDate = if (publishedRaw.length >= 10) publishedRaw.substring(0, 10) else "近期发布"
        val htmlUrl = obj.optString("html_url", "").trim().ifEmpty { GITHUB_RELEASES_PAGE_URL }

        var apkName: String? = null
        var apkUrl: String? = null
        var apkSize = 0L
        var apkSha256: String? = null

        val assets = obj.optJSONArray("assets")
        if (assets != null) {
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                val name = asset.optString("name", "").trim()
                val downloadUrl = asset.optString("browser_download_url", "").trim()
                if (name.endsWith(".apk", ignoreCase = true) && downloadUrl.startsWith("https://")) {
                    apkName = name
                    apkUrl = downloadUrl
                    apkSize = asset.optLong("size", 0L)
                    val digest = asset.optString("digest", "").trim()
                    if (digest.startsWith("sha256:", ignoreCase = true)) {
                        apkSha256 = digest.substringAfter(':').trim().takeIf { it.isNotEmpty() }
                    }
                    break
                }
            }
        }

        val newer = isNewerVersion(latestVersion = rawTag, currentVersion = currentVersionName)
        return ReleaseUpdateInfo(
            tagName = rawTag,
            normalizedVersion = normalizedLatest,
            releaseTitle = title,
            releaseNotes = notes,
            publishedDate = publishedDate,
            htmlUrl = htmlUrl,
            apkFileName = apkName,
            apkDownloadUrl = apkUrl,
            apkSizeBytes = apkSize,
            apkSha256 = apkSha256,
            hasUpdate = newer
        )
    }

    fun normalizeVersionString(raw: String): String =
        raw.trim().removePrefix("v").removePrefix("V").trim()

    /**
     * 语义化版本号对比（支持 v1.5.0、1.5.1、1.6.0-rc1 等格式）：
     * - 主干数字段较高者更新（如 1.5.1 > 1.5.0，1.6.0-rc1 > 1.5.0）；
     * - 主干数字完全相同时，正式版高于带 `-beta` / `-rc` 后缀的预发布版（如 1.5.0 > 1.5.0-rc1）。
     */
    fun isNewerVersion(latestVersion: String, currentVersion: String): Boolean {
        val cleanLatest = normalizeVersionString(latestVersion).substringBefore('+')
        val cleanCurrent = normalizeVersionString(currentVersion).substringBefore('+')
        if (cleanLatest.isEmpty() || cleanCurrent.isEmpty()) return false
        if (cleanLatest.equals(cleanCurrent, ignoreCase = true)) return false

        val latestCore = cleanLatest.substringBefore('-')
        val currentCore = cleanCurrent.substringBefore('-')
        val latestHasPreRelease = '-' in cleanLatest
        val currentHasPreRelease = '-' in cleanCurrent

        val latestNums = latestCore.split('.').map { it.filter(Char::isDigit).toIntOrNull() ?: 0 }
        val currentNums = currentCore.split('.').map { it.filter(Char::isDigit).toIntOrNull() ?: 0 }
        val maxLen = maxOf(latestNums.size, currentNums.size)

        for (i in 0 until maxLen) {
            val l = latestNums.getOrElse(i) { 0 }
            val c = currentNums.getOrElse(i) { 0 }
            if (l != c) return l > c
        }

        // 数字段完全相等时：正式版（无预发布后缀）比预发布版更新
        if (!latestHasPreRelease && currentHasPreRelease) return true
        return false
    }
}
