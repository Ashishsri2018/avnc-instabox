/*
 * Copyright (c) 2026  AVNC provider contributors.
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaurav.avnc.provider

import com.gaurav.avnc.model.ServerProfile
import com.gaurav.avnc.provider.freestyle.FreestyleProvider
import com.gaurav.avnc.provider.instabox.ConnectionOptions
import com.gaurav.avnc.provider.instabox.HttpProviderApi
import com.gaurav.avnc.provider.instabox.InstaboxProvisioner
import com.gaurav.avnc.provider.instabox.ProviderApi
import com.gaurav.avnc.provider.instabox.TokenCache
import com.gaurav.avnc.provider.instabox.expiryMs
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.net.URI
import java.security.MessageDigest

/** Different authentication methods are distinct, not a token disguised as a password. */
enum class SshAuthMode { PASSWORD, PRIVATE_KEY, SSH_AUTH_TOKEN }

@kotlinx.serialization.Serializable
data class ProviderSettings(
        val id: String = "default",
        val label: String = "Provider connection",
        val connector: String = ProviderRegistry.INSTABOX_COMPATIBLE,
        val apiBaseUrl: String = "https://api.instabox.sh",
        val machineId: String = "",
        val sshHost: String = "",
        val sshPort: Int = 22,
        val sshUsername: String = "",
        val sshAuthMode: SshAuthMode = SshAuthMode.SSH_AUTH_TOKEN,
        val hostKeyFingerprint: String = "",
        val vncHost: String = "127.0.0.1",
        val vncPort: Int = 5901,
        val width: Int = 1280,
        val height: Int = 800,
        val imageQuality: Int = 5,
        val useRawEncoding: Boolean = false,
)

@kotlinx.serialization.Serializable
data class ProviderSecrets(
        val apiKey: String? = null,
        val token: String? = null,
        val sshPassword: String? = null,
        val privateKey: String? = null,
        val vncPassword: String? = null,
) {
    override fun toString() = "ProviderSecrets(<redacted>)"
}

@kotlinx.serialization.Serializable
data class StoredProvider(
        val settings: ProviderSettings,
        val secrets: ProviderSecrets = ProviderSecrets(),
) {
    override fun toString() = "StoredProvider(id=${settings.id})"
}

data class ProviderMachine(val id: String, val label: String, val state: String)

/** Revoked on setup failure/disconnect. Lease credentials exist only in a redacted runtime closure. */
interface ProviderLease {
    suspend fun revoke()
}

interface ConnectionProvider {
    suspend fun discover(settings: ProviderSettings, secrets: ProviderSecrets): List<ProviderMachine>
    suspend fun prepare(settings: ProviderSettings, secrets: ProviderSecrets, forceTokenRefresh: Boolean = false): PreparedTunnel
    suspend fun pause(settings: ProviderSettings, secrets: ProviderSecrets): String
}

/** Runtime parameters for the native tunnel. Never parsed as an SSH shell command. */
class PreparedTunnel(
        val profileName: String,
        val sshHost: String,
        val sshPort: Int,
        val authMode: SshAuthMode,
        val username: String,
        val password: String,
        val privateKey: String,
        val hostKeyFingerprint: String,
        val vncHost: String,
        val vncPort: Int,
        val vncPassword: String = "",
        val expiryMs: Long? = null,
        /** Only API provisioners allow automatic token refresh; pasted logins never do. */
        val canRefreshToken: Boolean = false,
        /** Forwarded to the gateway so remote temporary identities can be revoked on disconnect. */
        val lease: ProviderLease? = null,
        val imageQuality: Int = 5,
        val useRawEncoding: Boolean = false,
        val desktopWidth: Int = 0,
        val desktopHeight: Int = 0,
) {
    init {
        require(sshHost.isNotBlank()) { "SSH gateway host is required" }
        require(sshPort in 1..65535) { "SSH port must be between 1 and 65535" }
        require(vncHost.isNotBlank()) { "VNC target host is required" }
        require(vncPort in 1..65535) { "VNC port must be between 1 and 65535" }
        require(imageQuality in 0..9) { "VNC image quality must be between 0 and 9" }
        require((desktopWidth == 0 && desktopHeight == 0) ||
                (desktopWidth in 800..2560 && desktopHeight in 600..1600)) {
            "Desktop size must be 800-2560 by 600-1600"
        }
        if (authMode == SshAuthMode.PRIVATE_KEY) require(privateKey.isNotBlank()) { "A private key is required" }
    }

    val requestedDesktopSize: Pair<Int, Int>?
        get() = if (desktopWidth > 0 && desktopHeight > 0) desktopWidth to desktopHeight else null

    override fun toString() = "PreparedTunnel(sshHost=$sshHost, sshPort=$sshPort, authMode=$authMode, vncHost=$vncHost, vncPort=$vncPort, expiryMs=$expiryMs)"
}

/** Select only explicitly registered protocols. Do not guess arbitrary APIs to be Instabox-compatible. */
class ProviderRegistry private constructor(
        private val connectors: MutableMap<String, ConnectionProvider>,
        private val tokenCaches: MutableMap<String, TokenCache>,
) {
    constructor(httpFactory: (URI) -> ProviderApi = ::HttpProviderApi,
                tokenCache: TokenCache,
                freestyle: FreestyleProvider = FreestyleProvider()) : this(
                    mutableMapOf(INSTABOX_COMPATIBLE to CompatibleRestProvider(httpFactory, tokenCache),
                            FREESTYLE to FreestyleConnectionProvider(freestyle), MANUAL to ManualSshVncProvider()),
                    mutableMapOf(INSTABOX_COMPATIBLE to tokenCache))

    fun supportedConnectors() = connectors.keys.toList()

    suspend fun discover(settings: ProviderSettings, secrets: ProviderSecrets): List<ProviderMachine> =
            connector(settings).discover(settings, secrets)

    suspend fun prepare(settings: ProviderSettings, secrets: ProviderSecrets, forceTokenRefresh: Boolean = false): PreparedTunnel {
        if (forceTokenRefresh) tokenCaches[settings.connector]?.clear(settings.cacheScope(secrets.apiKey))
        return connector(settings).prepare(settings, secrets, forceTokenRefresh)
    }

    suspend fun pause(settings: ProviderSettings, secrets: ProviderSecrets): String =
            connector(settings).pause(settings, secrets)

    private fun connector(settings: ProviderSettings): ConnectionProvider = connectors[settings.connector]
            ?: throw UnsupportedOperationException("Unsupported provider connector: ${settings.connector}")

    companion object {
        const val INSTABOX_COMPATIBLE = "instabox-compatible"
        const val FREESTYLE = "freestyle-api"
        const val MANUAL = "manual-ssh-vnc"
        fun defaults(connector: String): ProviderSettings = when (connector) {
            FREESTYLE -> ProviderSettings(connector = FREESTYLE, apiBaseUrl = "https://api.freestyle.sh",
                    sshHost = "beta-ssh.freestyle.sh", sshUsername = "root", label = "Freestyle desktop")
            MANUAL -> ProviderSettings(connector = MANUAL, apiBaseUrl = "", label = "Manual SSH-VNC")
            INSTABOX_COMPATIBLE -> ProviderSettings(label = "Instabox desktop")
            else -> throw IllegalArgumentException("Unsupported provider connector: $connector")
        }
    }
}

class CompatibleRestProvider(private val apiFactory: (URI) -> ProviderApi, private val tokenCache: TokenCache) : ConnectionProvider {
    private val mutex = Mutex()

    override suspend fun discover(settings: ProviderSettings, secrets: ProviderSecrets) =
            apiFactory(settings.endpoint()).listMachines(requireApiKey(secrets))
                    .map { ProviderMachine(it.id, it.name, it.state) }

    override suspend fun prepare(settings: ProviderSettings, secrets: ProviderSecrets, forceTokenRefresh: Boolean): PreparedTunnel {
        require(settings.machineId.isNotBlank()) { "Machine ID is required" }
        return mutex.withLock {
            val token = InstaboxProvisioner(apiFactory(settings.endpoint()), tokenCache)
                    .prepare(requireApiKey(secrets), ConnectionOptions(settings.machineId, settings.vncHost,
                            settings.vncPort, settings.width, settings.height, settings.cacheScope(secrets.apiKey))).token
            PreparedTunnel(profileName = settings.label.ifBlank { token.machineId }, sshHost = token.host, sshPort = token.port,
                    authMode = SshAuthMode.SSH_AUTH_TOKEN, username = token.token, password = "", privateKey = "",
                    hostKeyFingerprint = settings.hostKeyFingerprint.ifBlank { token.hostKeyFingerprint },
                    vncHost = settings.vncHost, vncPort = settings.vncPort, vncPassword = secrets.vncPassword.orEmpty(),
                    expiryMs = token.expiryMs(), canRefreshToken = true,
                    imageQuality = settings.imageQuality, useRawEncoding = settings.useRawEncoding,
                    desktopWidth = settings.width, desktopHeight = settings.height)
        }
    }

    override suspend fun pause(settings: ProviderSettings, secrets: ProviderSecrets): String {
        require(settings.machineId.isNotBlank()) { "Machine ID is required" }
        return mutex.withLock {
            InstaboxProvisioner(apiFactory(settings.endpoint()), tokenCache)
                    .pauseMachine(requireApiKey(secrets), settings.machineId)
        }
    }

    private fun requireApiKey(secrets: ProviderSecrets) = secrets.apiKey.orEmpty()
            .also { require(it.isNotBlank()) { "An API key is required" } }
}

class FreestyleConnectionProvider(private val provider: FreestyleProvider) : ConnectionProvider {
    override suspend fun discover(settings: ProviderSettings, secrets: ProviderSecrets) = provider.discover(settings, secrets)
    override suspend fun prepare(settings: ProviderSettings, secrets: ProviderSecrets, forceTokenRefresh: Boolean) =
            provider.prepare(settings, secrets, forceTokenRefresh)
    override suspend fun pause(settings: ProviderSettings, secrets: ProviderSecrets): String =
            provider.pause(settings, secrets)
}

/** Pasted SSH settings make no API calls and do not receive a secret agent/nonexistent delegation. */
class ManualSshVncProvider : ConnectionProvider {
    override suspend fun discover(settings: ProviderSettings, secrets: ProviderSecrets): List<ProviderMachine> {
        throw UnsupportedOperationException("Manual SSH-VNC does not support provider discovery")
    }

    override suspend fun pause(settings: ProviderSettings, secrets: ProviderSecrets): String {
        throw UnsupportedOperationException("Manual SSH-VNC has no provider machine to pause")
    }

    override suspend fun prepare(settings: ProviderSettings, secrets: ProviderSecrets, forceTokenRefresh: Boolean) = PreparedTunnel(
            profileName = settings.label.ifBlank { settings.sshHost }, sshHost = settings.sshHost, sshPort = settings.sshPort,
            authMode = settings.sshAuthMode,
            username = if (settings.sshAuthMode == SshAuthMode.SSH_AUTH_TOKEN)
                secrets.token.orEmpty().also { require(it.isNotBlank()) { "An SSH token is required" } }
            else settings.sshUsername.also { require(it.isNotBlank()) { "An SSH username is required" } },
            password = if (settings.sshAuthMode == SshAuthMode.PASSWORD) secrets.sshPassword.orEmpty() else "",
            privateKey = if (settings.sshAuthMode == SshAuthMode.PRIVATE_KEY) secrets.privateKey.orEmpty() else "",
            hostKeyFingerprint = settings.hostKeyFingerprint, vncHost = settings.vncHost, vncPort = settings.vncPort,
            vncPassword = secrets.vncPassword.orEmpty(),
            imageQuality = settings.imageQuality, useRawEncoding = settings.useRawEncoding)
}

fun ProviderSettings.endpoint(): URI = URI.create(apiBaseUrl)

fun ProviderSettings.cacheScope(apiKey: String? = null): String = MessageDigest.getInstance("SHA-256")
        .digest("$id|$connector|$apiBaseUrl|$machineId|${apiKey.orEmpty()}".toByteArray()).joinToString("") { "%02x".format(it) }

/** Tokens and RFB passwords never leave the transient buffer used by this process. */
fun PreparedTunnel.toServerProfile() = ServerProfile(
        name = profileName, host = vncHost, port = vncPort, channelType = ServerProfile.CHANNEL_SSH_TUNNEL,
        sshHost = sshHost, sshPort = sshPort, sshUsername = if (authMode == SshAuthMode.SSH_AUTH_TOKEN) "" else username,
        sshAuthType = when (authMode) {
            SshAuthMode.SSH_AUTH_TOKEN -> ServerProfile.SSH_AUTH_TOKEN
            SshAuthMode.PASSWORD -> ServerProfile.SSH_AUTH_PASSWORD
            SshAuthMode.PRIVATE_KEY -> ServerProfile.SSH_AUTH_KEY
        },
        sshPassword = password, sshPrivateKey = privateKey,
        imageQuality = imageQuality, useRawEncoding = useRawEncoding).apply {
    if (authMode == SshAuthMode.SSH_AUTH_TOKEN) sshRuntimeToken = this@toServerProfile.username
    password = vncPassword
    sshHostKeyFingerprint = hostKeyFingerprint
}
