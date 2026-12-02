package com.bestiapop.android.data.update

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.Locale

/**
 * One published GitHub release of the app. `versionCode` / `apkUrl` are null for releases that
 * predate the `versionCode: N` convention or ship no APK: those still show notes but can't install.
 */
data class AppRelease(
    val versionCode: Int?,
    val versionName: String,
    val tag: String,
    val notes: String?,
    val htmlUrl: String?,
    val publishedAtMs: Long?,
    val apkUrl: String?,
) {
    val isInstallable: Boolean
        get() = versionCode != null && !apkUrl.isNullOrBlank()
}

object GitHubReleaseUrls {
    private val ALLOWED_ASSET_HOSTS =
        setOf(
            "github.com",
            "api.github.com",
            "objects.githubusercontent.com",
            "release-assets.githubusercontent.com",
            "codeload.github.com",
        )

    fun isAllowedAssetUrl(url: HttpUrl): Boolean {
        if (!url.isHttps) return false
        val host = url.host.lowercase(Locale.ROOT)
        return host in ALLOWED_ASSET_HOSTS || host.endsWith(".githubusercontent.com")
    }

    fun isAllowedAssetUrl(rawUrl: String): Boolean {
        val parsed = rawUrl.trim().toHttpUrlOrNull() ?: return false
        return isAllowedAssetUrl(parsed)
    }

    fun repoUrl(repository: String): String = "https://github.com/${repository.trim()}"

    fun latestPageUrl(repository: String): String = "${repoUrl(repository)}/releases/latest"

    fun latestApkDownloadUrl(repository: String): String = "${repoUrl(repository)}/releases/latest/download/BestiaPop.apk"

    fun apiReleasesUrl(repository: String): String =
        "https://api.github.com/repos/${repository.trim()}/releases?per_page=$RELEASES_PAGE_SIZE"

    private const val RELEASES_PAGE_SIZE = 10
}
