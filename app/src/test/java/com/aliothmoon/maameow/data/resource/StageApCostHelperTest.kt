package com.aliothmoon.maameow.data.resource

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 难度后缀对齐上游 #19600 */
class StageApCostHelperTest {

    private val fileSystem = mockk<MaaFileSystem> {
        every { revision } returns MutableStateFlow(0)
        every { readUtf8("stages.json") } returns """[{"code":"12-17","apCost":21},{"code":"1-7","apCost":6},""" +
            """{"code":"CE-6","apCost":36},{"code":"CE-1","apCost":10}]"""
    }
    private val helper = StageApCostHelper(fileSystem)

    @Test
    fun plainCode_isLookedUpDirectly() {
        assertEquals(6, helper.getApCost("1-7"))
    }

    @Test
    fun difficultySuffix_isStrippedCaseInsensitively() {
        listOf("12-17-Hard", "12-17-hard", "12-17-HARD", "12-17-Normal", "12-17-normal").forEach {
            assertEquals(it, 21, helper.getApCost(it))
        }
    }

    /** 只解锁了低级资源关的账号也能刷，按最低一关算 */
    @Test
    fun resourcePrefix_usesTheCheapestStage() {
        assertEquals(10, helper.getApCost("CE"))
        assertEquals(36, helper.getApCost("CE-6"))
        assertNull(helper.getApCost("LS"))
    }

    @Test
    fun unknownOrBlankStage_returnsNull() {
        assertNull(helper.getApCost("UR-5"))
        assertNull(helper.getApCost("UR-5-Hard"))
        assertNull(helper.getApCost(""))
    }
}
