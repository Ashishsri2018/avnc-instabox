/*
 * Copyright (c) 2026  AVNC provider contributors.
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaurav.avnc.provider.freestyle

import com.gaurav.avnc.provider.PreparedTunnel
import com.gaurav.avnc.provider.ProviderMachine
import com.gaurav.avnc.provider.ProviderSecrets
import com.gaurav.avnc.provider.ProviderSettings
import com.gaurav.avnc.provider.SshAuthMode
import com.gaurav.avnc.provider.endpoint
import com.gaurav.avnc.provider.cacheScope
import com.gaurav.avnc.provider.instabox.ProviderProtocolApi
import com.gaurav.avnc.provider.instabox.ProviderHttpException
import com.gaurav.avnc.provider.instabox.InstaboxTransportException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

private val TRANSIENT_HTTP_STATUSES = setOf(429, 500, 502, 503, 504)

/** Explicit Freestyle v5 identity lifecycle. Never fall back to an Instabox endpoint for this protocol. */
interface FreestyleApi {
    suspend fun getVm(key: String, idOrSlug: String): FreestyleVm
    suspend fun startVm(key: String, id: String): FreestyleVm
    suspend fun pauseVm(key: String, id: String): FreestyleVm
    suspend fun createIdentity(key: String): String
    suspend fun grantVm(key: String, identityId: String, vmId: String)
    suspend fun issueToken(key: String, identityId: String, expiresAt: String): String
    suspend fun deleteIdentity(key: String, identityId: String)
}

@Serializable
data class FreestyleVm(val id: String, val state: String)
@Serializable private data class IdentityResponse(val id: String)
@Serializable private data class IdentityTokenResponse(val token: String)
@Serializable internal data class FreestyleErrorBody(val message: String? = null, val error: String? = null)

@Serializable
data class FreestyleLeaseState(
        val identityId: String,
        val vmId: String,
        val token: String,
        val expiryMs: Long,
) {
    override fun toString() = "FreestyleLeaseState(<redacted>)"
}

/** Keystore-backed in production; tests may provide an isolated process-local implementation. */
interface FreestyleLeaseStore {
    suspend fun load(cacheScope: String): FreestyleLeaseState?
    suspend fun save(cacheScope: String, lease: FreestyleLeaseState)
    /** An old lease must never remove a newer identity's saved credentials. */
    suspend fun clear(cacheScope: String, expectedIdentityId: String? = null)
}

/** Short-lived identity/token bundle whose string representation never discloses its credential fields. */
class FreestyleIdentityLease internal constructor(
        private val revokeAction: suspend () -> Unit,
    ) : com.gaurav.avnc.provider.ProviderLease {
    override suspend fun revoke() {
        // Only this lease's own identity is cleared. The token has a short server-side expiry if revocation fails.
        revokeAction()
    }
}

class FreestyleProvider(
        private val factory: (URI) -> FreestyleApi = ::HttpFreestyleApi,
        private val clock: () -> Long = System::currentTimeMillis,
        private val waiter: suspend (Long) -> Unit = ::delay,
        private val vmDeadlineMs: Long = 180_000,
        private val leaseStore: FreestyleLeaseStore? = null,
) {
    private data class ActiveIdentity(val cacheScope: String, val identityId: String)

    private val mutex = Mutex()
    private val activeIdentities = mutableSetOf<ActiveIdentity>()

    suspend fun discover(settings: ProviderSettings, secrets: ProviderSecrets): List<ProviderMachine> {
        val vm = api(settings).getVm(key(secrets), settings.machineId)
        return listOf(ProviderMachine(vm.id, vm.id, vm.state))
    }

    suspend fun prepare(settings: ProviderSettings, secrets: ProviderSecrets,
                        forceTokenRefresh: Boolean = false): PreparedTunnel = mutex.withLock {
        require(settings.sshHost.isNotBlank()) { "Freestyle SSH gateway is required" }
        require(settings.vncPort in 1..65535 && settings.sshPort in 1..65535) { "Invalid SSH/VNC port" }
        val api = api(settings)
        val key = key(secrets)
        require(settings.machineId.isNotBlank()) { "Freestyle VM ID or slug is required" }
        val cacheScope = settings.cacheScope(key)
        val stored = leaseStore?.load(cacheScope)
        val storedActive = stored != null &&
                ActiveIdentity(cacheScope, stored.identityId) in activeIdentities
        val reusable = stored?.takeIf {
            !forceTokenRefresh && !storedActive && it.expiryMs > clock() + REUSE_MARGIN_MS
        }
        // Resolve a slug before creating/revoking an identity. A cached lease belongs only to this resolved VM.
        val vm = awaitRunning(api, key, settings.machineId)
        if (stored != null && !storedActive &&
                (forceTokenRefresh || reusable == null || reusable.vmId != vm.id)) {
            runCatching { api.deleteIdentity(key, stored.identityId) }
            leaseStore?.clear(cacheScope, stored.identityId)
        }
        if (reusable != null && reusable.vmId == vm.id) {
            val tunnel = prepared(settings, vm.id, reusable.token, reusable.expiryMs,
                    lease(api, key, cacheScope, reusable.identityId),
                    secrets.vncPassword.orEmpty())
            activeIdentities += ActiveIdentity(cacheScope, reusable.identityId)
            return@withLock tunnel
        }
        // Slugs are never used in the grant or token login, even if discovery used one.
        val identity = api.createIdentity(key)
        try {
            api.grantVm(key, identity, vm.id)
            val expiry = clock() + TOKEN_TTL_MS
            val token = api.issueToken(key, identity, rfc3339(expiry))
            leaseStore?.save(cacheScope, FreestyleLeaseState(identity, vm.id, token, expiry))
            val tunnel = prepared(settings, vm.id, token, expiry,
                    lease(api, key, cacheScope, identity),
                    secrets.vncPassword.orEmpty())
            activeIdentities += ActiveIdentity(cacheScope, identity)
            tunnel
        } catch (failure: Throwable) {
            // Revoke a just-created identity even if app/activity cancellation reached this coroutine.
            // The remote token's bounded lifetime remains the fallback for process death/network loss.
            withContext(NonCancellable) {
                leaseStore?.clear(cacheScope, identity)
                val cleanup = runCatching { api.deleteIdentity(key, identity) }
                cleanup.exceptionOrNull()?.let(failure::addSuppressed)
            }
            throw failure
        }
    }

    suspend fun pause(settings: ProviderSettings, secrets: ProviderSecrets): String = mutex.withLock {
        val api = api(settings)
        val key = key(secrets)
        require(settings.machineId.isNotBlank()) { "Freestyle VM ID or slug is required" }
        val deadline = clock() + vmDeadlineMs
        var vm = retryingRead(deadline) { api.getVm(key, settings.machineId) }
        while (vm.state == "starting" || vm.state == "pausing") {
            waitFor(START_POLL_INTERVAL_MS, deadline, "Freestyle VM did not become ready to pause")
            vm = retryingRead(deadline) { api.getVm(key, vm.id) }
        }
        if (vm.state == "paused" || vm.state == "stopped") return@withLock vm.state
        if (vm.state != "running") throw IOException("Freestyle VM cannot be paused while it is ${vm.state}")
        vm = api.pauseVm(key, vm.id)
        while (vm.state == "pausing" || vm.state == "running" || vm.state == "starting") {
            waitFor(START_POLL_INTERVAL_MS, deadline, "Freestyle VM did not become paused")
            vm = retryingRead(deadline) { api.getVm(key, vm.id) }
        }
        when (vm.state) {
            "paused", "stopped" -> return@withLock vm.state
            else -> throw IOException("Freestyle VM cannot be paused while it is ${vm.state}")
        }
    }

    /** Best-effort revocation of a persisted lease when the saved provider is replaced or deleted. */
    suspend fun revokeStoredLease(settings: ProviderSettings, secrets: ProviderSecrets) {
        val store = leaseStore ?: return
        val key = secrets.apiKey.orEmpty()
        val scope = settings.cacheScope(key)
        val identity = mutex.withLock {
            val stored = store.load(scope)
            if (stored == null) {
                store.clear(scope)
                return@withLock null
            }
            activeIdentities.remove(ActiveIdentity(scope, stored.identityId))
            store.clear(scope, stored.identityId)
            stored.identityId.takeIf { key.isNotBlank() }
        }
        if (identity != null) runCatching { api(settings).deleteIdentity(key, identity) }
    }

    private fun lease(api: FreestyleApi, key: String, cacheScope: String, identityId: String) =
            FreestyleIdentityLease { releaseIdentity(api, key, cacheScope, identityId) }

    private suspend fun releaseIdentity(api: FreestyleApi, key: String, cacheScope: String, identityId: String) {
        mutex.withLock {
            activeIdentities.remove(ActiveIdentity(cacheScope, identityId))
            leaseStore?.clear(cacheScope, identityId)
        }
        api.deleteIdentity(key, identityId)
    }

    private fun prepared(settings: ProviderSettings, vmId: String, token: String, expiry: Long,
                         lease: FreestyleIdentityLease, vncPassword: String) = PreparedTunnel(
            profileName = settings.label.ifBlank { vmId },
            sshHost = settings.sshHost,
            sshPort = settings.sshPort,
            authMode = SshAuthMode.SSH_AUTH_TOKEN,
            username = "$vmId+${settings.sshUsername.ifBlank { "root" }}:$token",
            password = "",
            privateKey = "",
            hostKeyFingerprint = settings.hostKeyFingerprint,
            vncHost = settings.vncHost,
            vncPort = settings.vncPort,
            vncPassword = vncPassword,
            expiryMs = expiry,
            canRefreshToken = true,
            lease = lease,
            imageQuality = settings.imageQuality,
            useRawEncoding = settings.useRawEncoding,
            desktopWidth = settings.width,
            desktopHeight = settings.height,
    )

    private suspend fun awaitRunning(api: FreestyleApi, key: String, machineId: String): FreestyleVm {
        val deadline = clock() + vmDeadlineMs
        var delayMs = START_POLL_INTERVAL_MS
        // The GET also resolves a slug to the VM ID used for grant and SSH login.
        var machine = retryingRead(deadline) { api.getVm(key, machineId) }
        while (true) {
            when (machine.state) {
                "running" -> return machine
                "stopped", "paused" -> {
                    machine = startWithRetry(api, key, machine.id, deadline)
                    if (machine.state == "running") return machine
                }
                "starting", "pausing" -> { /* Wait for the transitional state to settle. */ }
                else -> throw IOException("Freestyle VM cannot be started while it is ${machine.state}")
            }
            waitFor(delayMs, deadline, "Freestyle VM did not become running")
            delayMs = (delayMs * 2).coerceAtMost(MAX_START_POLL_INTERVAL_MS)
            machine = retryingRead(deadline) { api.getVm(key, machine.id) }
        }
    }

    private suspend fun startWithRetry(api: FreestyleApi, key: String, vmId: String, deadline: Long): FreestyleVm {
        var attempt = 0
        while (true) {
            try {
                return api.startVm(key, vmId)
            } catch (error: com.gaurav.avnc.provider.instabox.InstaboxException) {
                if (!isRetryable(error)) throw error
                val retryAfterMs = error.error.retryAfterSeconds?.takeIf { it > 0 }?.times(1_000L)
                val fallbackMs = (START_POLL_INTERVAL_MS * (1L shl attempt.coerceAtMost(3)))
                        .coerceAtMost(MAX_START_POLL_INTERVAL_MS)
                attempt++
                waitFor((retryAfterMs ?: fallbackMs).coerceAtLeast(MIN_RETRY_DELAY_MS), deadline,
                        "Freestyle VM could not be started")
            }
        }
    }

    private suspend fun <T> retryingRead(deadline: Long, action: suspend () -> T): T {
        var attempt = 0
        while (true) {
            val retryDelayMs = try {
                return action()
            } catch (error: com.gaurav.avnc.provider.instabox.InstaboxException) {
                if (!isRetryable(error)) throw error
                val retryAfterMs = error.error.retryAfterSeconds?.takeIf { it > 0 }?.times(1_000L)
                val fallbackMs = (START_POLL_INTERVAL_MS * (1L shl attempt.coerceAtMost(3)))
                        .coerceAtMost(MAX_START_POLL_INTERVAL_MS)
                attempt++
                (retryAfterMs ?: fallbackMs).coerceAtLeast(MIN_RETRY_DELAY_MS)
            } catch (_: InstaboxTransportException) {
                val fallbackMs = (START_POLL_INTERVAL_MS * (1L shl attempt.coerceAtMost(3)))
                        .coerceAtMost(MAX_START_POLL_INTERVAL_MS)
                attempt++
                fallbackMs.coerceAtLeast(MIN_RETRY_DELAY_MS)
            }
            waitFor(retryDelayMs, deadline, "Freestyle VM remained unavailable")
        }
    }

    private fun isRetryable(error: com.gaurav.avnc.provider.instabox.InstaboxException) = error.error.retryable ||
            error.status in TRANSIENT_HTTP_STATUSES

    private suspend fun waitFor(durationMs: Long, deadline: Long, message: String) {
        val now = clock()
        if (now >= deadline) throw java.net.SocketTimeoutException(message)
        waiter(durationMs.coerceAtMost((deadline - now).coerceAtLeast(1L)))
        if (clock() >= deadline) throw java.net.SocketTimeoutException(message)
    }

    private fun api(settings: ProviderSettings) = factory(settings.endpoint())
    private fun key(secrets: ProviderSecrets) = secrets.apiKey.orEmpty().also { require(it.isNotBlank()) { "API key is required" } }

    companion object {
        const val TOKEN_TTL_MS = 15 * 60_000L
        private const val REUSE_MARGIN_MS = 30_000L
        private const val START_POLL_INTERVAL_MS = 500L
        private const val MAX_START_POLL_INTERVAL_MS = 2_000L
        private const val MIN_RETRY_DELAY_MS = 100L
        fun rfc3339(timeMs: Long): String = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(Date(timeMs))
    }
}

class HttpFreestyleApi(endpoint: URI) : FreestyleApi {
    private val endpoint = ProviderProtocolApi.requireEndpoint(endpoint)
    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun getVm(key: String, idOrSlug: String): FreestyleVm =
            request(key, "GET", "/v5/vms/${escape(idOrSlug)}").let { json.decodeFromString(it) }

    override suspend fun startVm(key: String, id: String): FreestyleVm =
            request(key, "POST", "/v5/vms/${escape(id)}/start").let { json.decodeFromString(it) }

    override suspend fun pauseVm(key: String, id: String): FreestyleVm =
            request(key, "POST", "/v5/vms/${escape(id)}/pause").let { json.decodeFromString(it) }

    override suspend fun createIdentity(key: String): String =
            request(key, "POST", "/v5/identities", "{}").let { json.decodeFromString<IdentityResponse>(it).id }

    override suspend fun grantVm(key: String, identityId: String, vmId: String) {
        val body = buildJsonObject { put("vmId", vmId) }.toString()
        request(key, "POST", "/v5/identities/${escape(identityId)}/permissions/vm", body)
    }

    override suspend fun issueToken(key: String, identityId: String, expiresAt: String): String =
            request(key, "POST", "/v5/identities/${escape(identityId)}/tokens",
                    buildJsonObject { put("expiresAt", expiresAt) }.toString())
                    .let { json.decodeFromString<IdentityTokenResponse>(it).token }

    override suspend fun deleteIdentity(key: String, identityId: String) {
        request(key, "DELETE", "/v5/identities/${escape(identityId)}")
    }

    private suspend fun request(key: String, method: String, path: String, body: String? = null): String {
        val url = ProviderProtocolApi.resolve(endpoint, path)
        try {
            return ProviderProtocolApi.execute("Freestyle", url, method, body) { request ->
                request.setRequestProperty("Authorization", "Bearer $key")
            }
        } catch (error: ProviderHttpException) {
            val body = error.fromOrElse({ json.decodeFromString<FreestyleErrorBody>(it) }) {
                FreestyleErrorBody(message = "Freestyle request failed (HTTP ${error.status})")
            }
            throw com.gaurav.avnc.provider.instabox.InstaboxException(error.status, com.gaurav.avnc.provider.instabox.InstaboxError(
                    code = "freestyle_error",
                    message = body.message ?: body.error ?: "Freestyle rejected request",
                    retryable = error.status in TRANSIENT_HTTP_STATUSES,
                    retryAfterSeconds = error.retryAfterSeconds))
        }
    }

    private fun escape(value: String) = URLEncoder.encode(value, "UTF-8").replace("+", "%20")
}
