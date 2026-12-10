package com.aliothmoon.maameow.koin

import android.app.Application
import android.content.Context
import android.content.pm.ApplicationInfo
import com.aliothmoon.maameow.data.achievement.PallasDebugEasterEgg
import com.aliothmoon.maameow.data.achievement.PallasDrunkState
import com.aliothmoon.maameow.data.config.MaaPathConfig
import com.aliothmoon.maameow.data.datasource.ResourcePackRepacker
import com.aliothmoon.maameow.data.resource.MaaFileSystem
import com.aliothmoon.maameow.domain.launch.LaunchPipeline
import com.aliothmoon.maameow.domain.launch.ScheduleWaker
import com.aliothmoon.maameow.domain.service.DeviceShutdown
import com.aliothmoon.maameow.utils.log.LogTreeHolder
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.koin.android.ext.koin.androidContext
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import org.koin.test.verify.definition
import org.koin.test.verify.injectedParameters
import org.koin.test.verify.verify
import java.io.File

/**
 * 静态 + 运行期双重校验 Koin 依赖图，防止 singleOf(::Class) 因默认构造参数解析出 Function0 等导致启动崩溃
 */
class AppModuleVerifyTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun allModules_dependencyGraph_isClosed() {
        val all = module { includes(appModule, useCaseModule, viewModelModule, floatingWindowModule) }
        all.verify(
            extraTypes = listOf(
                Application::class,
                Context::class,
                androidx.datastore.core.DataStore::class,
            ),
            // 构造器里的 lambda 参数由模块内联提供，静态校验需显式放行
            injections = injectedParameters(
                definition<LaunchPipeline>(Function0::class, Function1::class, Function2::class),
                definition<ScheduleWaker>(Function0::class, Function1::class),
                definition<DeviceShutdown>(Function0::class, Function2::class),
                // 彩蛋触发参数按构建类型内联，不进依赖图
                definition<PallasDrunkState>(PallasDebugEasterEgg::class),
            ),
        )
    }

    @Test
    fun startupCriticalSingletons_instantiateAtRuntime() {
        val filesDir = tempFolder.newFolder("files")
        val cacheDir = tempFolder.newFolder("cache")
        val extDir = tempFolder.newFolder("ext")
        val appInfo = ApplicationInfo().apply {
            sourceDir = File(filesDir, "base.apk").absolutePath
        }
        val app = mockk<Application>(relaxed = true) {
            every { applicationContext } returns this
            every { this@mockk.filesDir } returns filesDir
            every { this@mockk.cacheDir } returns cacheDir
            every { getExternalFilesDir(null) } returns extDir
            every { applicationInfo } returns appInfo
            every { packageName } returns "com.aliothmoon.maameow.dev"
        }

        val koinApp = koinApplication {
            androidContext(app)
            modules(appModule, useCaseModule, viewModelModule, floatingWindowModule)
        }
        try {
            assertNotNull(koinApp.koin.get<MaaPathConfig>())
            assertNotNull(koinApp.koin.get<MaaFileSystem>())
            assertNotNull(koinApp.koin.get<ResourcePackRepacker>())
            assertNotNull(koinApp.koin.get<LogTreeHolder>())
        } finally {
            koinApp.close()
        }
    }
}
