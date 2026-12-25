/*
 * Copyright (c) 2026  Gaurav Ujjwal.
 *
 * SPDX-License-Identifier:  GPL-3.0-or-later
 *
 * See COPYING.txt for more details.
 */

package com.gaurav.avnc.session

import android.util.Log
import com.gaurav.avnc.model.ServerProfile
import com.gaurav.avnc.util.broadcastWoLPackets
import com.gaurav.avnc.viewmodel.service.SshClient
import com.gaurav.avnc.vnc.VncClient
import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Controls a remote session.
 *
 * Session is started with a call to [start]. It will kickoff a background thread
 * to handle the entire session. [observer] is notified about events by this thread.
 *
 * It can be stopped by calling [stop]. It will be automatically stopped when
 * remote server closes the connection  or an error occurs.
 */
class RemoteSession internal constructor(
        private val observer: Observer,
        private val connectionFactory: (() -> SessionConnection)?,
        private val logger: ((String, Throwable?) -> Unit)?,
) {
    constructor(observer: Observer) : this(observer, null, null)

    internal interface SessionConnection {
        fun connect(profile: ServerProfile, stopRequested: () -> Boolean)
        fun cleanup()
    }

    interface Observer : VncClient.Observer, SshClient.Observer {
        fun onConnecting()
        fun onConnected(vncClient: VncClient, messenger: Messenger)
        fun onDisconnected()

        fun onConnectionError(error: Throwable)
        fun onWakeOnLanBroadcastError(e: Throwable)
    }


    private val id = sessionCounter.incrementAndGet()
    private val tag = "RemoteSession[$id]"

    private var vncClient: VncClient? = null
    private var sshClient: SshClient? = null
    private var messenger: Messenger? = null
    private var testConnection: SessionConnection? = null
    private var sessionThread: Thread? = null
    private var sessionStopped: CompletableDeferred<Unit>? = null

    @Volatile
    private var stopRequested = false

    /**
     * Starts a session. After a clean disconnect, an existing provider ViewModel may start
     *     * a fresh session while retaining its opaque provider ID and in-memory credential lease.
     */
    @Synchronized
    fun start(profile: ServerProfile) {
        // start() still cannot overlap an active receiver. Provider retry occurs after onDisconnected.
        check(sessionThread?.isAlive != true) { "Cannot overlap two active sessions" }

        log("Requesting session start")
        stopRequested = false
        val stopped = CompletableDeferred<Unit>()
        sessionStopped = stopped
        val receiver = startSession(profile, stopped)
        sessionThread = receiver
        receiver.start()
    }

    @Synchronized
    fun stop() {
        if (sessionThread?.isAlive != true)
            return // Already stopped

        log("Requesting session stop")
        stopRequested = true
    }

    suspend fun awaitStopped() {
        val stopped = synchronized(this) {
            if (sessionThread?.isAlive == true) sessionStopped else null
        }
        stopped?.await()
    }


    /******************************************************************************************/

    private fun startSession(profile: ServerProfile, stopped: CompletableDeferred<Unit>): Thread {
        return thread(start = false, name = tag) {
            try {
                log("Session started")
                val result = runCatching { startConnection(profile) }
                runCatching {
                    result.onFailure {
                        if (!stopRequested) {
                            logE("Connection error", it)
                            observer.onConnectionError(it)
                        }
                    }
                }.onFailure { log("Error handling connection error: $it") }

                runCatching { stopSession() }.onFailure { log("Error stopping session: $it") }

                log("Disconnected from server")
                runCatching { observer.onDisconnected() }.onFailure { log("Error handling connection end: $it") }
            } catch (error: Throwable) {
                log("Error ending session: $error")
            } finally {
                synchronized(this@RemoteSession) {
                    if (sessionThread === Thread.currentThread()) {
                        sessionThread = null
                        sessionStopped = null
                    }
                }
                stopped.complete(Unit)
            }
        }
    }


    private fun startConnection(profile: ServerProfile) {
        val factory = connectionFactory
        if (factory != null) {
            val connection = factory()
            testConnection = connection
            connection.connect(profile) { stopRequested }
            return
        }
        log("Preparing clients")
        vncClient = VncClient(observer)
        sshClient = SshClient(observer)
        configureClient(vncClient!!, profile)

        handleWoL(profile)
        connect(profile, vncClient!!, sshClient!!)
    }


    private fun connect(profile: ServerProfile, vncClient: VncClient, sshClient: SshClient) {
        log("Connecting to server")
        observer.onConnecting()

        when (profile.channelType) {
            ServerProfile.CHANNEL_TCP ->
                vncClient.connect(profile.host, profile.port)

            ServerProfile.CHANNEL_SSH_TUNNEL ->
                sshClient.openTunnel(profile).use {
                    vncClient.connect(it.host, it.port)
                }

            else -> throw IllegalStateException("Unknown Channel: ${profile.channelType}")
        }

        messenger = Messenger(vncClient)

        log("Connected to server")
        observer.onConnected(vncClient, messenger!!)

        messageLoop(vncClient)
    }

    private fun messageLoop(vncClient: VncClient) {
        log("Running message loop")
        while (!stopRequested)
            vncClient.processServerMessage()
    }

    private fun stopSession() {
        val connection = testConnection
        if (connectionFactory != null) {
            testConnection = null
            connection?.cleanup()
            log("Session stopped")
            return
        }
        messenger?.shutdown()
        vncClient?.cleanup()
        sshClient?.close()

        messenger = null
        vncClient = null
        sshClient = null
        log("Session stopped")
    }


    /*********************************************************************************/

    private fun configureClient(vncClient: VncClient, profile: ServerProfile) {
        vncClient.configure(profile.securityType, true  /* Hardcoded to true */,
                            profile.imageQuality, profile.useRawEncoding)

        if (profile.useRepeater)
            vncClient.setupRepeater(profile.idOnRepeater)

        vncClient.setInputDisabled(profile.viewMode == ServerProfile.VIEW_MODE_NO_INPUT)
        vncClient.setFrameBufferUpdatesPaused(profile.viewMode == ServerProfile.VIEW_MODE_NO_VIDEO)
    }

    private fun handleWoL(profile: ServerProfile) {
        if (!profile.enableWol)
            return

        log("Sending WoL magic packet")
        runCatching { broadcastWoLPackets(profile.wolMAC, profile.wolBroadcastAddress, profile.wolPort) }
                .onFailure {
                    logE("WoL broadcast error: ${it.message}", it)
                    observer.onWakeOnLanBroadcastError(it)
                }
    }

    private fun log(msg: String) {
        val sink = logger
        if (sink != null) sink(msg, null) else Log.i(tag, msg)
    }

    private fun logE(msg: String, e: Throwable?) {
        val sink = logger
        if (sink != null) sink(msg, e) else Log.e(tag, msg, e)
    }

    companion object {
        private val sessionCounter = AtomicInteger(0)
    }
}