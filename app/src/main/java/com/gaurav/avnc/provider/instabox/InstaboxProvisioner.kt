/*
 * Copyright (c) 2026  AVNC for Instabox contributors.
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaurav.avnc.provider.instabox

import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.Calendar
import java.util.GregorianCalendar
import java.util.TimeZone

/** Persistence boundary implemented with Keystore-backed storage on Android. */
interface TokenCache {
    suspend fun load(cacheScope: String): EmbeddedToken?
    suspend fun save(token: EmbeddedToken, cacheScope: String = token.machineId)
    suspend fun clear(cacheScope: String)
}

data class ConnectionOptions(
        val machineId: String,
        val vncHost: String = "127.0.0.1",
        val vncPort: Int = 5901,
        val width: Int = 1280,
        val height: Int = 800,
        // A cache scope includes endpoint and identity; a machine ID alone must not span providers.
        val cacheScope: String = machineId,
)

data class ConnectionPolicy(
        val machineDeadlineMs: Long = 120_000,
        val operationDeadlineMs: Long = 180_000,
        val desktopDeadlineMs: Long = 300_000,
        val tokenExpiryMarginMs: Long = 300_000,
        val tokenTtlSeconds: Long = 86_400,
        val pollIntervalMs: Long = 750,
) {
    init {
        require(machineDeadlineMs > 0 && operationDeadlineMs > 0 && desktopDeadlineMs > 0)
        require(tokenExpiryMarginMs >= 0 && pollIntervalMs > 0)
        require(tokenTtlSeconds in 1..2_592_000)
    }
}

/** Coordinates one provider connection. State-changing token creation is never blindly retried. */
class InstaboxProvisioner(
        private val api: ProviderApi,
        private val tokenCache: TokenCache,
        private val policy: ConnectionPolicy = ConnectionPolicy(),
        private val clock: () -> Long = System::currentTimeMillis,
        private val waiter: suspend (Long) -> Unit = ::delay,
) {
    private val tokenMutex = Mutex()

    suspend fun prepare(apiKey: String, options: ConnectionOptions): PreparedConnection {
        require(options.machineId.isNotBlank()) { "Select a provider machine or enter its ID" }
        require(options.vncHost.isNotBlank()) { "A VNC target host is required" }
        require(options.vncPort in 1..65535) { "Invalid VNC target port" }
        val machine = prepareMachine(apiKey, options.machineId)
        prepareDesktop(apiKey, options)
        val token = prepareToken(apiKey, options.machineId, options.cacheScope)
        return PreparedConnection(machine, token, options.vncHost, options.vncPort)
    }

    suspend fun prepareMachine(apiKey: String, machineId: String): Machine {
        val deadline = deadline(policy.machineDeadlineMs)
        var delayMs = policy.pollIntervalMs
        while (true) {
            val machine = retryingRead(deadline) { api.getMachine(apiKey, machineId) }
            when (machine.state) {
                "running" -> return machine
                "stopped", "suspended" -> {
                    val operation = try {
                        if (machine.state == "stopped") api.startMachine(apiKey, machineId)
                        else api.resumeMachine(apiKey, machineId)
                    } catch (e: InstaboxException) {
                        // Query the actual machine state instead of equating conflict with ready.
                        if (e.error.code != "operation_conflict") throw e
                        e.error.operationId?.let { MachineOperation(it, machineId, "operation", "running") }
                    }
                    val completed = operation?.let { awaitTerminalOperation(apiKey, it) }
                    completed?.machine?.takeIf { it.state == "running" }?.let { return it }
                    if (completed != null) {
                        // A succeeded start/resume means the machine is almost ready; confirm quickly.
                        wait(FAST_CONFIRM_DELAY_MS, deadline, "Machine did not become ready")
                        delayMs = policy.pollIntervalMs
                        continue
                    }
                }
                !in TRANSITIONAL_STATES -> throw IOException("Machine cannot be started while it is ${machine.state}")
            }
            wait(delayMs, deadline, "Machine did not become ready")
            delayMs = (delayMs * 2).coerceAtMost(MAX_POLL_INTERVAL_MS)
        }
    }

    suspend fun pauseMachine(apiKey: String, machineId: String): String {
        val deadline = deadline(policy.machineDeadlineMs)
        var delayMs = policy.pollIntervalMs
        var waitBeforeRead = false
        while (true) {
            if (waitBeforeRead) {
                wait(delayMs, deadline, "Machine did not settle for pause")
                delayMs = (delayMs * 2).coerceAtMost(MAX_POLL_INTERVAL_MS)
            }
            val machine = retryingRead(deadline) { api.getMachine(apiKey, machineId) }
            when (machine.state) {
                "stopped", "suspended" -> return machine.state
                "running" -> {
                    val operation = try {
                        api.suspendMachine(apiKey, machineId)
                    } catch (e: InstaboxException) {
                        if (e.error.code != "operation_conflict") throw e
                        e.error.operationId?.let { MachineOperation(it, machineId, "suspend", "running") }
                    }
                    if (operation != null) {
                        val completed = awaitTerminalOperation(apiKey, operation)
                        completed.machine?.state?.takeIf { it == "stopped" || it == "suspended" }?.let { return it }
                        return "suspended"
                    }
                    waitBeforeRead = true
                    delayMs = policy.pollIntervalMs
                }
                in TRANSITIONAL_STATES -> waitBeforeRead = true
                else -> throw IOException("Machine cannot be paused while it is ${machine.state}")
            }
        }
    }

    private suspend fun awaitTerminalOperation(apiKey: String, initial: MachineOperation): MachineOperation {
        if (initial.state == "succeeded") return initial
        if (initial.state in FAILED_STATES) throw operationFailure(initial)
        val deadline = deadline(policy.operationDeadlineMs)
        var current = initial
        var fallbackDelayMs = policy.pollIntervalMs
        while (true) {
            if (clock() >= deadline)
                throw SocketTimeoutException("Provider operation ${current.type} did not finish within the configured deadline")
            val longPollStartedAt = clock()
            // GET /v1/operations/{id}?wait=25s is a long poll: loop immediately on each returned change.
            current = retryingRead(deadline) { api.awaitOperation(apiKey, current.id) }
            when {
                current.state == "succeeded" -> return current
                current.state in FAILED_STATES -> throw operationFailure(current)
            }
            // A proxy/timeout or non-long-polling server can return early; back off instead of spinning.
            if (clock() - longPollStartedAt < LONG_POLL_RETURN_THRESHOLD_MS) {
                wait(fallbackDelayMs, deadline, "Provider operation ${current.type} did not respond to long-poll")
                fallbackDelayMs = (fallbackDelayMs * 2).coerceAtMost(MAX_POLL_INTERVAL_MS)
            } else {
                fallbackDelayMs = policy.pollIntervalMs
            }
        }
    }

    private fun operationFailure(operation: MachineOperation) = InstaboxException(409, InstaboxError(
            code = operation.error?.code ?: "operation_failed",
            message = "Provider operation ${operation.type} ended in state ${operation.state}",
            operationId = operation.id,
    ))

    suspend fun prepareDesktop(apiKey: String, options: ConnectionOptions) {
        val deadline = deadline(policy.desktopDeadlineMs)
        var delayMs = policy.pollIntervalMs
        while (true) {
            val desktop = retryingRead(deadline) { api.desktop(apiKey, options.machineId, "status") }
            if (desktop.running) return
            if (desktop.failed) throw IOException(desktop.hint ?: "Desktop installation failed")
            when {
                desktop.installing -> { }
                desktop.installed -> {
                    val response = api.desktop(apiKey, options.machineId, "start", options.width, options.height)
                    if (response.running) return
                    if (response.failed) throw IOException(response.hint ?: "Desktop failed to start")
                    if (!response.installed && !response.installing)
                        api.desktop(apiKey, options.machineId, "install")
                }
                // Fresh boxes require install -> poll status -> start, not start with optional packages absent.
                else -> api.desktop(apiKey, options.machineId, "install")
            }
            wait(delayMs, deadline, "Desktop did not become ready")
            delayMs = (delayMs * 2).coerceAtMost(MAX_POLL_INTERVAL_MS)
        }
    }

    suspend fun prepareToken(apiKey: String, machineId: String, cacheScope: String = machineId): EmbeddedToken = tokenMutex.withLock {
        tokenCache.load(cacheScope)?.let { cached ->
            if (cached.matches(machineId) && cached.usableAt(clock(), policy.tokenExpiryMarginMs))
                return@withLock cached
        }
        tokenCache.clear(cacheScope)
        val issued = api.createOrdinaryToken(apiKey, machineId, policy.tokenTtlSeconds)
        require(issued.matches(machineId)) { "Provider returned a token for another machine" }
        // Validate before caching so a malformed expiry cannot poison every later preparation.
        try {
            issued.expiryMs()
        } catch (error: IllegalArgumentException) {
            throw IllegalStateException("Provider returned a token with an invalid expiry timestamp", error)
        }
        tokenCache.save(issued, cacheScope)
        issued
    }

    /** Safe retries only for read-only polling calls; state-changing requests are never blindly retried. */
    private suspend fun <T> retryingRead(deadline: Long, action: suspend () -> T): T {
        var attempt = 0
        while (true) {
            val retryDelayMs = try {
                return action()
            } catch (error: InstaboxException) {
                if (!isRetryable(error)) throw error
                val retryAfterMs = error.error.retryAfterSeconds?.takeIf { it > 0 }?.times(1_000L)
                val fallbackMs = (policy.pollIntervalMs * (1L shl attempt.coerceAtMost(3)))
                        .coerceAtMost(MAX_RETRY_DELAY_MS)
                attempt++
                (retryAfterMs ?: fallbackMs).coerceAtLeast(MIN_RETRY_DELAY_MS)
            } catch (_: InstaboxTransportException) {
                val fallbackMs = (policy.pollIntervalMs * (1L shl attempt.coerceAtMost(3)))
                        .coerceAtMost(MAX_RETRY_DELAY_MS)
                attempt++
                fallbackMs.coerceAtLeast(MIN_RETRY_DELAY_MS)
            }
            wait(retryDelayMs, deadline, "Provider remained unavailable")
        }
    }

    private fun isRetryable(error: InstaboxException) = error.error.retryable ||
            error.status in TRANSIENT_HTTP_STATUSES ||
            error.error.code in TRANSIENT_ERROR_CODES

    private fun deadline(duration: Long): Long {
        val now = clock()
        return if (now > Long.MAX_VALUE - duration) Long.MAX_VALUE else now + duration
    }

    private suspend fun wait(durationMs: Long, deadline: Long, timeoutMessage: String) {
        if (clock() >= deadline) throw SocketTimeoutException("$timeoutMessage within the configured deadline")
        waiter(durationMs.coerceAtMost(deadline - clock()))
        if (clock() >= deadline) throw SocketTimeoutException("$timeoutMessage within the configured deadline")
    }

    private companion object {
        val TRANSITIONAL_STATES = setOf("creating", "starting", "stopping", "suspending", "resuming")
        val FAILED_STATES = setOf("failed", "cancelled", "canceled")
        const val MAX_POLL_INTERVAL_MS = 4_000L
        const val MAX_RETRY_DELAY_MS = 5_000L
        const val MIN_RETRY_DELAY_MS = 100L
        const val FAST_CONFIRM_DELAY_MS = 200L
        const val LONG_POLL_RETURN_THRESHOLD_MS = 2_000L
        val TRANSIENT_HTTP_STATUSES = setOf(429, 500, 502, 503, 504)
        val TRANSIENT_ERROR_CODES = setOf("rate_limited", "quota_exceeded", "no_capacity", "host_unavailable")
    }
}

fun EmbeddedToken.matches(machineId: String) = this.machineId == machineId

fun EmbeddedToken.expiryMs() = expiresAt?.let(Rfc3339::parseEpochMillis)

/** Expiring credentials are renewed before reconnect; noExpiry tokens have no client-side expiry. */
fun EmbeddedToken.usableAt(nowMs: Long, marginMs: Long = 0): Boolean {
    require(marginMs >= 0)
    val expires = try {
        expiresAt?.let(Rfc3339::parseEpochMillis)
    } catch (_: IllegalArgumentException) {
        // A malformed cached timestamp is unusable; it must be cleared and replaced rather than blocking setup.
        return false
    } ?: return true
    return expires - nowMs > marginMs
}

/** UTC timestamp parser for Android API 21, avoiding java.time and locale-dependent date parsing. */
internal object Rfc3339 {
    private val pattern = Regex("^(\\d{4})-(\\d{2})-(\\d{2})T(\\d{2}):(\\d{2}):(\\d{2})(\\.[0-9]+)?(Z|[+-]\\d{2}:\\d{2})$")

    fun parseEpochMillis(value: String): Long {
        val match = pattern.matchEntire(value) ?: throw IllegalArgumentException("Invalid timestamp")
        val groups = match.groupValues
        val millis = groups[7].removePrefix(".").take(3).padEnd(3, '0').toIntOrNull() ?: 0
        val calendar = GregorianCalendar(TimeZone.getTimeZone("UTC")).apply { isLenient = false }
        calendar.clear()
        calendar.set(groups[1].toInt(), groups[2].toInt() - 1, groups[3].toInt(),
                groups[4].toInt(), groups[5].toInt(), groups[6].toInt())
        calendar.set(Calendar.MILLISECOND, millis)
        val epoch = calendar.timeInMillis
        val zone = groups[8]
        if (zone == "Z") return epoch
        val offsetHour = zone.substring(1, 3).toInt()
        val offsetMinute = zone.substring(4, 6).toInt()
        require(offsetHour <= 23 && offsetMinute <= 59) { "Invalid timestamp offset" }
        val offset = (offsetHour * 60 + offsetMinute) * 60_000L
        return epoch + if (zone[0] == '+') -offset else offset
    }
}
