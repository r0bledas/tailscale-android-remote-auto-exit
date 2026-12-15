package com.example.tailscaleautoexit

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

object GitHubUpdater {
    const val REPO_OWNER = "r0bledas"
    const val REPO_NAME = "tailscale-android-remote-auto-exit"
    const val RELEASES_URL = "https://github.com/$REPO_OWNER/$REPO_NAME/releases"
    private const val LATEST_API_URL =
        "https://api.github.com/repos/$REPO_OWNER/$REPO_NAME/releases/latest"

    data class UpdateCheckResult(
        val currentVersion: String,
        val latestVersion: String?,
        val updateAvailable: Boolean,
        val apkDownloadUrl: String?,
        val releasePageUrl: String,
        val releaseNotes: String,
        val error: String? = null
    )

    fun getCurrentVersionName(context: Context): String {
        return try {
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    context.packageName,
                    PackageManager.PackageInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, 0)
            }
            info.versionName ?: "1.0.0"
        } catch (_: Exception) {
            "1.0.0"
        }
    }

    fun checkForUpdate(currentVersion: String): UpdateCheckResult {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(LATEST_API_URL).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10_000
                readTimeout = 10_000
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "$REPO_NAME/$currentVersion")
            }

            val code = conn.responseCode
            if (code == 404) {
                return UpdateCheckResult(
                    currentVersion = currentVersion,
                    latestVersion = null,
                    updateAvailable = false,
                    apkDownloadUrl = null,
                    releasePageUrl = RELEASES_URL,
                    releaseNotes = "",
                    error = "No GitHub releases published yet."
                )
            }
            if (code !in 200..299) {
                return UpdateCheckResult(
                    currentVersion = currentVersion,
                    latestVersion = null,
                    updateAvailable = false,
                    apkDownloadUrl = null,
                    releasePageUrl = RELEASES_URL,
                    releaseNotes = "",
                    error = "GitHub API returned HTTP $code"
                )
            }

            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(body)
            val tagName = json.optString("tag_name", "").trim()
            val htmlUrl = json.optString("html_url", RELEASES_URL).ifBlank { RELEASES_URL }
            val notes = json.optString("body", "").trim()

            var apkUrl: String? = null
            val assets = json.optJSONArray("assets")
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val asset = assets.optJSONObject(i) ?: continue
                    val name = asset.optString("name", "")
                    val downloadUrl = asset.optString("browser_download_url", "")
                    if (name.endsWith(".apk", ignoreCase = true) && downloadUrl.startsWith("https://")) {
                        apkUrl = downloadUrl
                        break
                    }
                }
            }

            val normalizedLatest = tagName.removePrefix("v").removePrefix("V")
            val isNewer = normalizedLatest.isNotEmpty() &&
                compareVersions(normalizedLatest, currentVersion) > 0

            UpdateCheckResult(
                currentVersion = currentVersion,
                latestVersion = tagName.ifEmpty { null },
                updateAvailable = isNewer,
                apkDownloadUrl = apkUrl,
                releasePageUrl = htmlUrl,
                releaseNotes = notes
            )
        } catch (e: Exception) {
            UpdateCheckResult(
                currentVersion = currentVersion,
                latestVersion = null,
                updateAvailable = false,
                apkDownloadUrl = null,
                releasePageUrl = RELEASES_URL,
                releaseNotes = "",
                error = e.message ?: e.javaClass.simpleName
            )
        } finally {
            conn?.disconnect()
        }
    }

    internal fun compareVersions(a: String, b: String): Int {
        val partsA = a.removePrefix("v").removePrefix("V")
            .substringBefore('-')
            .split('.')
            .map { it.toIntOrNull() ?: 0 }
        val partsB = b.removePrefix("v").removePrefix("V")
            .substringBefore('-')
            .split('.')
            .map { it.toIntOrNull() ?: 0 }
        val maxLen = maxOf(partsA.size, partsB.size)
        for (i in 0 until maxLen) {
            val va = partsA.getOrElse(i) { 0 }
            val vb = partsB.getOrElse(i) { 0 }
            if (va != vb) return va.compareTo(vb)
        }
        return 0
    }
}
