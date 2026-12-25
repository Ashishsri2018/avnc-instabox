/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.gaurav.avnc.provider

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.CancellationException
import kotlin.test.assertFailsWith
import java.io.IOException

class ProviderConnectionCoordinatorTest {
    private class RecordingForeground(private val order: MutableList<String>) : ForegroundConnection {
        override suspend fun acquire() { order += "foreground-acquired" }
        override fun release() { order += "foreground-released" }
    }

    @Test
    fun foregroundElevationPrecedesEveryProviderPreparation() = runBlocking {
        val order = mutableListOf<String>()
        val coordinator = ProviderConnectionCoordinator(
                prepareConnection = { _, _ -> order += "provider-api"; PreparedTunnel(
                        "test", "gateway.invalid", 22, SshAuthMode.SSH_AUTH_TOKEN,
                        "synthetic-login", "", "", "", "127.0.0.1", 5901) },
                foreground = RecordingForeground(order))
        coordinator.prepare("provider-id")
        assertEquals(listOf("foreground-acquired", "provider-api"), order)
    }

    @Test
    fun failedPreparationReleasesForegroundService() = runBlocking {
        val order = mutableListOf<String>()
        val coordinator = ProviderConnectionCoordinator(
                prepareConnection = { _, _ -> order += "provider-api"; error("Synthetic provider failure") },
                foreground = RecordingForeground(order))
        runCatching { coordinator.prepare("provider-id") }
        assertEquals(listOf("foreground-acquired", "provider-api", "foreground-released"), order)
    }

    @Test
    fun preparationDoesNotSilentlyRetryMutatingProviderRequests() = runBlocking {
        val events = mutableListOf<String>()
        val coordinator = ProviderConnectionCoordinator(
                prepareConnection = { _, _ -> events += "attempt"; throw IOException("synthetic transport failure") },
                foreground = RecordingForeground(events))
        runCatching { coordinator.prepare("provider-id") }
        assertEquals(1, events.count { it == "attempt" })
    }

    @Test
    fun pendingLeaseRevocationCompletesBeforeNextPreparation() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val allowRevoke = CompletableDeferred<Unit>()
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            ProviderLeaseReleases.launch(scope, object : ProviderLease {
                override suspend fun revoke() {
                    started.complete(Unit)
                    allowRevoke.await()
                }
            })
            started.await()
            val preparing = CompletableDeferred<Unit>()
            val waiter = launch {
                ProviderLeaseReleases.awaitPending()
                preparing.complete(Unit)
            }
            yield()
            assertFalse(preparing.isCompleted)
            allowRevoke.complete(Unit)
            waiter.join()
            assertTrue(preparing.isCompleted)
        } finally {
            allowRevoke.complete(Unit)
            scope.cancel()
        }
    }

    @Test fun cancelledForegroundAcquisitionDoesNotInvokeMutatingProviderRequests() = runBlocking {
        val foreground = object : ForegroundConnection {
            override suspend fun acquire() = throw CancellationException("synthetic cancellation")
            override fun release() = Unit
        }
        assertFailsWith<CancellationException> {
            ProviderConnectionCoordinator(prepareConnection = { _, _ -> error("Provider must not run without foreground service") },
                    foreground = foreground).prepare("provider-id")
        }
        Unit
    }
}
