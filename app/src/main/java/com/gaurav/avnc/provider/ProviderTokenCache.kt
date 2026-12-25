/*
 * Copyright (c) 2026  AVNC provider contributors.
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.gaurav.avnc.provider

import android.content.Context
import com.gaurav.avnc.provider.instabox.EmbeddedToken
import com.gaurav.avnc.provider.instabox.TokenCache
import kotlinx.serialization.json.Json

/** Use the Instabox token's exact scope key: it includes endpoint, provider ID and machine. */
class ProviderTokenCache(context: Context) : TokenCache {
    private val store by lazy { ProviderRepository.createStore(context.applicationContext) }
    private val json = Json { ignoreUnknownKeys = true }
    override suspend fun load(cacheScope: String): EmbeddedToken? {
        val raw = store.getString("token-$cacheScope", null) ?: return null
        return try { json.decodeFromString(EmbeddedToken.serializer(), raw) } catch (_: Exception) { null }
    }
    override suspend fun save(token: EmbeddedToken, cacheScope: String) {
        check(store.edit().putString("token-$cacheScope", json.encodeToString(EmbeddedToken.serializer(), token)).commit()) {
            "Cannot persist encrypted SSH token"
        }
    }
    override suspend fun clear(cacheScope: String) {
        check(store.edit().remove("token-$cacheScope").commit()) {
            "Cannot remove encrypted SSH token"
        }
    }
}
