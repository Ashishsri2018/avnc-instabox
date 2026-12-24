/*
 * Copyright (c) 2026  AVNC provider contributors. SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.gaurav.avnc.provider.freestyle

import com.gaurav.avnc.provider.ProviderSecrets
import com.gaurav.avnc.provider.ProviderSettings
import kotlinx.coroutines.runBlocking
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertTrue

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
}

private class FakeFreestyleApi : FreestyleApi {
    var vm = FreestyleVm("vm-real-id", "starting")
    var failGrant = false
    val calls = mutableListOf<String>()
    val issuedTokens = mutableListOf<String>()
    val deletedIdentities = mutableListOf<String>()
    var running = false
    override suspend fun getVm(key: String, idOrSlug: String): FreestyleVm {
        if (idOrSlug == "my-slug") calls += "vm:$idOrSlug"
        return vm.copy(id = "vm-real-id")
    }
    override suspend fun startVm(key: String, id: String) { calls += "start:$id"; running = true; vm = vm.copy(state = "running") }
    override suspend fun createIdentity(key: String): String { calls += "identity"; return "identity-1" }
    override suspend fun grantVm(key: String, identityId: String, vmId: String) {
        if (failGrant) throw IllegalStateException("fixture grant failure")
        calls += "grant:$identityId:$vmId"
    }
    override suspend fun issueToken(key: String, identityId: String, expiresAt: String): String {
        calls += "token:$identityId:$expiresAt"; issuedTokens += expiresAt; return "fixture-token"
    }
    override suspend fun deleteIdentity(key: String, identityId: String) { deletedIdentities += identityId }
}
