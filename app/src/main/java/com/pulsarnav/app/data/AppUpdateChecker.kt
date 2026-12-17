package com.pulsarnav.app.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

data class GitHubReleaseInfo(
    val tagName: String,
    val htmlUrl: String,
    val apkDownloadUrl: String?
)

sealed class UpdateCheckResult {
    data class UpdateAvailable(
        val currentVersion: String,
        val latestVersion: String,
        val downloadUrl: String,
        val releasePageUrl: String
    ) : UpdateCheckResult()

    data class UpToDate(
        val currentVersion: String,
        val latestVersion: String
    ) : UpdateCheckResult()

    data class Error(val message: String) : UpdateCheckResult()
}

/**
 * Checks the GitHub repository's latest release and provides a direct APK or release-page URL.
 */
object AppUpdateChecker {
    const val REPO_OWNER = "nikhilmaity00"
    const val REPO_NAME = "pulsarnav"
    const val LATEST_RELEASE_API_URL =
        "https://api.github.com/repos/$REPO_OWNER/$REPO_NAME/releases/latest"
    const val LATEST_RELEASE_PAGE_URL =
        "https://github.com/$REPO_OWNER/$REPO_NAME/releases/latest"
    const val DAILY_CHECK_INTERVAL_MS = 24L * 60L * 60L * 1000L

    fun shouldRunDailyAutoCheck(
        autoEnabled: Boolean,
        lastCheckMs: Long,
        snoozeUntilMs: Long,
        nowMs: Long
    ): Boolean {
        if (!autoEnabled) return false
        if (nowMs < snoozeUntilMs) return false
        if (lastCheckMs > 0L && (nowMs - lastCheckMs) < DAILY_CHECK_INTERVAL_MS) return false
        return true
    }

    fun parseVersionParts(rawVersion: String): List<Int> {
        val cleaned = rawVersion.trim()
            .removePrefix("v")
            .removePrefix("V")
            .substringBefore('-')
            .substringBefore('+')
        if (cleaned.isBlank()) return emptyList()
        return cleaned.split('.').map { part ->
            part.takeWhile { it.isDigit() }.toIntOrNull() ?: 0
        }
    }

    fun isUpdateAvailable(currentVersion: String, latestVersion: String): Boolean {
        val currentParts = parseVersionParts(currentVersion)
        val latestParts = parseVersionParts(latestVersion)
        if (currentParts.isEmpty() || latestParts.isEmpty()) return false
        val maxLen = maxOf(currentParts.size, latestParts.size)
        for (i in 0 until maxLen) {
            val cur = currentParts.getOrElse(i) { 0 }
            val lat = latestParts.getOrElse(i) { 0 }
            if (lat > cur) return true
            if (lat < cur) return false
        }
        return false
    }

    fun parseReleaseJson(jsonText: String): GitHubReleaseInfo? {
        return try {
            val obj = JSONObject(jsonText)
            val tagName = obj.optString("tag_name", "").trim()
            if (tagName.isBlank()) return null
            val htmlUrl = obj.optString("html_url", "").trim()
                .ifBlank { LATEST_RELEASE_PAGE_URL }
            var apkUrl: String? = null
            val assets = obj.optJSONArray("assets")
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val asset = assets.optJSONObject(i) ?: continue
                    val name = asset.optString("name", "")
                    val downloadUrl = asset.optString("browser_download_url", "").trim()
                    if (name.endsWith(".apk", ignoreCase = true) && downloadUrl.isNotBlank()) {
                        apkUrl = downloadUrl
                        break
                    }
                }
            }
            GitHubReleaseInfo(
                tagName = tagName,
                htmlUrl = htmlUrl,
                apkDownloadUrl = apkUrl
            )
        } catch (_: Exception) {
            null
        }
    }

    suspend fun checkLatestRelease(currentVersion: String): UpdateCheckResult = withContext(Dispatchers.IO) {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(LATEST_RELEASE_API_URL).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 8000
                readTimeout = 8000
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "PulsarNav-Android/$currentVersion")
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                return@withContext UpdateCheckResult.Error("GitHub returned HTTP $code")
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val info = parseReleaseJson(body)
                ?: return@withContext UpdateCheckResult.Error("Invalid release metadata from GitHub")
            val normalizedLatest = info.tagName.trim().removePrefix("v").removePrefix("V")
            if (isUpdateAvailable(currentVersion, info.tagName)) {
                UpdateCheckResult.UpdateAvailable(
                    currentVersion = currentVersion,
                    latestVersion = normalizedLatest,
                    downloadUrl = info.apkDownloadUrl ?: info.htmlUrl,
                    releasePageUrl = info.htmlUrl
                )
            } else {
                UpdateCheckResult.UpToDate(
                    currentVersion = currentVersion,
                    latestVersion = normalizedLatest
                )
            }
        } catch (e: Exception) {
            UpdateCheckResult.Error(e.message ?: "Network error")
        } finally {
            conn?.disconnect()
        }
    }
}
