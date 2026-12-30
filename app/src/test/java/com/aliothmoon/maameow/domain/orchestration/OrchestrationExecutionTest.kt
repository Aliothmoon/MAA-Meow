package com.aliothmoon.maameow.domain.orchestration

import com.aliothmoon.maameow.data.model.FightConfig
import com.aliothmoon.maameow.data.model.TaskChainNode
import com.aliothmoon.maameow.data.model.WakeUpConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OrchestrationExecutionTest {

    private fun wakeUp(account: String, enabled: Boolean = true, clientType: String = "Official") =
        TaskChainNode(
            name = "WakeUp",
            enabled = enabled,
            config = WakeUpConfig(clientType = clientType, accountName = account),
        )

    @Test
    fun effectiveWakeUp_ignoresDisabledNodes() {
        val chain = listOf(
            wakeUp("disabled-account", enabled = false),
            TaskChainNode(name = "Fight", config = FightConfig()),
        )
        assertNull(OrchestrationExecution.effectiveWakeUp(chain))
    }

    @Test
    fun effectiveWakeUp_takesFirstEnabledNode() {
        val chain = listOf(
            wakeUp("disabled", enabled = false),
            wakeUp("first-enabled", enabled = true),
            wakeUp("second-enabled", enabled = true),
        )
        val config = OrchestrationExecution.effectiveWakeUp(chain) as WakeUpConfig
        assertEquals("first-enabled", config.accountName)
    }
}
