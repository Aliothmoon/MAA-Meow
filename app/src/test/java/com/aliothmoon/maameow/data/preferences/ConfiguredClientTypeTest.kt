package com.aliothmoon.maameow.data.preferences

import com.aliothmoon.maameow.data.model.FightConfig
import com.aliothmoon.maameow.data.model.TaskChainNode
import com.aliothmoon.maameow.data.model.WakeUpConfig
import com.aliothmoon.maameow.data.preferences.TaskChainState.Companion.configuredClientType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 服务器取自开始唤醒节点，不随任务勾选回退国服 */
class ConfiguredClientTypeTest {

    private fun wakeUp(client: String, enabled: Boolean = true) =
        TaskChainNode(name = "WakeUp", enabled = enabled, config = WakeUpConfig(clientType = client))

    private val fight = TaskChainNode(name = "Fight", config = FightConfig())

    @Test
    fun uncheckedWakeUp_stillDecidesClient() {
        assertEquals("txwy", configuredClientType(listOf(wakeUp("txwy", enabled = false), fight)))
    }

    @Test
    fun checkedWakeUp_winsOverEarlierUncheckedOne() {
        val nodes = listOf(wakeUp("YoStarEN", enabled = false), fight, wakeUp("YoStarJP"))
        assertEquals("YoStarJP", configuredClientType(nodes))
    }

    @Test
    fun allUnchecked_takesFirstWakeUp() {
        val nodes = listOf(wakeUp("YoStarKR", enabled = false), wakeUp("txwy", enabled = false))
        assertEquals("YoStarKR", configuredClientType(nodes))
    }

    @Test
    fun noWakeUpNode_isNull() {
        assertNull(configuredClientType(listOf(fight)))
    }
}
