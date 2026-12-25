/*
 * Copyright (c) 2026  AVNC provider contributors. SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.gaurav.avnc.provider.freestyle

import com.gaurav.avnc.provider.ProviderSecrets
import com.gaurav.avnc.provider.ProviderSettings
import com.gaurav.avnc.provider.instabox.InstaboxTransportException
import kotlinx.coroutines.runBlocking
import org.junit.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.CancellationException
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import java.io.IOException

class FreestyleProviderTest {
    @Test
    fun prepareUsesResolvedVmIdForGrantAndExactNoneAuthLogin() = runBlocking {
        val api = FakeFreestyleApi()
        val prepared = FreestyleProvider({ api }, clock = { 1_700_000_000_000L }, waiter = {})
                .prepare(ProviderSettings(connector = "freestyle-api", apiBaseUrl = "https://api.freestyle.sh",
                        machineId = "my-slug", sshHost = "beta-ssh.freestyle.sh"), ProviderSecrets(apiKey = "fixture-key"))
        assertEquals(listOf("vm:my-slug", "start:vm-real-id", "identity", "grant:identity-1:vm-real-id",
                "token:identity-1:2023-11-14T22:28:20Z"), api.calls)
        assertEquals("vm-real-id+root:fixture-token", prepared.username)
        assertEquals(15 * 60_000L, prepared.expiryMs!! - 1_700_000_000_000L)
        assertTrue(prepared.canRefreshToken)
        assertEquals(5901, prepared.vncPort)
        assertTrue(prepared.toString().indexOf("fixture-token") < 0)
        prepared.lease!!.revoke()
        assertEquals(listOf("identity-1"), api.deletedIdentities)
    }

    @Test
    fun prepareForwardsSavedVncPassword() = runBlocking {
        val api = FakeFreestyleApi().apply { vm = FreestyleVm("vm-real-id", "running") }
        val prepared = FreestyleProvider({ api }, clock = { 0 }, waiter = {})
                .prepare(ProviderSettings(connector = "freestyle-api", apiBaseUrl = "https://api.freestyle.sh",
                        machineId = "vm-real-id", sshHost = "beta-ssh.freestyle.sh"),
                        ProviderSecrets(apiKey = "fixture-key", vncPassword = "saved-vnc-secret"))
        assertEquals("saved-vnc-secret", prepared.vncPassword)
        assertTrue(prepared.toString().indexOf("saved-vnc-secret") < 0)
    }

    @Test
    fun prepareForwardsDesktopSizeForRemoteResize() = runBlocking {
        val api = FakeFreestyleApi().apply { vm = FreestyleVm("vm-real-id", "running") }
        val prepared = FreestyleProvider({ api }, clock = { 0 }, waiter = {})
                .prepare(ProviderSettings(connector = "freestyle-api", apiBaseUrl = "https://api.freestyle.sh",
                        machineId = "vm-real-id", sshHost = "beta-ssh.freestyle.sh",
                        width = 1600, height = 900), ProviderSecrets(apiKey = "fixture-key"))
        assertEquals(1600, prepared.desktopWidth)
        assertEquals(900, prepared.desktopHeight)
        assertEquals(1600 to 900, prepared.requestedDesktopSize)
    }

    @Test
    fun failedGrantDeletesTemporaryIdentity() = runBlocking {
        val api = FakeFreestyleApi().apply { failGrant = true }
        val provider = FreestyleProvider({ api }, clock = { 0 }, waiter = {})
        assertFails {
            provider.prepare(ProviderSettings(sshHost = "beta-ssh.freestyle.sh", machineId = "vm-real-id"), ProviderSecrets(apiKey = "fixture-key"))
        }
        assertEquals(listOf("identity-1"), api.deletedIdentities)
        assertTrue(api.issuedTokens.isEmpty())
    }

    @Test
    fun nonRunningVmUsesApplicableStartWithoutInstaboxDesktopMutation() = runBlocking {
        val api = FakeFreestyleApi().apply { vm = FreestyleVm("vm-real-id", "stopped") }
        val provider = FreestyleProvider({ api }, clock = { 0 }, waiter = {})
        val prepared = provider.prepare(ProviderSettings(sshHost = "beta-ssh.freestyle.sh", machineId = "vm-real-id"),
                ProviderSecrets(apiKey = "fixture-key"))
        // The dedicated Freestyle contract has no desktop action to manufacture as an Instabox fallback.
        assertTrue(provider::class.java.declaredMethods.none { it.name.contains("desktop", true) })
        assertTrue(api.calls.none { it.contains("/desktop") })
        assertEquals("vm-real-id+root:fixture-token", prepared.username)
    }
    @Test
    fun pauseRunningVmUsesPauseEndpointAndPausedVmIsNoOp() = runBlocking {
        val api = FakeFreestyleApi().apply { vm = FreestyleVm("vm-real-id", "running") }
        val provider = FreestyleProvider({ api }, clock = { 0 }, waiter = {})
        val settings = ProviderSettings(connector = "freestyle-api", machineId = "vm-real-id", sshHost = "localhost")
        val secrets = ProviderSecrets(apiKey = "fixture-key")
        assertEquals("paused", provider.pause(settings, secrets))
        assertEquals(listOf("pause:vm-real-id"), api.calls)
        assertEquals("paused", provider.pause(settings, secrets))
        assertEquals(1, api.calls.count { it == "pause:vm-real-id" })
    }

    @Test
    fun pausePollsTransitionalStateUntilTerminalPaused() = runBlocking {
        var now = 0L
        val api = FakeFreestyleApi().apply {
            vm = FreestyleVm("vm-real-id", "running")
            pauseReturnsPausing = true
        }
        val provider = FreestyleProvider({ api }, clock = { now }, waiter = { delayMs ->
            now += delayMs
            if (api.vm.state == "pausing") api.vm = api.vm.copy(state = "paused")
        })
        val settings = ProviderSettings(connector = "freestyle-api", machineId = "vm-real-id", sshHost = "localhost")
        assertEquals("paused", provider.pause(settings, ProviderSecrets(apiKey = "fixture-key")))
        assertEquals(listOf("pause:vm-real-id"), api.calls)
        assertEquals("paused", api.vm.state)
        assertEquals(500L, now)
    }

    @Test
    fun readOnlyVmPollingRetriesTransportFailure() = runBlocking {
        val api = FakeFreestyleApi().apply {
            vm = FreestyleVm("vm-real-id", "running")
            getVmTransportFailures = 1
        }
        val provider = FreestyleProvider({ api }, clock = { 0 }, waiter = {})
        val prepared = provider.prepare(ProviderSettings(connector = "freestyle-api", machineId = "vm-real-id",
                sshHost = "localhost"), ProviderSecrets(apiKey = "fixture-key"))
        assertEquals("vm-real-id+root:fixture-token", prepared.username)
        assertEquals(2, api.getVmCalls)
    }

    @Test
    fun startingVmIsPolledWithoutCallingStartAgain() = runBlocking {
        val api = FakeFreestyleApi().apply { vm = FreestyleVm("vm-real-id", "starting") }
        val provider = FreestyleProvider({ api }, clock = { 0 }, waiter = { api.vm = api.vm.copy(state = "running") })
        val prepared = provider.prepare(ProviderSettings(sshHost = "beta-ssh.freestyle.sh",
                machineId = "vm-real-id"), ProviderSecrets(apiKey = "fixture-key"))
        assertEquals("vm-real-id+root:fixture-token", prepared.username)
        assertTrue(api.calls.none { it.startsWith("start:") })
    }

    @Test
    fun persistedLeaseIsReusedAcrossProviderRecreationAndRevokedOnDisconnect() = runBlocking {
        val api = FakeFreestyleApi().apply { vm = FreestyleVm("vm-real-id", "running") }
        val store = MemoryFreestyleLeaseStore()
        val settings = ProviderSettings(connector = "freestyle-api", machineId = "my-slug", sshHost = "localhost")
        val secrets = ProviderSecrets(apiKey = "fixture-key")
        val first = FreestyleProvider({ api }, clock = { 0 }, waiter = {}, leaseStore = store).prepare(settings, secrets)
        val token = first.username
        val second = FreestyleProvider({ api }, clock = { 30_000 }, waiter = {}, leaseStore = store).prepare(settings, secrets)
        assertEquals(token, second.username)
        assertEquals(1, api.calls.count { it == "identity" })
        assertEquals(2, api.calls.count { it == "vm:my-slug" }, "Fixture calls: ${api.calls}")
        second.lease!!.revoke()
        assertEquals(listOf("identity-1"), api.deletedIdentities)
        assertNull(store.singleLease())
    }

    @Test
    fun refreshRevokesOldLeaseAndCreatesExactlyOneReplacement() = runBlocking {
        val api = FakeFreestyleApi().apply { vm = FreestyleVm("vm-real-id", "running") }
        val store = MemoryFreestyleLeaseStore()
        val provider = FreestyleProvider({ api }, clock = { 0 }, waiter = {}, leaseStore = store)
        val settings = ProviderSettings(connector = "freestyle-api", machineId = "vm-real-id", sshHost = "localhost")
        val first = provider.prepare(settings, ProviderSecrets(apiKey = "fixture-key"))
        first.lease!!.revoke()
        provider.prepare(settings, ProviderSecrets(apiKey = "fixture-key"), forceTokenRefresh = true)
        assertEquals(listOf("identity-1"), api.deletedIdentities)
        assertEquals(2, api.calls.count { it == "identity" })
        assertEquals("identity-2", store.singleLease()?.identityId)
    }

    @Test
    fun concurrentSessionsUseIndependentLeasesWithIsolatedReleases() = runBlocking {
        val api = FakeFreestyleApi().apply { vm = FreestyleVm("vm-real-id", "running") }
        val store = MemoryFreestyleLeaseStore()
        val provider = FreestyleProvider({ api }, clock = { 0 }, waiter = {}, leaseStore = store)
        val settings = ProviderSettings(connector = "freestyle-api", apiBaseUrl = "https://api.freestyle.sh",
                machineId = "vm-real-id", sshHost = "localhost")
        val secrets = ProviderSecrets(apiKey = "fixture-key")
        val first = provider.prepare(settings, secrets)
        val second = provider.prepare(settings, secrets)
        assertEquals(listOf("identity-1", "identity-2"), api.issuedIdentityIds)
        assertEquals("identity-2", store.singleLease()?.identityId)
        first.lease!!.revoke()
        assertEquals(listOf("identity-1"), api.deletedIdentities)
        assertEquals("identity-2", store.singleLease()?.identityId)
        second.lease!!.revoke()
        assertEquals(listOf("identity-1", "identity-2"), api.deletedIdentities)
        assertNull(store.singleLease())
    }

    @Test
    fun forcedRefreshDoesNotRevokeIdentityActiveInAnotherSession() = runBlocking {
        val api = FakeFreestyleApi().apply { vm = FreestyleVm("vm-real-id", "running") }
        val store = MemoryFreestyleLeaseStore()
        val provider = FreestyleProvider({ api }, clock = { 0 }, waiter = {}, leaseStore = store)
        val settings = ProviderSettings(connector = "freestyle-api", apiBaseUrl = "https://api.freestyle.sh",
                machineId = "vm-real-id", sshHost = "localhost")
        val secrets = ProviderSecrets(apiKey = "fixture-key")
        val first = provider.prepare(settings, secrets)
        val second = provider.prepare(settings, secrets, forceTokenRefresh = true)
        assertEquals(listOf("identity-1", "identity-2"), api.issuedIdentityIds)
        assertTrue(api.deletedIdentities.isEmpty())
        assertEquals("identity-2", store.singleLease()?.identityId)
        first.lease!!.revoke()
        assertEquals(listOf("identity-1"), api.deletedIdentities)
        assertEquals("identity-2", store.singleLease()?.identityId)
        second.lease!!.revoke()
        assertEquals(listOf("identity-1", "identity-2"), api.deletedIdentities)
        assertNull(store.singleLease())
    }

    @Test
    fun expiredLeaseIsRevokedBeforeANewIdentityIsCreated() = runBlocking {
        val api = FakeFreestyleApi().apply { vm = FreestyleVm("vm-real-id", "running") }
        val store = MemoryFreestyleLeaseStore()
        val provider = FreestyleProvider({ api }, clock = { 0 }, waiter = {}, leaseStore = store)
        val settings = ProviderSettings(connector = "freestyle-api", machineId = "vm-real-id", sshHost = "localhost")
        provider.prepare(settings, ProviderSecrets(apiKey = "fixture-key"))
        FreestyleProvider({ api }, clock = { FreestyleProvider.TOKEN_TTL_MS }, waiter = {}, leaseStore = store)
                .prepare(settings, ProviderSecrets(apiKey = "fixture-key"))
        assertEquals(2, api.calls.count { it == "identity" })
        assertEquals(listOf("identity-1"), api.deletedIdentities)
    }

    @Test
    fun cancellationAfterIssuanceDeletesTheTemporaryIdentityWithoutCachingIt() = runBlocking {
        val api = FakeFreestyleApi().apply { vm = FreestyleVm("vm-real-id", "running") }
        val store = object : FreestyleLeaseStore {
            override suspend fun load(cacheScope: String) = null
            override suspend fun save(cacheScope: String, lease: FreestyleLeaseState) = throw CancellationException("Synthetic cancellation")
            override suspend fun clear(cacheScope: String, expectedIdentityId: String?) = Unit
        }
        assertFailsWith<CancellationException> {
            FreestyleProvider({ api }, clock = { 0 }, waiter = {}, leaseStore = store)
                    .prepare(ProviderSettings(connector = "freestyle-api", machineId = "vm-real-id", sshHost = "localhost"),
                            ProviderSecrets(apiKey = "fixture-key"))
        }
        assertEquals(listOf("identity-1"), api.deletedIdentities)
    }

    @Test
    fun revokeStoredLeaseDeletesIdentityAndClearsPersistedLease() = runBlocking {
        val api = FakeFreestyleApi().apply { vm = FreestyleVm("vm-real-id", "running") }
        val store = MemoryFreestyleLeaseStore()
        val settings = ProviderSettings(connector = "freestyle-api", apiBaseUrl = "https://api.freestyle.sh",
                machineId = "vm-real-id", sshHost = "localhost")
        val secrets = ProviderSecrets(apiKey = "fixture-key")
        val provider = FreestyleProvider({ api }, clock = { 0 }, waiter = {}, leaseStore = store)
        provider.prepare(settings, secrets)
        provider.revokeStoredLease(settings, secrets)
        assertEquals(listOf("identity-1"), api.deletedIdentities)
        assertNull(store.singleLease())
        provider.revokeStoredLease(settings, secrets)
        assertEquals(listOf("identity-1"), api.deletedIdentities)
    }

    @Test
    fun oldRevocationCannotClearNewIdentityCache() = runBlocking {
        val store = MemoryFreestyleLeaseStore()
        val state = FreestyleLeaseState("identity-2", "vm-real-id", "fixture-token", 10_000)
        store.save("scope", state)
        store.clear("scope", expectedIdentityId = "identity-1")
        assertSame(state, store.load("scope"))
        store.clear("scope", expectedIdentityId = "identity-2")
        assertNull(store.load("scope"))
    }
}

class FakeFreestyleApi : FreestyleApi {
    var vm = FreestyleVm("vm-real-id", "stopped")
    var failGrant = false
    val calls = mutableListOf<String>()
    val issuedTokens = mutableListOf<String>()
    val issuedIdentityIds = mutableListOf<String>()
    val deletedIdentities = mutableListOf<String>()
    var createdIdentities = 0
    var running = false
    var getVmCalls = 0
    var getVmTransportFailures = 0
    var pauseReturnsPausing = false
    override suspend fun getVm(key: String, idOrSlug: String): FreestyleVm {
        getVmCalls++
        if (getVmTransportFailures > 0) {
            getVmTransportFailures--
            throw InstaboxTransportException(IOException("Synthetic Freestyle transport failure"))
        }
        if (idOrSlug == "my-slug") calls += "vm:$idOrSlug"
        return vm.copy(id = "vm-real-id")
    }
    override suspend fun startVm(key: String, id: String): FreestyleVm {
        calls += "start:$id"; running = true; vm = vm.copy(id = id, state = "running"); return vm
    }
    override suspend fun pauseVm(key: String, id: String): FreestyleVm {
        calls += "pause:$id"; running = false
        vm = vm.copy(id = id, state = if (pauseReturnsPausing) "pausing" else "paused")
        return vm
    }
    override suspend fun createIdentity(key: String): String { calls += "identity"; return "identity-${++createdIdentities}" }
    override suspend fun grantVm(key: String, identityId: String, vmId: String) {
        if (failGrant) throw IllegalStateException("fixture grant failure")
        calls += "grant:$identityId:$vmId"
    }
    override suspend fun issueToken(key: String, identityId: String, expiresAt: String): String {
        calls += "token:$identityId:$expiresAt"; issuedTokens += expiresAt; issuedIdentityIds += identityId
        return "fixture-token"
    }
    override suspend fun deleteIdentity(key: String, identityId: String) { deletedIdentities += identityId }
}

private class MemoryFreestyleLeaseStore : FreestyleLeaseStore {
    private val states = mutableMapOf<String, FreestyleLeaseState>()
    fun singleLease() = states.values.singleOrNull()
    override suspend fun load(cacheScope: String) = states[cacheScope]
    override suspend fun save(cacheScope: String, lease: FreestyleLeaseState) {
        states[cacheScope] = lease
    }
    override suspend fun clear(cacheScope: String, expectedIdentityId: String?) {
        if (expectedIdentityId == null || states[cacheScope]?.identityId == expectedIdentityId)
            states.remove(cacheScope)
    }
}
