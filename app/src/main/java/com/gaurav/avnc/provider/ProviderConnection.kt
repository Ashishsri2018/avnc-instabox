/*
 * Copyright (c) 2026  AVNC provider contributors. SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.gaurav.avnc.provider

import android.content.Context
import com.gaurav.avnc.App
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

/** Saved state holds only provider IDs. Credentials and remote leases never enter an Intent or Parcelable. */
interface ProviderGateway {
    suspend fun prepare(id: String, forceTokenRefresh: Boolean = false): PreparedTunnel
    fun release()
}

class AndroidProviderGateway(private val context: Context) : ProviderGateway {
    private val repository by lazy {
        (context.applicationContext as? App)?.providerRepository ?: ProviderRepository(context)
    }
    private var requestId: Long? = null
    private var lease: ProviderLease? = null
    private val leaseScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override suspend fun prepare(id: String, forceTokenRefresh: Boolean): PreparedTunnel {
        releaseLease()
        // A reconnect creates a new gateway/activity; never let the old lease outlive its revocation.
        ProviderLeaseReleases.awaitPending()
        requestId?.let { existing ->
            ForegroundSetupService.activeRequests.remove(existing)
            ForegroundSetupService.stopIfIdle()
        }
        val currentId = ForegroundSetupService.newRequestId()
        requestId = currentId
        val foreground = ProviderForegroundConnection(context, currentId)
        return ProviderConnectionCoordinator(
                prepareConnection = { providerId, force -> repository.prepare(providerId, force) },
                foreground = foreground,
        ).prepare(id, forceTokenRefresh).also { lease = it.lease }
    }

    override fun release() {
        requestId?.let { ProviderForegroundConnection(context, it).release() }
        requestId = null
        releaseLease()
    }

    private fun releaseLease() {
        val revocable = lease ?: return
        lease = null
        // Do not log provider responses here: identity/token errors need not disclose secret material.
        // Best-effort revocation is supplemented by Freestyle's short server-side token expiry.
        ProviderLeaseReleases.launch(leaseScope, revocable)
    }
}

/** Process-wide handoff so a new session cannot reuse a lease whose revocation is still in flight. */
internal object ProviderLeaseReleases {
    private val pending = mutableListOf<Job>()
    private val lock = Any()

    fun launch(scope: CoroutineScope, lease: ProviderLease) {
        val job = scope.launch {
            runCatching { withTimeout(15_000) { lease.revoke() } }
        }
        synchronized(lock) { pending += job }
        job.invokeOnCompletion { synchronized(lock) { pending -= job } }
    }

    suspend fun awaitPending() {
        while (true) {
            val jobs = synchronized(lock) { pending.toList() }
            if (jobs.isEmpty()) return
            jobs.forEach { it.join() }
        }
    }
}
