package com.aliothmoon.maameow.data.datasource.update

import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.constant.MaaApi
import com.aliothmoon.maameow.data.api.HttpClientHelper
import com.aliothmoon.maameow.data.api.model.GitHubRelease
import com.aliothmoon.maameow.data.model.update.UpdateChannel
import com.aliothmoon.maameow.domain.service.update.resolver.AppDownloadUrlResolver
import com.aliothmoon.maameow.utils.JsonUtils
import com.aliothmoon.maameow.utils.i18n.LocalizedException
import com.aliothmoon.maameow.utils.i18n.uiTextOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.IOException

class GitHubAppDownloadUrlResolver(
    private val httpClient: HttpClientHelper
) : AppDownloadUrlResolver {

    private val json = JsonUtils.common

    override suspend fun resolve(version: String, channel: UpdateChannel): Result<String> =
        withContext(Dispatchers.IO) {
            runCatching {
                val tag = if (version.startsWith("v", ignoreCase = true)) version else "v$version"
                val direct = MaaApi.appGitHubReleaseAsset(tag)
                if (assetExists(direct)) direct else resolveViaApi(tag)
            }.onFailure { e ->
                if (e is CancellationException) throw e
                Timber.e(e, "GitHub 获取 Release 失败: $version")
            }
        }

    // 直链不走 api.github.com，不占匿名每小时 60 次的额度；资产改名时回退 API
    private suspend fun assetExists(url: String): Boolean = try {
        httpClient.head(url).use { it.isSuccessful }
    } catch (e: IOException) {
        Timber.w(e, "GitHub Release 直链探测失败，回退 API")
        false
    }

    private suspend fun resolveViaApi(tag: String): String =
        httpClient.get(MaaApi.appGitHubReleaseByTag(tag)).use { response ->
            if (!response.isSuccessful) {
                val res = if (response.code == 403 || response.code == 429) {
                    R.string.update_error_github_rate_limited
                } else {
                    R.string.update_error_github_api_failed
                }
                throw LocalizedException(uiTextOf(res, response.code))
            }
            json.decodeFromString<GitHubRelease>(response.body.string())
                .assets.firstOrNull { it.name.endsWith("universal.apk") }
                ?.browserDownloadUrl
                ?: throw LocalizedException(uiTextOf(R.string.update_error_github_no_apk))
        }
}
