package com.aliothmoon.maameow.data.datasource

import org.junit.Assert.assertTrue
import org.junit.Test

class AppVersionCompareTest {

    @Test
    fun `开发版版本号排序`() {
        val asc = listOf(
            "0.29.1",
            "0.29.2-alpha.3",
            "0.30.0-beta.1",
            "0.30.0-beta.1.alpha.9",
            "0.30.0-beta.1.alpha.10",
            "0.30.0-beta.2",
            "0.30.0-rc.1",
            "0.30.0-rc.1.alpha.2",
            "v0.30.0",
            "0.30.1-alpha.1",
            "0.30.1",
        )
        val bad = buildList {
            for (i in asc.indices) for (j in asc.indices) {
                val got = Integer.signum(AppDownloader.compareVersions(asc[i], asc[j]))
                if (got != i.compareTo(j)) add("${asc[i]} vs ${asc[j]} = $got")
            }
        }
        assertTrue(bad.joinToString("\n"), bad.isEmpty())
    }
}
