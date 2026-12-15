package com.aliothmoon.maameow.remote.worker

import android.os.DeadObjectException
import android.os.IBinder
import com.aliothmoon.maameow.ICoreEventCallback
import com.aliothmoon.maameow.remote.CoreEvent
import com.aliothmoon.maameow.third.Ln
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test

/** 冻结期间 oneway 投递抛 DeadObjectException 不应永久置空回调，只有 binder 真死才清 */
class CoreHostImplTest {

    private val warnings = mutableListOf<String>()

    @Before
    fun setUp() {
        every { Ln.w(any()) } answers { warnings += firstArg<String>() }
    }

    @Test
    fun frozenAppDeadObjectOnEvent_keepsCallbackAndResumesAfterThaw() {
        val log = CoreEventLog()
        val dispatcher = CoreEventDispatcher()
        val binder = mockk<IBinder> { every { isBinderAlive } returns true }
        val received = mutableListOf<CoreEvent>()
        var frozen = true
        val cb = mockk<ICoreEventCallback>(relaxed = true) {
            every { asBinder() } returns binder
            every { onEvent(any()) } answers {
                if (frozen) throw DeadObjectException("Transaction failed on small parcel")
                received += firstArg<CoreEvent>()
            }
        }

        dispatcher.setCallback(cb)
        dispatcher.deliver(log.append(4, """{"what":"Connect","details":{"ret":true}}"""))
        assertEquals(0, received.size)
        assertEquals(1, warnings.size)
        assertTrue(warnings[0].contains("alive=true"))

        // 解冻后下一条事件应继续推送，不需重新注册回调
        frozen = false
        dispatcher.deliver(log.append(4, """{"what":"Connect","details":{"ret":true}}"""))
        assertEquals(listOf(2L), received.map { it.seq })
        // 冻结期漏掉的第 1 条仍在环中可补拉
        assertEquals(listOf(1L, 2L), log.since(0).map { it.seq })
    }

    @Test
    fun frozenAppDeadObjectOnDebugChanged_doesNotDropEventCallback() {
        val log = CoreEventLog()
        val dispatcher = CoreEventDispatcher()
        val binder = mockk<IBinder> { every { isBinderAlive } returns true }
        val received = mutableListOf<CoreEvent>()
        val cb = mockk<ICoreEventCallback>(relaxed = true) {
            every { asBinder() } returns binder
            every { onDebugChanged() } throws DeadObjectException()
            every { onEvent(any()) } answers { received += firstArg<CoreEvent>() }
        }

        dispatcher.setCallback(cb)
        dispatcher.notifyDebugChanged()
        dispatcher.deliver(log.append(4, """{"what":"Connect","details":{"ret":true}}"""))

        assertEquals(listOf(1L), received.map { it.seq })
    }

    @Test
    fun trulyDeadBinder_clearsCallback() {
        val log = CoreEventLog()
        val dispatcher = CoreEventDispatcher()
        val binder = mockk<IBinder> { every { isBinderAlive } returns false }
        val cb = mockk<ICoreEventCallback>(relaxed = true) {
            every { asBinder() } returns binder
            every { onEvent(any()) } throws DeadObjectException()
        }

        dispatcher.setCallback(cb)
        dispatcher.deliver(log.append(4, "{}"))
        dispatcher.deliver(log.append(4, "{}"))

        // 第一次发现 binder 真死即置空，第二次不再调用死代理
        verify(exactly = 1) { cb.onEvent(any()) }
        assertEquals(1, warnings.size)
        assertTrue(warnings[0].contains("cleared"))
    }

    companion object {
        @JvmStatic
        @BeforeClass
        fun mockStatics() = mockkStatic(Ln::class)

        @JvmStatic
        @AfterClass
        fun unmockStatics() = unmockkStatic(Ln::class)
    }
}
