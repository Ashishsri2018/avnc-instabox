/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.gaurav.avnc.provider

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ProviderRepositoryInstrumentedTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Before
    fun isolateTestVault() {
        // This is only the test application's synthetic fixture on the local disposable AVD.
        context.deleteSharedPreferences("provider_credentials_v1")
    }

    @Test
    fun savedSecretsAreEncryptedAndSurviveRepositoryRecreation() = runBlocking {
        val marker = "synthetic-never-a-provider-key-8296128028830221"
        val settings = ProviderSettings(connector = ProviderRegistry.MANUAL,
                label = "Fixture connection", sshHost = "localhost",
                sshUsername = "fixture", sshAuthMode = SshAuthMode.PASSWORD,
                vncHost = "127.0.0.1", vncPort = 5901)
        val id = ProviderRepository(context).save(settings,
                ProviderSecrets(token = marker, sshPassword = marker, vncPassword = marker))
        val plaintextStore = context.getSharedPreferences("provider_credentials_v1", Context.MODE_PRIVATE)
        val values = plaintextStore.all.values.map { it.toString() }
        assertFalse(values.contains(marker))
        assertFalse(values.any { it.contains(marker) })
        assertFalse(values.any { it.contains("synthetic-never-a-provider-key") })
        assertFalse(plaintextStore.contains("provider-$id"))
        assertEquals(plaintextStore.all.values.count { !it.toString().contains(marker) },
                plaintextStore.all.values.size)

        val reloaded = ProviderRepository(context).read(id)
        assertEquals(marker, reloaded.secrets.sshPassword)
        assertEquals(marker, reloaded.secrets.vncPassword)
        assertEquals(settings.copy(id = id), reloaded.settings)
        ProviderRepository(context).delete(id)
        assertNull(ProviderRepository(context).list().firstOrNull())
        assertFalse(context.getSharedPreferences("provider_credentials_v1", Context.MODE_PRIVATE)
                .all.values.any { it.toString().contains(marker) })
        assertFalse(plaintextStore.contains("freestyle-lease-fake"))
    }

    @Test
    fun corruptRecordDoesNotHideOtherConnectionsOrBreakObservation() = runBlocking {
        val settings = ProviderSettings(connector = ProviderRegistry.MANUAL,
                label = "Valid fixture connection", sshHost = "localhost",
                sshUsername = "fixture", sshAuthMode = SshAuthMode.PASSWORD,
                vncHost = "127.0.0.1", vncPort = 5901)
        val repository = ProviderRepository(context)
        val goodId = repository.save(settings, ProviderSecrets(token = "synthetic-fixture-token"))
        val store = ProviderRepository.createStore(context)
        val ids = listOfNotNull(store.getString("provider-ids", ""), "corrupt-fixture")
                .filter { it.isNotBlank() }.joinToString(",")
        assertTrue(store.edit()
                .putString("provider-corrupt-fixture", "{not-valid-json")
                .putString("provider-ids", ids)
                .commit())

        assertEquals(listOf(goodId), repository.list().map { it.settings.id })
        assertEquals(listOf(goodId), repository.observe().first().map { it.settings.id })
        var corruptReadFailed: Throwable? = null
        try {
            repository.read("corrupt-fixture")
        } catch (error: IllegalStateException) {
            corruptReadFailed = error
        }
        assertTrue(corruptReadFailed != null)
    }

    @Test
    fun leaseClearRequiresTheOwningIdentity() = runBlocking {
        val store = ProviderFreestyleLeaseStore(context)
        val marker = "synthetic-token"
        val newer = com.gaurav.avnc.provider.freestyle.FreestyleLeaseState(
                "new-identity", "vm-id", marker, Long.MAX_VALUE)
        store.save("fixture", newer)
        val encryptedStore = context.getSharedPreferences("provider_credentials_v1", Context.MODE_PRIVATE).all.values
                .map { it.toString() }.joinToString("")
        assertFalse(encryptedStore.contains(marker))
        store.clear("fixture", "old-identity")
        assertEquals(newer, store.load("fixture"))
        store.clear("fixture", "new-identity")
        assertNull(store.load("fixture"))
    }
}
