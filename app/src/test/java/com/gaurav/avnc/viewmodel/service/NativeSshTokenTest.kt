/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.gaurav.avnc.viewmodel.service

import com.gaurav.avnc.model.ServerProfile
import com.gaurav.avnc.provider.ProviderRegistry
import com.gaurav.avnc.provider.ProviderSecrets
import com.gaurav.avnc.provider.ProviderSettings
import com.gaurav.avnc.provider.SshAuthMode
import com.gaurav.avnc.provider.toServerProfile
import com.trilead.ssh2.Connection
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Base64
import kotlin.test.assertFailsWith

class NativeSshTokenTest {
    private val observer = object : SshClient.Observer {
        override fun getKnownSshHostsFile() = File("must-not-be-accessed-in-a-pinned-connection")
        override fun confirmSshHostKeyWithUser(message: String, isNewHost: Boolean) =
                throw AssertionError("A pinned key must never silently fall back to prompting")
        override fun getSshPassword() = throw AssertionError("Token login must not read an SSH password")
        override fun getSshKeyPassword() = throw AssertionError("Token login must not read a key password")
    }

    @Test fun tokenIsTheExactNoneAuthLoginIncludingFreestyleColonSyntax() {
        val connection = Mockito.mock(Connection::class.java)
        val freestyleLogin = "vm_id+root:synthetic-freestyle-token"
        val profile = ServerProfile(sshAuthType = ServerProfile.SSH_AUTH_TOKEN).apply { sshRuntimeToken = freestyleLogin }
        Mockito.`when`(connection.authenticateWithNone(freestyleLogin)).thenReturn(true)
        Mockito.`when`(connection.isAuthenticationComplete).thenReturn(true)

        SshClient(observer).authenticate(connection, profile)

        Mockito.verify(connection).authenticateWithNone(freestyleLogin)
        Mockito.verify(connection, Mockito.never()).authenticateWithPassword(Mockito.anyString(), Mockito.anyString())
        assertEquals("", profile.sshUsername)
    }

    @Test fun rejectedOrBlankNativeTokenFailsWithoutPasswordFallback() {
        val connection = Mockito.mock(Connection::class.java)
        val profile = ServerProfile(sshAuthType = ServerProfile.SSH_AUTH_TOKEN).apply { sshRuntimeToken = "one-time-token" }
        Mockito.`when`(connection.authenticateWithNone("one-time-token")).thenReturn(false)
        assertFailsWith<SshAuthenticationException> { SshClient(observer).authenticate(connection, profile) }
        Mockito.verify(connection, Mockito.never()).authenticateWithPassword(Mockito.anyString(), Mockito.anyString())

        profile.sshRuntimeToken = ""
        assertFailsWith<SshTunnelException> { SshClient(observer).authenticate(connection, profile) }
    }

    @Test fun pinComparisonUsesExactOfferedHostKeyAndDoesNotPromptOnMismatch() {
        val key = "synthetic-public-host-key".toByteArray()
        val fingerprint = "SHA256:${Base64.getEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(key))}"
        val verifier = HostKeyVerifier(observer, fingerprint)
        assertTrue(verifier.verifyServerHostKey("gateway.invalid", 22, "ssh-ed25519", key))
        val changedKey = key.copyOf()
        changedKey[0] = (changedKey[0] + 1).toByte()
        assertFalse(verifier.verifyServerHostKey("gateway.invalid", 22, "ssh-ed25519", changedKey))
        assertFalse(verifier.verifyServerHostKey("gateway.invalid", 22, "", key))
        assertFailsWith<IllegalArgumentException> { SshHostKeyPin("not-a-fingerprint") }
    }

    @Test fun genericTransportExceptionsAreNotClassifiedAsTokenRejections() {
        val connection = Mockito.mock(Connection::class.java)
        val profile = ServerProfile(sshAuthType = ServerProfile.SSH_AUTH_TOKEN).apply { sshRuntimeToken = "token-unused-by-fixture" }
        Mockito.`when`(connection.authenticateWithNone(profile.sshRuntimeToken)).thenThrow(IOException("synthetic socket failure"))
        val error = assertFailsWith<IOException> { SshClient(observer).authenticate(connection, profile) }
        assertFalse(isTokenAuthenticationFailure(error))
    }

    @Test fun arbitraryProviderLoginCanBePreparedWithoutPersistingItsToken() = runBlocking {
        val freestyleLogin = "actual-vm-id+root:short-lived-freestyle-unit-test-token"
        val prepared = ProviderRegistry(tokenCache = object : com.gaurav.avnc.provider.instabox.TokenCache {
            override suspend fun load(cacheScope: String) = throw AssertionError("No provider cache for manual auth")
            override suspend fun save(token: com.gaurav.avnc.provider.instabox.EmbeddedToken, cacheScope: String) = throw AssertionError("No provider token minting")
            override suspend fun clear(cacheScope: String) = throw AssertionError("No provider token deletion")
        }).prepare(ProviderSettings(connector = ProviderRegistry.MANUAL, sshHost = "beta-ssh.freestyle.sh",
                sshAuthMode = SshAuthMode.SSH_AUTH_TOKEN, vncPort = 5901), ProviderSecrets(token = freestyleLogin))
        val profile = prepared.toServerProfile()
        assertEquals(SshAuthMode.SSH_AUTH_TOKEN, prepared.authMode)
        assertEquals(freestyleLogin, prepared.username)
        assertEquals(freestyleLogin, profile.sshRuntimeToken)
        assertEquals("", profile.sshUsername)
        assertEquals(ServerProfile.CHANNEL_SSH_TUNNEL, profile.channelType)
        assertEquals(0L, profile.ID)
        val serialized = Json.encodeToString(profile)
        assertFalse(serialized.contains("short-lived-freestyle-unit-test-token"))
        assertFalse(profile.toString().contains("short-lived-freestyle-unit-test-token"))
        assertFalse(ServerProfile(username = "rfbo", password = "synthetic-rfb-secret").toString().contains("synthetic-rfb-secret"))
    }
}
