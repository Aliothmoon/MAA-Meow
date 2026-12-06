package com.aliothmoon.maameow.root

import android.os.IBinder
import java.io.Closeable
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Test

class RootServiceBootstrapRegistryTest {

    private class FakeResource(private val counter: AtomicInteger) : Closeable {
        override fun close() {
            counter.incrementAndGet()
        }
    }

    private fun fakeBinder(): IBinder = Proxy.newProxyInstance(
        IBinder::class.java.classLoader,
        arrayOf(IBinder::class.java),
    ) { _, _, _ -> null } as IBinder

    @Suppress("UNCHECKED_CAST")
    private fun rewindTrackedAgeSeconds(token: String, seconds: Long) {
        val mapField = RootServiceBootstrapRegistry::class.java.getDeclaredField("trackedHandshakeFds")
        mapField.isAccessible = true
        val map = mapField.get(RootServiceBootstrapRegistry) as ConcurrentHashMap<String, Any>
        val tracked = checkNotNull(map[token]) { "tracked entry not found for $token" }
        val tsField = tracked.javaClass.getDeclaredField("createdAtNanos")
        tsField.isAccessible = true
        tsField.setLong(tracked, System.nanoTime() - TimeUnit.SECONDS.toNanos(seconds))
    }

    @Test
    fun closeHandshakeFdsClosesAllTrackedResourcesOnce() {
        val closed = AtomicInteger(0)
        val token = "test-ack-token"
        val resources = List(9) { FakeResource(closed) }

        RootServiceBootstrapRegistry.trackHandshakeFds(token, fakeBinder(), resources)
        assertEquals(0, closed.get())

        RootServiceBootstrapRegistry.closeHandshakeFds(token)
        assertEquals(9, closed.get())

        RootServiceBootstrapRegistry.closeHandshakeFds(token)
        assertEquals(9, closed.get())
    }

    @Test
    fun closeHandshakeFdsForBinderClosesOnlyDeadBinderResources() {
        val deadClosed = AtomicInteger(0)
        val aliveClosed = AtomicInteger(0)
        val deadBinder = fakeBinder()
        val aliveBinder = fakeBinder()

        RootServiceBootstrapRegistry.trackHandshakeFds("dead-token", deadBinder, List(9) { FakeResource(deadClosed) })
        RootServiceBootstrapRegistry.trackHandshakeFds("alive-token", aliveBinder, List(4) { FakeResource(aliveClosed) })

        RootServiceBootstrapRegistry.closeHandshakeFdsForBinder(deadBinder)
        assertEquals(9, deadClosed.get())
        assertEquals(0, aliveClosed.get())

        RootServiceBootstrapRegistry.closeHandshakeFds("alive-token")
        assertEquals(4, aliveClosed.get())
    }

    @Test
    fun pruneStaleHandshakeFdsClosesUnackedEntriesAfterTimeout() {
        val staleClosed = AtomicInteger(0)
        val freshClosed = AtomicInteger(0)

        RootServiceBootstrapRegistry.trackHandshakeFds("stale-token", fakeBinder(), List(3) { FakeResource(staleClosed) })
        rewindTrackedAgeSeconds("stale-token", 31)
        RootServiceBootstrapRegistry.trackHandshakeFds("fresh-token", fakeBinder(), List(2) { FakeResource(freshClosed) })

        assertEquals(3, staleClosed.get())
        assertEquals(0, freshClosed.get())

        RootServiceBootstrapRegistry.closeHandshakeFds("fresh-token")
        assertEquals(2, freshClosed.get())
    }
}
