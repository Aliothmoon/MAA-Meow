package com.aliothmoon.maameow.data.datasource.update

import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.constant.MaaApi
import com.aliothmoon.maameow.data.api.HttpClientHelper
import com.aliothmoon.maameow.data.model.update.UpdateChannel
import com.aliothmoon.maameow.utils.i18n.LocalizedException
import com.aliothmoon.maameow.utils.i18n.UiText
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException

class GitHubAppDownloadUrlResolverTest {

    private val httpClient = mockk<HttpClientHelper>()
    private val resolver = GitHubAppDownloadUrlResolver(httpClient)

    private fun resolve(version: String) = runBlocking {
        resolver.resolve(version, UpdateChannel.STABLE)
    }

    @Test
    fun directLinkUsedWithoutApiWhenAssetExists() {
        coEvery { httpClient.head(DIRECT) } returns response(DIRECT, 200)

        assertEquals(DIRECT, resolve("0.30.0").getOrThrow())
        coVerify(exactly = 0) { httpClient.get(any(), any(), any()) }
    }

    @Test
    fun fallsBackToApiWhenDirectLinkMissing() {
        coEvery { httpClient.head(DIRECT) } returns response(DIRECT, 404)
        coEvery { httpClient.get(API, any(), any()) } returns response(API, 200, RELEASE_JSON)

        assertEquals(RENAMED, resolve("v0.30.0").getOrThrow())
    }

    @Test
    fun fallsBackToApiWhenProbeThrows() {
        coEvery { httpClient.head(DIRECT) } throws IOException("reset")
        coEvery { httpClient.get(API, any(), any()) } returns response(API, 200, RELEASE_JSON)

        assertEquals(RENAMED, resolve("0.30.0").getOrThrow())
    }

    @Test
    fun apiRateLimitReportsDedicatedMessage() {
        coEvery { httpClient.head(DIRECT) } returns response(DIRECT, 404)
        coEvery { httpClient.get(API, any(), any()) } returns response(API, 403)

        val error = resolve("0.30.0").exceptionOrNull() as LocalizedException
        assertEquals(
            UiText.Resource(R.string.update_error_github_rate_limited, listOf(403)),
            error.uiText,
        )
    }

    @Test
    fun apiOtherFailureKeepsGenericMessage() {
        coEvery { httpClient.head(DIRECT) } returns response(DIRECT, 404)
        coEvery { httpClient.get(API, any(), any()) } returns response(API, 500)

        val error = resolve("0.30.0").exceptionOrNull() as LocalizedException
        assertEquals(
            UiText.Resource(R.string.update_error_github_api_failed, listOf(500)),
            error.uiText,
        )
    }

    private fun response(url: String, code: Int, body: String = "") = Response.Builder()
        .request(Request.Builder().url(url).build())
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message("")
        .body(body.toResponseBody("application/json".toMediaType()))
        .build()

    private companion object {
        val DIRECT = MaaApi.appGitHubReleaseAsset("v0.30.0")
        val API = MaaApi.appGitHubReleaseByTag("v0.30.0")
        const val RENAMED = "https://github.com/Aliothmoon/MAA-Meow/releases/download/v0.30.0/MaaMeow-v0.30.0-renamed-universal.apk"
        val RELEASE_JSON = """
            {"tag_name":"v0.30.0","assets":[
              {"name":"MaaMeow-v0.30.0-arm64-v8a.apk","browser_download_url":"https://example.invalid/arm64.apk"},
              {"name":"MaaMeow-v0.30.0-renamed-universal.apk","browser_download_url":"$RENAMED"}
            ]}
        """.trimIndent()
    }
}
