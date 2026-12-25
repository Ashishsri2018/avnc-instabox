/*
 * Copyright (c) 2026  AVNC for Instabox contributors.
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaurav.avnc.provider.instabox

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.test.assertFailsWith

class InstaboxProvisionerTest {
    private val validToken = token(expiresAt = "2030-01-01T00:00:00Z")

    @Test
    fun runningMachineReusesCachedTokenAndDesktop() = runBlocking {
        val api = FakeApi().apply {
            desktops += DesktopStatus(installed = true, running = true)
        }
        val cache = FakeCache(validToken)
        val prepared = provisioner(api, cache).prepare("test-api-key", ConnectionOptions("machine-1"))

        assertEquals(validToken, prepared.token)
        assertEquals(0, api.tokensCreated)
        assertEquals(0, api.machinesStarted)
        assertEquals(0, api.desktopInstalls)
        assertEquals(0, api.wakes)
        assertEquals("127.0.0.1", prepared.vncHost)
    }

    @Test
    fun stoppedMachineIsStartedAndPolledBeforeDesktop() = runBlocking {
        val api = FakeApi().apply {
            machines += listOf(Machine("machine-1", "Box", "stopped"),
                    Machine("machine-1", "Box", "starting"), Machine("machine-1", "Box", "running"))
            desktops += DesktopStatus(installed = true)
            desktopStartReady = true
        }
        val result = provisioner(api, FakeCache(validToken)).prepare("test-api-key", ConnectionOptions("machine-1"))

        assertEquals(1, api.machinesStarted)
        assertEquals("running", result.machine.state)
        assertEquals(1, api.desktopStarts)
        assertEquals(0, api.desktopInstalls)
        assertEquals(1280, api.desktopRequests.single { it.action == "start" }.width)
    }

    @Test
    fun freshDesktopInstallsBeforeStarting() = runBlocking {
        val api = FakeApi().apply {
            desktops += listOf(DesktopStatus(), DesktopStatus(installing = true), DesktopStatus(installed = true))
            desktopStartReady = true
        }
        val result = provisioner(api, FakeCache(validToken)).prepare("test-api-key", ConnectionOptions("machine-1"))

        assertEquals(1, api.desktopInstalls)
        assertEquals(1, api.desktopStarts)
        assertEquals(listOf("status", "install", "status", "start"), api.desktopRequests.map { it.action })
        assertEquals("127.0.0.1", result.vncHost)
        assertEquals(5901, result.vncPort)
    }

    @Test
    fun desktopInstallationFailureDoesNotKeepPolling() = runBlocking {
        val api = FakeApi().apply {
            desktops += DesktopStatus(failed = true, hint = "Not enough disk space")
        }
        val error = assertFailsWith<java.io.IOException> {
            provisioner(api, FakeCache(validToken)).prepareDesktop("test-api-key", ConnectionOptions("machine-1"))
        }
        assertEquals("Not enough disk space", error.message)
        assertEquals(0, api.desktopStarts)
    }

    @Test
    fun expiredTokenIsClearedAndExactlyOneOrdinaryTokenIsIssued() = runBlocking {
        val cache = FakeCache(token(expiresAt = "1970-01-01T00:00:00.001Z"))
        val api = FakeApi()
        val issued = provisioner(api, cache, expiryMarginMs = 1_000).prepareToken("test-api-key", "machine-1")

        assertEquals(1, cache.clears)
        assertEquals(1, api.tokensCreated)
        assertEquals(86_400L, api.tokenTtls.single())
        assertNotEquals("cn_cached", issued.id)
    }

    @Test
    fun noExpiryTokenCanBeReused() = runBlocking {
        val cache = FakeCache(token(expiresAt = null))
        val issued = provisioner(FakeApi(), cache).prepareToken("test-api-key", "machine-1")
        assertEquals(0, cache.clears)
        assertTrue(issued.usableAt(Long.MAX_VALUE / 2))
    }

    @Test
    fun concurrentTokenPreparationIsSerializedAndReusesStoredSecret() = runBlocking {
        val api = FakeApi()
        val cache = FakeCache(token(expiresAt = "1970-01-01T00:00:00Z"))
        val provisioner = provisioner(api, cache)
        val results = List(4) { async { provisioner.prepareToken("test-api-key", "machine-1") } }.map { it.await() }

        assertEquals(1, api.tokensCreated)
        assertEquals(1, results.map { it.id }.distinct().size)
    }

    @Test
    fun stoppedMachineTimeoutIsBounded() = runBlocking {
        var now = 0L
        val api = FakeApi().apply { machine = Machine("machine-1", "Box", "starting") }
        val provisioner = InstaboxProvisioner(api, FakeCache(validToken),
                ConnectionPolicy(machineDeadlineMs = 5, pollIntervalMs = 2),
                clock = { now }, waiter = { now += it })
        assertFailsWith<java.net.SocketTimeoutException> { provisioner.prepareMachine("test-api-key", "machine-1") }
        assertTrue(now <= 5)
    }

    @Test
    fun retryablePollingHonorsRetryAfterInsteadOfFailing() = runBlocking {
        var now = 0L
        val delays = mutableListOf<Long>()
        val api = FakeApi().apply { machineFailures = 1 }
        val provisioner = InstaboxProvisioner(api, FakeCache(validToken),
                ConnectionPolicy(machineDeadlineMs = 10_000, pollIntervalMs = 250),
                clock = { now }, waiter = { delays += it; now += it })
        val machine = provisioner.prepareMachine("test-api-key", "machine-1")
        assertEquals("running", machine.state)
        assertEquals(listOf(2_000L), delays)
        assertEquals(0, api.machineFailures)
    }

    @Test
    fun completedStartOperationConfirmsMachineWithoutFullPollInterval() = runBlocking {
        val delays = mutableListOf<Long>()
        val api = FakeApi().apply {
            machines += listOf(Machine("machine-1", "Box", "stopped"),
                    Machine("machine-1", "Box", "running"))
        }
        val provisioner = InstaboxProvisioner(api, FakeCache(validToken),
                clock = { 0L }, waiter = { delays += it })
        val result = provisioner.prepareMachine("test-api-key", "machine-1")
        assertEquals("running", result.state)
        assertEquals(listOf(200L), delays)
    }

    @Test
    fun pauseRunningMachineSuspendsAndPausedMachineIsNoOp() = runBlocking {
        val api = FakeApi()
        val provisioner = provisioner(api, FakeCache(validToken))
        assertEquals("suspended", provisioner.pauseMachine("test-api-key", "machine-1"))
        assertEquals("suspended", api.machine.state)
        assertEquals("suspended", provisioner.pauseMachine("test-api-key", "machine-1"))
    }

    @Test
    fun pauseConflictWithOperationIdFollowsThatOperation() = runBlocking {
        val api = FakeApi().apply {
            machine = Machine("machine-1", "Box", "running")
            suspendConflictIds += "op-existing"
            awaitResult = {
                MachineOperation("op-existing", "machine-1", "suspend", "succeeded",
                        machine = Machine("machine-1", "Box", "suspended"))
            }
        }
        val result = provisioner(api, FakeCache(validToken)).pauseMachine("test-api-key", "machine-1")
        assertEquals("suspended", result)
        assertEquals(1, api.suspendAttempts)
        assertEquals(1, api.operationReads)
        assertEquals("running", api.machine.state)
    }

    @Test
    fun pauseConflictWithoutOperationIdWaitsAndObservesSettledState() = runBlocking {
        var now = 0L
        val delays = mutableListOf<Long>()
        val api = FakeApi().apply {
            machines += listOf(Machine("machine-1", "Box", "running"),
                    Machine("machine-1", "Box", "suspending"),
                    Machine("machine-1", "Box", "suspended"))
            suspendConflictIds += null
        }
        val provisioner = InstaboxProvisioner(api, FakeCache(validToken),
                ConnectionPolicy(pollIntervalMs = 5), clock = { now }, waiter = { delays += it; now += it })
        assertEquals("suspended", provisioner.pauseMachine("test-api-key", "machine-1"))
        assertEquals(1, api.suspendAttempts)
        assertEquals(3, api.machineReads)
        assertEquals(listOf(5L, 10L), delays)
    }

    @Test
    fun unresolvedPauseConflictWithoutOperationIdTimesOut() = runBlocking {
        var now = 0L
        val api = FakeApi().apply {
            machine = Machine("machine-1", "Box", "running")
            suspendConflictWithoutId = true
        }
        val provisioner = InstaboxProvisioner(api, FakeCache(validToken),
                ConnectionPolicy(machineDeadlineMs = 5, pollIntervalMs = 2),
                clock = { now }, waiter = { now += it })
        assertFailsWith<java.net.SocketTimeoutException> {
            provisioner.pauseMachine("test-api-key", "machine-1")
        }
        assertTrue(now <= 5)
        assertTrue(api.suspendAttempts >= 1)
        assertEquals("running", api.machine.state)
    }

    @Test
    fun malformedCachedTokenExpiryIsDiscardedAndReplaced() = runBlocking {
        val cache = FakeCache(token(expiresAt = "not-a-timestamp"))
        val api = FakeApi()
        val issued = provisioner(api, cache).prepareToken("test-api-key", "machine-1")

        assertEquals(1, cache.clears)
        assertEquals(1, cache.saves)
        assertEquals(1, api.tokensCreated)
        assertEquals("cn_issued_1", issued.id)
        assertEquals(issued, cache.loaded)
        assertEquals("2030-01-01T00:00:00Z", issued.expiresAt)
    }

    @Test
    fun malformedIssuedTokenIsRejectedBeforeCaching() = runBlocking {
        val cache = FakeCache(null)
        val api = FakeApi().apply { issuedExpiresAt = "not-a-timestamp" }
        assertFailsWith<IllegalStateException> {
            provisioner(api, cache).prepareToken("test-api-key", "machine-1")
        }
        assertEquals(1, api.tokensCreated)
        assertEquals(0, cache.saves)
        assertNull(cache.loaded)
    }

    @Test
    fun transportFailureDuringReadOnlyPollingIsRetried() = runBlocking {
        var now = 0L
        val delays = mutableListOf<Long>()
        val api = FakeApi().apply { transportFailures = 1 }
        val provisioner = InstaboxProvisioner(api, FakeCache(validToken),
                ConnectionPolicy(machineDeadlineMs = 10_000, pollIntervalMs = 250),
                clock = { now }, waiter = { delays += it; now += it })
        val machine = provisioner.prepareMachine("test-api-key", "machine-1")
        assertEquals("running", machine.state)
        assertEquals(0, api.transportFailures)
        assertEquals(listOf(250L), delays)
        assertEquals(1, api.machineReads)
    }

    @Test
    fun cancellationPropagates() : Unit = runBlocking {
        val provisioner = InstaboxProvisioner(FakeApi().apply {
            machine = Machine("machine-1", "Box", "starting")
        }, FakeCache(validToken), waiter = { throw CancellationException("cancelled") })
        assertFailsWith<CancellationException> { provisioner.prepareMachine("test-api-key", "machine-1") }
    }

    @Test
    fun tokenToStringCannotLeakTokenOrCommand() {
        val secret = validToken.toString()
        assertFalse(secret.contains(validToken.token))
        assertFalse(secret.contains("ssh -p"))
    }

    @Test
    fun tokenDatesSupportOffsetsAndMillisecondsAndRejectImpossibleDates() {
        assertEquals(1_893_456_000_123, Rfc3339.parseEpochMillis("2030-01-01T00:00:00.123Z"))
        assertEquals(1_893_456_000_000, Rfc3339.parseEpochMillis("2030-01-01T05:30:00+05:30"))
        assertFailsWith<IllegalArgumentException> { Rfc3339.parseEpochMillis("2030-02-30T00:00:00Z") }
        assertFailsWith<IllegalArgumentException> { Rfc3339.parseEpochMillis("1970-01-01T00:00:00no-zone") }
    }

    @Test
    fun longPollReturningImmediatelyBacksOffInsteadOfBusyLooping() = runBlocking {
        var now = 0L
        val delays = mutableListOf<Long>()
        val api = FakeApi().apply {
            machine = Machine("machine-1", "Box", "stopped")
            awaitResult = { MachineOperation("op-1", "machine-1", "start", "running") }
        }
        val provisioner = InstaboxProvisioner(api, FakeCache(validToken),
                ConnectionPolicy(machineDeadlineMs = 10_000, operationDeadlineMs = 5_000, pollIntervalMs = 750),
                clock = { now }, waiter = { delays += it; now += it })
        assertFailsWith<java.net.SocketTimeoutException> {
            provisioner.prepareMachine("test-api-key", "machine-1")
        }
        assertEquals(750L, delays.first())
        assertTrue(delays.size >= 2)
        assertTrue(api.operationReads < 10)
    }

    @Test
    fun awaitOperationConflictFailureIsNotRetriedAsStartConflict() = runBlocking {
        val api = FakeApi().apply {
            machine = Machine("machine-1", "Box", "stopped")
            awaitResult = {
                MachineOperation("op-1", "machine-1", "start", "failed",
                        error = InstaboxError(code = "operation_conflict", message = "Synthetic conflict"))
            }
        }
        val provisioner = provisioner(api, FakeCache(validToken))
        val error = assertFailsWith<InstaboxException> {
            provisioner.prepareMachine("test-api-key", "machine-1")
        }
        assertEquals("operation_conflict", error.error.code)
        assertEquals(1, api.operationReads)
    }

    private fun provisioner(api: ProviderApi, cache: TokenCache, expiryMarginMs: Long = 300_000) =
            InstaboxProvisioner(api, cache, ConnectionPolicy(tokenExpiryMarginMs = expiryMarginMs), clock = { 0L }, waiter = { })
}

private fun token(expiresAt: String? = "2030-01-01T00:00:00Z", id: String = "cn_cached") = EmbeddedToken(
        id = id, name = "Test", machineId = "machine-1", host = "gateway.example.test", port = 22,
        token = "ibssh_test_synthetic_secret", hostKeyFingerprint = "SHA256:test-synthetic-key",
        expiresAt = expiresAt,
)

private class FakeCache(var loaded: EmbeddedToken?) : TokenCache {
    var clears = 0
    var saves = 0
    override suspend fun load(cacheScope: String) = loaded?.takeIf { it.machineId == cacheScope }
    override suspend fun save(token: EmbeddedToken, cacheScope: String) { saves++; loaded = token }
    override suspend fun clear(cacheScope: String) { clears++; loaded = null }
}

private class FakeApi : ProviderApi {
    var machine = Machine("machine-1", "Box", "running")
    var machineFailures = 0
    var transportFailures = 0
    var issuedExpiresAt: String? = "2030-01-01T00:00:00Z"
    val machines = mutableListOf<Machine>()
    var machineReads = 0
    var operationReads = 0
    var awaitResult: (() -> MachineOperation)? = null
    var wakes = 0
    var machinesStarted = 0
    var suspendAttempts = 0
    val suspendConflictIds = mutableListOf<String?>()
    var suspendConflictWithoutId = false
    var tokensCreated = 0
    var desktopInstalls = 0
    var desktopStarts = 0
    var desktopStartReady = false
    val desktops = mutableListOf<DesktopStatus>()
    data class DesktopCall(val action: String, val width: Int?, val height: Int?)
    val desktopRequests = mutableListOf<DesktopCall>()
    val tokenTtls = mutableListOf<Long>()

    private fun nextMachine(): Machine {
        machineReads++
        if (machines.size > 1) return machines.removeFirst()
        return machines.firstOrNull() ?: machine
    }

    override suspend fun listMachines(apiKey: String) = listOf(machine)
    override suspend fun getMachine(apiKey: String, machineId: String): Machine {
        if (transportFailures > 0) {
            transportFailures--
            throw InstaboxTransportException(IOException("Synthetic transport failure"))
        }
        if (machineFailures > 0) {
            machineFailures--
            throw InstaboxException(429, InstaboxError(code = "rate_limited", message = "Slow down",
                    retryable = true, retryAfterSeconds = 2))
        }
        return nextMachine()
    }
    override suspend fun startMachine(apiKey: String, machineId: String): MachineOperation {
        machinesStarted++
        if (machineReads > 0) machine = Machine(machineId, "Box", "starting")
        return operation("start")
    }
    override suspend fun resumeMachine(apiKey: String, machineId: String): MachineOperation {
        if (machineReads > 0) machine = Machine(machineId, "Box", "resuming")
        return operation("resume")
    }
    override suspend fun suspendMachine(apiKey: String, machineId: String): MachineOperation {
        suspendAttempts++
        if (suspendConflictWithoutId || suspendConflictIds.isNotEmpty()) {
            val operationId = if (suspendConflictIds.isNotEmpty()) suspendConflictIds.removeAt(0) else null
            throw InstaboxException(409, InstaboxError(code = "operation_conflict",
                    message = "Synthetic conflict", operationId = operationId))
        }
        machine = Machine(machineId, "Box", "suspended")
        return operation("suspend").copy(machine = machine)
    }
    override suspend fun wakeMachine(apiKey: String, machineId: String): Machine {
        wakes++
        return Machine(machineId, "Box", "running")
    }
    override suspend fun awaitOperation(apiKey: String, operationId: String): MachineOperation {
        operationReads++
        return awaitResult?.invoke() ?: operation("operation").copy(state = "succeeded")
    }
    override suspend fun desktop(apiKey: String, machineId: String, action: String, width: Int?, height: Int?): DesktopStatus {
        desktopRequests += DesktopCall(action, width, height)
        if (action == "start") {
            desktopStarts++
            if (desktopStartReady) return DesktopStatus(installed = true, running = true)
        }
        if (action == "install") desktopInstalls++
        if (desktops.size > 1) return desktops.removeFirst()
        return desktops.firstOrNull() ?: DesktopStatus(installed = true, running = true)
    }
    override suspend fun createOrdinaryToken(apiKey: String, machineId: String, ttlSeconds: Long): EmbeddedToken {
        tokensCreated++
        tokenTtls += ttlSeconds
        return token(expiresAt = issuedExpiresAt, id = "cn_issued_$tokensCreated")
    }
    private fun operation(type: String) = MachineOperation("op-1", "machine-1", type, "queued")
}
