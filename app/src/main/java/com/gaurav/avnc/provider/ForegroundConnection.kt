/*
 * Copyright (c) 2026  AVNC provider contributors.
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaurav.avnc.provider

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.gaurav.avnc.R
import com.gaurav.avnc.provider.instabox.ProviderApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** The real setup path cannot issue provider calls until Android confirms foreground execution. */
interface ForegroundConnection {
    suspend fun acquire()
    fun release()
}

class ProviderForegroundConnection(private val context: Context, private val requestId: Long) : ForegroundConnection {
    private var acquired = false

    override suspend fun acquire() {
        if (acquired) return
        val ready = CompletableDeferred<Unit>()
        ForegroundSetupService.pending[requestId] = ready
        try {
            ContextCompat.startForegroundService(context,
                    Intent(context, ForegroundSetupService::class.java)
                            .setAction(ForegroundSetupService.ACTION_BEGIN)
                            .putExtra(ForegroundSetupService.EXTRA_REQUEST_ID, requestId))
            withTimeout(10_000) { ready.await() }
            acquired = true
        } catch (error: Throwable) {
            release()
            if (error is TimeoutCancellationException)
                throw IllegalStateException("Android did not start the foreground connection service")
            throw error
        } finally {
            ForegroundSetupService.pending.remove(requestId)
        }
    }

    override fun release() {
        acquired = false
        ForegroundSetupService.activeRequests.remove(requestId)
        ForegroundSetupService.pending.remove(requestId)?.cancel()
        ForegroundSetupService.stopIfIdle()
    }
}

/** Android itself owns foreground elevation; no VPNService or shell/root process is used here. */
class ForegroundSetupService : Service() {
    override fun onCreate() {
        super.onCreate()
        instance = WeakReference(this)
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val id = intent?.takeIf { it.action == ACTION_BEGIN }?.getLongExtra(EXTRA_REQUEST_ID, INVALID_ID) ?: INVALID_ID
        if (id == INVALID_ID) {
            stopSelf()
            return START_NOT_STICKY
        }
        // A timed out/released request must never be re-added by a late service callback.
        val waiter = pending.remove(id)
        if (waiter == null) {
            if (!activeRequests.contains(id)) stopIfIdle()
            return START_NOT_STICKY
        }
        try {
            if (activeRequests.isEmpty())
                showForegroundNotification()
            activeRequests.add(id)
            waiter.complete(Unit)
        } catch (error: Throwable) {
            waiter.completeExceptionally(error)
            activeRequests.remove(id)
            stopIfIdle()
        }
        return START_NOT_STICKY
    }

    private fun showForegroundNotification() {
        val homeIntent = PendingIntent.getActivity(this, 0,
                Intent(this, com.gaurav.avnc.ui.home.HomeActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle(getString(R.string.provider_notification_title))
                .setContentText(getString(R.string.provider_notification_text))
                .setContentIntent(homeIntent)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, notification,
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun createChannel() {
        val channel = NotificationChannelCompat.Builder(CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_LOW)
                .setName(getString(R.string.provider_notification_channel))
                .setDescription(getString(R.string.provider_notification_channel_description))
                .setShowBadge(false)
                .build()
        NotificationManagerCompat.from(this).createNotificationChannel(channel)
    }

    private fun finishIfIdle() {
        if (activeRequests.isNotEmpty()) return
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        pending.values.forEach { it.completeExceptionally(IllegalStateException("Foreground connection service stopped")) }
        pending.clear()
        activeRequests.clear()
        instance.clear()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_BEGIN = "com.gaurav.avnc.provider.BEGIN"
        // Only a process-local integer request ID, never a token/hostname/credential, is sent in an Intent.
        const val EXTRA_REQUEST_ID = "request_id"
        private const val INVALID_ID = -1L
        private const val NOTIFICATION_ID = 5917
        private const val CHANNEL_ID = "provider_ssh_lifecycle"
        private val nextRequestId = AtomicLong(1)
        private var instance = WeakReference<ForegroundSetupService>(null)
        // The API-23+ gateway needs no API-24-only ConcurrentHashMap.newKeySet().
        val activeRequests: MutableSet<Long> = java.util.Collections.newSetFromMap(ConcurrentHashMap<Long, Boolean>())
        val pending = ConcurrentHashMap<Long, CompletableDeferred<Unit>>()

        fun newRequestId() = nextRequestId.getAndIncrement()

        fun stopIfIdle() {
            if (activeRequests.isNotEmpty()) return
            Handler(Looper.getMainLooper()).post { instance.get()?.finishIfIdle() }
        }
    }
}

/** Small platform-independent coordinator: every provider invocation follows foreground.acquire(). */
class ProviderConnectionCoordinator(
        private val prepareConnection: suspend (String, Boolean) -> com.gaurav.avnc.provider.PreparedTunnel,
        private val foreground: ForegroundConnection,
) {
    suspend fun prepare(id: String, forceTokenRefresh: Boolean = false): PreparedTunnel {
        foreground.acquire()
        return try {
            prepareConnection(id, forceTokenRefresh)
        } catch (error: Throwable) {
            foreground.release()
            throw error
        }
    }
}
