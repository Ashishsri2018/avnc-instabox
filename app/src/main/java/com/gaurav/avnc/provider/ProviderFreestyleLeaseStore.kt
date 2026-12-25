/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.gaurav.avnc.provider

import android.content.Context
import com.gaurav.avnc.provider.freestyle.FreestyleLeaseState
import com.gaurav.avnc.provider.freestyle.FreestyleLeaseStore
import kotlinx.serialization.json.Json

/**
 * Encrypted, account-scoped leases retained across recreation and process restarts.
 * Only the encrypted provider preferences backend stores the identity and its token.
 */
class ProviderFreestyleLeaseStore(context: Context) : FreestyleLeaseStore {
    private val store by lazy { ProviderRepository.createStore(context.applicationContext) }
    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun load(cacheScope: String): FreestyleLeaseState? {
        val storeKey = key(cacheScope)
        val encoded = store.getString(storeKey, null) ?: return null
        val decoded = runCatching { json.decodeFromString(FreestyleLeaseState.serializer(), encoded) }.getOrNull()
        if (decoded == null) runCatching { store.edit().remove(storeKey).commit() }
        return decoded
    }

    override suspend fun save(cacheScope: String, lease: FreestyleLeaseState) {
        val value = json.encodeToString(FreestyleLeaseState.serializer(), lease)
        check(store.edit().putString(key(cacheScope), value).commit()) {
            "Cannot persist encrypted Freestyle lease"
        }
    }

    override suspend fun clear(cacheScope: String, expectedIdentityId: String?) = synchronized(store) {
        val storeKey = key(cacheScope)
        val encoded = store.getString(storeKey, null) ?: return@synchronized
        val stored = runCatching { json.decodeFromString(FreestyleLeaseState.serializer(), encoded) }.getOrNull()
        if (expectedIdentityId != null && stored != null && stored.identityId != expectedIdentityId) return@synchronized
        check(store.edit().remove(storeKey).commit()) {
            "Cannot remove encrypted Freestyle lease"
        }
    }

    private fun key(cacheScope: String) = "freestyle-lease-$cacheScope"
}
