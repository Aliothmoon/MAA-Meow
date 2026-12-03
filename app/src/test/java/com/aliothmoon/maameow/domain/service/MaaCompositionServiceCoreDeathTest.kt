package com.aliothmoon.maameow.domain.service

import android.content.Context
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.data.core.CoreMountPlanner
import com.aliothmoon.maameow.data.model.LogLevel
import com.aliothmoon.maameow.data.preferences.AppSettingsManager
import com.aliothmoon.maameow.data.preferences.TaskChainState
import com.aliothmoon.maameow.domain.models.WorkerExit
import com.aliothmoon.maameow.domain.notification.LiveSessionCoordinator
import com.aliothmoon.maameow.maa.callback.SetParamsErrorSignal
import com.aliothmoon.maameow.maa.callback.SubTaskHandler
import com.aliothmoon.maameow.maa.callback.TaskChainStatusTracker
import com.aliothmoon.maameow.maa.callback.ToolboxResultCollector
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.runBlocking
import org.junit.Test

class MaaCompositionServiceCoreDeathTest {

    @Test
    fun workerDeath_logsExitAndNoKeepAliveHint() = runBlocking {
        val deaths = MutableSharedFlow<ServiceDeathInfo>(replay = 1)
        val sessionLogger = mockk<MaaSessionLogger>(relaxed = true)
        val context = mockk<Context>(relaxed = true) {
            every { applicationContext } returns mockk(relaxed = true)
            every { getString(R.string.runlog_core_terminated) } returns "TERMINATED"
            every { getString(R.string.runlog_core_exit_worker, *anyVararg()) } answers {
                "EXIT:${(args[1] as Array<*>)[0]}"
            }
        }
        createService(context, sessionLogger, deaths)

        deaths.emit(ServiceDeathInfo(ServiceDeathInfo.Cause.CORE_DIED, pid = 42, exit = WorkerExit(signaled = true, value = 11, reason = 0)))

        coVerify(timeout = 3_000) { sessionLogger.completeSessionAndWait("SERVICE_DIED") }
        coVerify { sessionLogger.appendAndWait("TERMINATED", LogLevel.ERROR) }
        coVerify { sessionLogger.appendAndWait("EXIT:terminated by signal 11 (SIGSEGV)", LogLevel.WARNING) }
        coVerify(exactly = 1) { sessionLogger.appendAndWait(any(), LogLevel.WARNING) }
    }

    private fun createService(
        context: Context,
        sessionLogger: MaaSessionLogger,
        deaths: MutableSharedFlow<ServiceDeathInfo>,
    ) = MaaCompositionService(
        context = context,
        resourceLoader = mockk(relaxed = true),
        appSettings = mockk<AppSettingsManager>(relaxed = true),
        gameMuteCoordinator = mockk(relaxed = true),
        unifiedStateDispatcher = mockk<UnifiedStateDispatcher>(relaxed = true) {
            every { serviceDiedEvent } returns deaths
        },
        sessionLogger = sessionLogger,
        appWatchdog = mockk<AppWatchdog>(relaxed = true) {
            every { appDiedEvent } returns MutableSharedFlow()
            every { displayDriftEvent } returns MutableSharedFlow()
        },
        gameFpsWatcher = mockk(relaxed = true),
        taskChainState = mockk<TaskChainState>(relaxed = true),
        subTaskHandler = mockk<SubTaskHandler>(relaxed = true),
        taskChainStatusTracker = mockk<TaskChainStatusTracker>(relaxed = true),
        notificationCenter = mockk(relaxed = true),
        liveCoordinator = mockk<LiveSessionCoordinator>(relaxed = true),
        dropsRefresher = mockk(relaxed = true),
        setParamsErrors = mockk<SetParamsErrorSignal>(relaxed = true),
        toolboxResultCollector = mockk<ToolboxResultCollector>(relaxed = true),
        coreSession = mockk(relaxed = true),
        mountPlanner = mockk<CoreMountPlanner>(relaxed = true),
        telemetry = mockk(relaxed = true),
        screenGate = mockk(relaxed = true),
        processExitJournal = mockk(relaxed = true),
        hotUpdate = mockk(relaxed = true),
    )
}
