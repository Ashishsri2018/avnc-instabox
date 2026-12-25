/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.gaurav.avnc.provider

import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class ForegroundRequestRegistryTest {
    @Test
    fun releasedRequestCannotBeActivatedByLateServiceCallback() {
        val registry = ForegroundRequestRegistry()
        val waiter = CompletableDeferred<Unit>()
        registry.register(7, waiter)
        assertSame(waiter, registry.release(7))
        waiter.cancel()

        var startedForeground = false
        assertFalse(registry.activate(7) { startedForeground = true })
        assertFalse(startedForeground)
        assertFalse(registry.isActive(7))
        assertTrue(registry.isIdle())
    }

    @Test
    fun releaseRacingActivationCannotLeaveAnActiveRequest() {
        val registry = ForegroundRequestRegistry()
        val waiter = CompletableDeferred<Unit>()
        registry.register(1, waiter)
        val activationEntered = CountDownLatch(1)
        val allowActivation = CountDownLatch(1)
        val startedForeground = AtomicBoolean(false)
        val activated = AtomicBoolean(false)

        val activationThread = Thread {
            activated.set(registry.activate(1) {
                startedForeground.set(true)
                activationEntered.countDown()
                assertTrue(allowActivation.await(5, TimeUnit.SECONDS))
            })
        }
        activationThread.start()
        assertTrue(activationEntered.await(5, TimeUnit.SECONDS))

        var releasedWaiter: CompletableDeferred<Unit>? = waiter
        val releaseStarted = CountDownLatch(1)
        val releaseThread = Thread {
            releaseStarted.countDown()
            releasedWaiter = registry.release(1)
        }
        releaseThread.start()
        assertTrue(releaseStarted.await(5, TimeUnit.SECONDS))
        val blockedUntil = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (releaseThread.state != Thread.State.BLOCKED && System.nanoTime() < blockedUntil) Thread.yield()
        assertEquals(Thread.State.BLOCKED, releaseThread.state)
        allowActivation.countDown()
        activationThread.join(5_000)
        releaseThread.join(5_000)

        assertTrue(startedForeground.get())
        assertTrue(activated.get())
        assertTrue(waiter.isCompleted)
        assertNull(releasedWaiter)
        assertFalse(registry.isActive(1))
        assertTrue(registry.isIdle())
    }

    @Test
    fun finishIfIdleDoesNotStopWhileARequestIsPendingOrActive() {
        val registry = ForegroundRequestRegistry()
        val waiter = CompletableDeferred<Unit>()
        registry.register(3, waiter)
        var stopped = false
        assertFalse(registry.finishIfIdle { stopped = true })
        assertFalse(stopped)

        assertTrue(registry.activate(3) {})
        assertTrue(registry.isActive(3))
        assertFalse(registry.finishIfIdle { stopped = true })
        assertFalse(stopped)

        assertNull(registry.release(3))
        assertTrue(registry.finishIfIdle { stopped = true })
        assertTrue(stopped)
    }
}
