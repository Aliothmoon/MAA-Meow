package com.aliothmoon.maameow.data.datasource.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GitHubUrlProxyTest {

    private val githubUrl = "https://github.com/Aliothmoon/MAA-Meow/releases/download/v1/MaaMeow-v1-universal.apk"

    // ===== normalize：合法输入 =====

    @Test
    fun bareDomainGetsHttpsPrefix() {
        assertEquals("https://gh-proxy.com", GitHubUrlProxy.normalize("gh-proxy.com"))
    }

    @Test
    fun httpsDomainKeptAsIs() {
        assertEquals("https://gh-proxy.com", GitHubUrlProxy.normalize("https://gh-proxy.com"))
    }

    @Test
    fun trailingSlashAndWhitespaceTrimmed() {
        assertEquals("https://gh-proxy.com", GitHubUrlProxy.normalize("  https://gh-proxy.com/  "))
    }

    @Test
    fun subdomainAccepted() {
        assertEquals("https://a.gh-proxy.com", GitHubUrlProxy.normalize("a.gh-proxy.com"))
    }

    // ===== normalize：非法输入 =====

    @Test
    fun emptyReturnsNull() {
        assertNull(GitHubUrlProxy.normalize(""))
        assertNull(GitHubUrlProxy.normalize("   "))
    }

    @Test
    fun httpSchemeUpgradedToHttps() {
        assertEquals("https://gh-proxy.com", GitHubUrlProxy.normalize("http://gh-proxy.com"))
        assertEquals("https://gh-proxy.com", GitHubUrlProxy.normalize("HTTP://gh-proxy.com"))
    }

    @Test
    fun otherSchemeRejected() {
        assertNull(GitHubUrlProxy.normalize("ftp://gh-proxy.com"))
    }

    @Test
    fun domainWithoutDotRejected() {
        assertNull(GitHubUrlProxy.normalize("localhost"))
    }

    @Test
    fun domainWithSpaceRejected() {
        assertNull(GitHubUrlProxy.normalize("gh proxy.com"))
    }

    @Test
    fun domainWithPathRejected() {
        assertNull(GitHubUrlProxy.normalize("gh-proxy.com/path"))
    }

    @Test
    fun domainWithQueryRejected() {
        assertNull(GitHubUrlProxy.normalize("gh-proxy.com?a=1"))
    }

    @Test
    fun invalidHostCharsRejected() {
        assertNull(GitHubUrlProxy.normalize("gh_proxy.com"))
    }

    // ===== proxyify =====

    @Test
    fun proxyifyPrefixesValidProxy() {
        assertEquals(
            "https://gh-proxy.com/$githubUrl",
            GitHubUrlProxy.proxyify(githubUrl, "gh-proxy.com"),
        )
    }

    @Test
    fun proxyifyReturnsUrlWhenProxyInvalid() {
        assertEquals(githubUrl, GitHubUrlProxy.proxyify(githubUrl, ""))
        assertEquals(githubUrl, GitHubUrlProxy.proxyify(githubUrl, "ftp://gh-proxy.com"))
        assertEquals(githubUrl, GitHubUrlProxy.proxyify(githubUrl, "localhost"))
    }
}
