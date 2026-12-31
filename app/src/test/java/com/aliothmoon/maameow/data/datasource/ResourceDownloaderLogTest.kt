package com.aliothmoon.maameow.data.datasource

import com.aliothmoon.maameow.data.api.HttpClientHelper
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import timber.log.Timber
import java.io.IOException

/** 下载失败要留下主机名，但链接路径和参数可能带凭据，不能进日志 */
class ResourceDownloaderLogTest {

    private val logs = mutableListOf<String>()
    private val tree = object : Timber.Tree() {
        override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
            logs += message
        }
    }

    @Before
    fun setUp() = Timber.plant(tree)

    @After
    fun tearDown() = Timber.uproot(tree)

    private fun download(interceptor: Interceptor) = runBlocking {
        val client = OkHttpClient.Builder().addInterceptor(interceptor).build()
        ResourceDownloader(mockk(relaxed = true), HttpClientHelper(client)).downloadToTempFile(URL) {}
    }

    private fun assertOnlyHostLogged() {
        val log = logs.single()
        assertTrue(log, log.contains("host=example.com"))
        assertFalse(log, log.contains("path-token") || log.contains("query-token"))
    }

    @Test
    fun `HTTP 错误记录状态码和主机名`() {
        val result = download { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(403).message("Forbidden").body("".toResponseBody()).build()
        }

        assertTrue(result.isFailure)
        assertOnlyHostLogged()
        assertEquals("下载文件失败: HTTP 403 host=example.com", logs.single())
    }

    @Test
    fun `网络异常记录主机名`() {
        val result = download { throw IOException("connection reset") }

        assertTrue(result.isFailure)
        assertOnlyHostLogged()
    }

    private companion object {
        const val URL = "https://example.com/download/path-token?cdk=query-token"
    }
}
