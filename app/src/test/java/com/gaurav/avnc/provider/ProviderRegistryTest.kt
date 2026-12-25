/*
 * Copyright (c) 2026  AVNC for Instabox contributors.
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaurav.avnc.provider

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class ProviderRegistryTest {
    @Test
    fun manualTokenUsesEveryCustomTunnelSettingWithoutCallingProviderApi() : Unit = runBlocking {
        val settings = manualSettings(sshAuthMode = SshAuthMode.SSH_AUTH_TOKEN)
        val prepared = registry().prepare(settings, ProviderSecrets(token = "custom-user-token"))

        assertEquals("custom.example.test", prepared.sshHost)
        assertEquals(2222, prepared.sshPort)
        assertEquals("custom-user-token", prepared.username)
        assertEquals(SshAuthMode.SSH_AUTH_TOKEN, prepared.authMode)
        assertEquals("10.0.0.2", prepared.vncHost)
        assertEquals(5901, prepared.vncPort)
        assertEquals("SHA256:manual-test-pin", prepared.hostKeyFingerprint)
        assertEquals(5, prepared.imageQuality)
        assertFalse(prepared.useRawEncoding)
        assertNull(prepared.requestedDesktopSize)
        assertFalse(prepared.toString().contains("custom-user-token"))
    }

    @Test
    fun manualPasswordAndPrivateKeyAndAgentRemainDistinctModes() : Unit = runBlocking {
        val registry = registry()
        val password = registry.prepare(manualSettings(sshAuthMode = SshAuthMode.PASSWORD),
                ProviderSecrets(sshPassword = "synthetic-password"))
        val key = registry.prepare(manualSettings(sshAuthMode = SshAuthMode.PRIVATE_KEY),
                ProviderSecrets(privateKey = "synthetic-private-key"))

        assertEquals(SshAuthMode.PASSWORD, password.authMode)
        assertEquals("custom-user", password.username)
        assertEquals(SshAuthMode.PRIVATE_KEY, key.authMode)
        assertEquals("synthetic-private-key", key.privateKey)
    }

    @Test
    fun vncQualitySettingsAreForwardedToPreparedTunnelAndProfile() : Unit = runBlocking {
        val settings = manualSettings().copy(imageQuality = 2, useRawEncoding = true)
        val prepared = registry().prepare(settings, ProviderSecrets(token = "custom-user-token"))
        assertEquals(2, prepared.imageQuality)
        assertTrue(prepared.useRawEncoding)
        val profile = prepared.toServerProfile()
        assertEquals(2, profile.imageQuality)
        assertTrue(profile.useRawEncoding)
    }

    @Test
    fun requestedDesktopSizeIsOptionalAndRangeChecked() {
        val sized = PreparedTunnel("Custom", "ssh.example.test", 22, SshAuthMode.PASSWORD,
                "custom-user", "password", "", "", "127.0.0.1", 5900,
                desktopWidth = 1024, desktopHeight = 768)
        assertEquals(1024 to 768, sized.requestedDesktopSize)
        assertFailsWith<IllegalArgumentException> {
            PreparedTunnel("Custom", "ssh.example.test", 22, SshAuthMode.PASSWORD,
                    "custom-user", "password", "", "", "127.0.0.1", 5900,
                    desktopWidth = 100, desktopHeight = 768)
        }
    }

    @Test
    fun manualDiscoveryIsExplicitlyUnsupported() : Unit = runBlocking {
        assertFailsWith<UnsupportedOperationException> { registry().discover(manualSettings(), ProviderSecrets()) }
    }

    @Test
    fun unknownConnectorIsRejectedInsteadOfGuessed() : Unit = runBlocking {
        val settings = manualSettings(connector = "mystery-cloud")
        assertFailsWith<UnsupportedOperationException> { registry().prepare(settings, ProviderSecrets()) }
    }

    @Test
    fun providerSecretsAndPreparedTunnelDoNotPrintCredentials() {
        val secrets = ProviderSecrets(apiKey = "api-secret", token = "token-secret", sshPassword = "ssh-secret", privateKey = "private-secret")
        val tunnel = PreparedTunnel("Custom", "ssh.example.test", 22, SshAuthMode.PASSWORD,
                "custom-user", "password-secret", "private-secret", "", "127.0.0.1", 5900)
        for (secret in listOf("api-secret", "token-secret", "ssh-secret", "private-secret"))
            assertFalse(secrets.toString().contains(secret))
        for (secret in listOf("password-secret", "private-secret"))
            assertFalse(tunnel.toString().contains(secret))
    }

    @Test
    fun storedProviderValueEqualityComparesSecrets() {
        val settings = manualSettings()
        assertEquals(StoredProvider(settings, ProviderSecrets(apiKey = "fixture", vncPassword = "pin")),
                StoredProvider(settings, ProviderSecrets(apiKey = "fixture", vncPassword = "pin")))
        assertTrue(StoredProvider(settings, ProviderSecrets(apiKey = "fixture")) !=
                StoredProvider(settings, ProviderSecrets(apiKey = "other")))
    }

    private fun manualSettings(sshAuthMode: SshAuthMode = SshAuthMode.SSH_AUTH_TOKEN, connector: String = ProviderRegistry.MANUAL) = ProviderSettings(
            connector = connector,
            sshHost = "custom.example.test",
            sshPort = 2222,
            sshUsername = "custom-user",
            sshAuthMode = sshAuthMode,
            hostKeyFingerprint = "SHA256:manual-test-pin",
            vncHost = "10.0.0.2",
            vncPort = 5901,
    )

    private fun registry() = ProviderRegistry(httpFactory = { throw AssertionError("Manual connectors must not call provider APIs") },
            tokenCache = object : com.gaurav.avnc.provider.instabox.TokenCache {
                override suspend fun load(cacheScope: String) = throw AssertionError("Manual connectors must not read API token cache")
                override suspend fun save(token: com.gaurav.avnc.provider.instabox.EmbeddedToken, cacheScope: String) = throw AssertionError("Manual connectors must not write API token cache")
                override suspend fun clear(cacheScope: String) = throw AssertionError("Manual connectors must not clear API token cache")
            })
}
