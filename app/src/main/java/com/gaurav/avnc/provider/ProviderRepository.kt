/*
 * Copyright (c) 2026  AVNC provider contributors.
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaurav.avnc.provider

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.gaurav.avnc.provider.freestyle.FreestyleProvider
import com.gaurav.avnc.provider.freestyle.FreestyleLeaseStore
import com.gaurav.avnc.provider.instabox.HttpProviderApi
import com.gaurav.avnc.provider.instabox.ProviderApi
import com.gaurav.avnc.provider.instabox.ProviderProtocolApi
import com.gaurav.avnc.provider.instabox.TokenCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.Serializable
import java.net.URI
import java.util.UUID

/** All credentials and temporary remote leases use the same Keystore-encrypted preferences file. */
class ProviderRepository(
        context: Context,
        private val tokenCache: TokenCache = ProviderTokenCache(context),
        private val freestyleLeaseStore: FreestyleLeaseStore = ProviderFreestyleLeaseStore(context),
        private val httpFactory: (URI) -> ProviderApi = ::HttpProviderApi,
        private val freestyle: FreestyleProvider = FreestyleProvider(leaseStore = freestyleLeaseStore),
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val store by lazy { createStore(context.applicationContext) }
    private val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    private val registry by lazy { ProviderRegistry(httpFactory, tokenCache, freestyle) }

    fun observe(): Flow<List<StoredProvider>> = changes.onStart { emit(Unit) }.map { readAll() }.flowOn(Dispatchers.IO)
    suspend fun list(): List<StoredProvider> = withContext(Dispatchers.IO) { readAll() }
    suspend fun ids(): List<String> = withContext(Dispatchers.IO) { readIds() }

    suspend fun read(id: String): StoredProvider = withContext(Dispatchers.IO) {
        val raw = store.getString("provider-$id", null) ?: throw IllegalArgumentException("Unknown saved provider")
        decode(raw)
    }

    suspend fun save(settings: ProviderSettings, secrets: ProviderSecrets): String = withContext(Dispatchers.IO) {
        validate(settings)
        val id = if (settings.id == "default") UUID.randomUUID().toString() else settings.id
        val existing = if (settings.id != "default") runCatching { read(settings.id) }.getOrNull() else null
        val saved = StoredProvider(settings.copy(id = id), secrets)
        existing?.let { evictOldScope(it.settings, it.secrets, saved.settings, saved.secrets) }
        saveEncrypted(id, saved)
        changes.emit(Unit)
        id
    }

    /** Credential caches are keyed by connector, endpoint, machine and API key; never leave an old scope behind. */
    private suspend fun evictOldScope(oldSettings: ProviderSettings, oldSecrets: ProviderSecrets,
                                      newSettings: ProviderSettings, newSecrets: ProviderSecrets) {
        val oldScope = oldSettings.cacheScope(oldSecrets.apiKey)
        if (oldScope == newSettings.cacheScope(newSecrets.apiKey)) return
        if (oldSettings.connector == ProviderRegistry.FREESTYLE) {
            runCatching { freestyle.revokeStoredLease(oldSettings, oldSecrets) }
        }
        tokenCache.clear(oldScope)
        freestyleLeaseStore.clear(oldScope)
    }

    private fun saveEncrypted(id: String, saved: StoredProvider) {
        val ids = (readIds() + id).distinct()
        val ok = store.edit()
                .putString("provider-$id", encode(saved))
                .putString("provider-ids", ids.joinToString(","))
                .commit()
        check(ok) { "Cannot persist encrypted provider settings" }
    }

    suspend fun delete(id: String) = withContext(Dispatchers.IO) {
        val stored = runCatching { read(id) }.getOrNull()
        stored?.let {
            val scope = it.settings.cacheScope(it.secrets.apiKey)
            if (it.settings.connector == ProviderRegistry.FREESTYLE) {
                runCatching { freestyle.revokeStoredLease(it.settings, it.secrets) }
            }
            tokenCache.clear(scope)
            freestyleLeaseStore.clear(scope)
        }
        val remaining = readIds().filterNot { it == id }
        val ok = store.edit().remove("provider-$id").remove("token-$id") // Remove the legacy unused key too.
                .putString("provider-ids", remaining.joinToString(",")).commit()
        check(ok) { "Cannot delete encrypted provider settings" }
        changes.emit(Unit)
        Unit
    }

    suspend fun prepare(id: String, forceTokenRefresh: Boolean = false): PreparedTunnel {
        val stored = read(id)
        return registry.prepare(stored.settings, stored.secrets, forceTokenRefresh)
    }

    suspend fun pause(id: String): String = withContext(Dispatchers.IO) {
        val stored = read(id)
        registry.pause(stored.settings, stored.secrets)
    }

    suspend fun discover(settings: ProviderSettings, secrets: ProviderSecrets) = registry.discover(settings, secrets)
    fun defaults(connector: String) = ProviderRegistry.defaults(connector)

    private fun readAll(): List<StoredProvider> = readIds().mapNotNull { id ->
        val raw = store.getString("provider-$id", null) ?: return@mapNotNull null
        try {
            decode(raw)
        } catch (_: Exception) {
            // A single undecryptable/corrupt legacy record must not hide every valid saved connection.
            null
        }
    }
    private fun readIds(): List<String> = store.getString("provider-ids", "").orEmpty()
            .split(',').filter(String::isNotBlank).distinct()
    private fun decode(raw: String?): StoredProvider = try {
        json.decodeFromString(StoredProvider.serializer(), requireNotNull(raw))
    } catch (error: Exception) { throw IllegalStateException("Cannot decrypt stored connection", error) }
    private fun encode(stored: StoredProvider) = json.encodeToString(StoredProvider.serializer(), stored)

    private fun validate(settings: ProviderSettings) {
        require(settings.connector in listOf(ProviderRegistry.INSTABOX_COMPATIBLE, ProviderRegistry.FREESTYLE, ProviderRegistry.MANUAL)) {
            "Unsupported provider connector"
        }
        if (settings.connector != ProviderRegistry.MANUAL) ProviderProtocolApi.requireEndpoint(settings.endpoint())
        require(settings.vncHost.isNotBlank() && settings.vncPort in 1..65535) { "Invalid VNC target" }
        require(settings.sshHost.isNotBlank() || settings.connector == ProviderRegistry.INSTABOX_COMPATIBLE) { "SSH gateway required" }
        require(settings.sshPort in 1..65535) { "Invalid SSH port" }
        require(settings.width in 800..2560 && settings.height in 600..1600) { "Desktop size out of range" }
        require(settings.imageQuality in 0..9) { "VNC image quality must be between 0 and 9" }
        if (settings.connector == ProviderRegistry.FREESTYLE) require(settings.machineId.isNotBlank()) {
            "Freestyle requires a VM slug or ID"
        }
    }

    companion object {
        fun createStore(context: Context): android.content.SharedPreferences = EncryptedSharedPreferences.create(
                context, "provider_credentials_v1", MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM)
    }
}
