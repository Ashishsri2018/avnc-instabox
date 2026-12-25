/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.gaurav.avnc.session

import com.gaurav.avnc.model.ServerProfile
import com.gaurav.avnc.vnc.UserCredential
import com.gaurav.avnc.vnc.VncClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.security.cert.X509Certificate
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class RemoteSessionTest {
    @Test
    fun replacementWaitsForDelayedCleanup() {
        val events = CopyOnWriteArrayList<String>()
        val observer = RecordingObserver(events)
        val cleanupStarted = CountDownLatch(1)
        val releaseCleanup = CountDownLatch(1)
        var attempts = 0
        val session = RemoteSession(
                observer = observer,
                connectionFactory = {
                    attempts++
                    if (attempts == 1) GatedConnection(events, cleanupStarted, releaseCleanup)
                    else ImmediateConnection(events)
                },
                logger = { _, _ -> },
        )
        val profile = ServerProfile(host = "127.0.0.1", port = 5900)

        session.start(profile)
        assertTrue(cleanupStarted.await(5, TimeUnit.SECONDS))
        assertEquals(listOf("connect", "connection-error", "cleanup-start"), events.toList())

        val retryFinished = CountDownLatch(1)
        val restartFailure = AtomicReference<Throwable?>()
        val retry = CoroutineScope(Dispatchers.Unconfined).launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                session.awaitStopped()
                session.start(profile)
            } catch (failure: Throwable) {
                restartFailure.set(failure)
            } finally {
                retryFinished.countDown()
            }
        }
        assertEquals("replacement started while cleanup was still blocked", 1L, retryFinished.count)
        assertEquals(listOf("connect", "connection-error", "cleanup-start"), events.toList())

        releaseCleanup.countDown()
        assertTrue(retryFinished.await(5, TimeUnit.SECONDS))
        runBlocking { retry.join() }
        assertTrue(observer.disconnected.await(5, TimeUnit.SECONDS))
        assertNull(restartFailure.get())
        assertEquals(2, attempts)
        assertEquals(listOf(
                "connect", "connection-error", "cleanup-start", "cleanup-end", "disconnected",
                "replacement-connect", "connection-error", "replacement-cleanup", "disconnected"), events.toList())
    }

    private class RecordingObserver(private val events: MutableList<String>) : RemoteSession.Observer {
        val disconnected = CountDownLatch(2)

        override fun onConnecting() { events += "connecting" }
        override fun onConnected(vncClient: VncClient, messenger: Messenger) { events += "connected" }
        override fun onDisconnected() {
            events += "disconnected"
            disconnected.countDown()
        }
        override fun onConnectionError(error: Throwable) { events += "connection-error" }
        override fun onWakeOnLanBroadcastError(e: Throwable) { events += "wol-error" }

        override fun getVncPassword() = ""
        override fun getVncCredentials() = UserCredential()
        override fun verifyVncServerCertificate(certificate: X509Certificate) = false
        override fun onCutTextReceived(text: String) = Unit
        override fun onFramebufferUpdated() = Unit
        override fun onFramebufferSizeChanged(width: Int, height: Int) = Unit
        override fun onPointerMoved(x: Int, y: Int) = Unit
        override fun onBell() = Unit

        override fun getKnownSshHostsFile() = File("unused-test-hosts")
        override fun confirmSshHostKeyWithUser(message: String, isNewHost: Boolean) = false
        override fun getSshPassword() = ""
        override fun getSshKeyPassword() = ""
    }

    private class GatedConnection(
            private val events: MutableList<String>,
            private val cleanupStarted: CountDownLatch,
            private val releaseCleanup: CountDownLatch,
    ) : RemoteSession.SessionConnection {
        override fun connect(profile: ServerProfile, stopRequested: () -> Boolean) {
            events += "connect"
            throw IOException("synthetic transport end")
        }

        override fun cleanup() {
            events += "cleanup-start"
            cleanupStarted.countDown()
            if (!releaseCleanup.await(5, TimeUnit.SECONDS)) throw AssertionError("cleanup gate was not released")
            events += "cleanup-end"
        }
    }

    private class ImmediateConnection(private val events: MutableList<String>) : RemoteSession.SessionConnection {
        override fun connect(profile: ServerProfile, stopRequested: () -> Boolean) {
            events += "replacement-connect"
            throw IOException("synthetic replacement end")
        }

        override fun cleanup() {
            events += "replacement-cleanup"
        }
    }
}
