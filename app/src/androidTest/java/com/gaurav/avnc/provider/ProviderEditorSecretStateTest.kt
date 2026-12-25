/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.gaurav.avnc.provider

import android.content.Intent
import android.os.Bundle
import android.os.Parcel
import android.widget.EditText
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.gaurav.avnc.App
import com.gaurav.avnc.R
import com.gaurav.avnc.inPopup
import com.gaurav.avnc.instrumentation
import com.gaurav.avnc.pollingAssert
import com.gaurav.avnc.targetApp
import com.gaurav.avnc.targetContext
import com.gaurav.avnc.ui.provider.ProviderEditorActivity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ProviderEditorSecretStateTest {
    private val markers = mapOf(
            R.id.apiKeyInput to "synthetic-editor-api-key-9481273",
            R.id.tokenInput to "synthetic-editor-token-9481274",
            R.id.sshPasswordInput to "synthetic-editor-ssh-password-9481275",
            R.id.privateKeyInput to "synthetic-editor-private-key-9481276",
            R.id.vncPasswordInput to "synthetic-editor-vnc-password-9481277",
    )

    @Test
    fun newlyTypedSecretsAreNotSavedInInstanceStateAndSurviveRecreation() {
        val intent = Intent(targetContext, ProviderEditorActivity::class.java)
                .putExtra(ProviderEditorActivity.EXTRA_CONNECTOR, ProviderRegistry.MANUAL)
        ActivityScenario.launch<ProviderEditorActivity>(intent).use { scenario ->
            scenario.onActivity { activity ->
                markers.forEach { (id, marker) -> activity.findViewById<EditText>(id).setText(marker) }
                assertSecretsAbsentFromSavedState(activity)
            }
            scenario.recreate()
            scenario.onActivity { activity -> assertSecretFields(activity) }
        }
    }

    @Test
    fun switchingConnectorClearsProviderScopedSecretsAndHostPin() {
        val intent = Intent(targetContext, ProviderEditorActivity::class.java)
                .putExtra(ProviderEditorActivity.EXTRA_CONNECTOR, ProviderRegistry.INSTABOX_COMPATIBLE)
        ActivityScenario.launch<ProviderEditorActivity>(intent).use { scenario ->
            scenario.onActivity { activity ->
                mapOf(
                        R.id.apiKeyInput to "synthetic-switch-api-key",
                        R.id.machineIdInput to "synthetic-switch-machine",
                        R.id.tokenInput to "synthetic-switch-token",
                        R.id.sshPasswordInput to "synthetic-switch-ssh-password",
                        R.id.privateKeyInput to "synthetic-switch-private-key",
                        R.id.vncPasswordInput to "synthetic-switch-vnc-password",
                        R.id.hostKeyFingerprintInput to "SHA256:synthetic-switch-pin",
                ).forEach { (id, marker) -> activity.findViewById<EditText>(id).setText(marker) }
            }
            onView(withId(R.id.connectorInput)).perform(click())
            onView(withText("Freestyle API")).inPopup().perform(click())
            scenario.onActivity { activity ->
                listOf(R.id.apiKeyInput, R.id.machineIdInput, R.id.tokenInput,
                        R.id.sshPasswordInput, R.id.privateKeyInput,
                        R.id.vncPasswordInput, R.id.hostKeyFingerprintInput).forEach { id ->
                    assertEquals("", activity.findViewById<EditText>(id).text.toString())
                }
            }
        }
    }

    @Test
    fun repositoryLoadedSecretsAreNotSavedInInstanceStateAndSurviveRecreation() {
        val repository = (targetApp as App).providerRepository
        val settings = ProviderSettings(connector = ProviderRegistry.MANUAL, label = "Secret editor fixture",
                sshHost = "localhost", sshUsername = "fixture", sshAuthMode = SshAuthMode.PASSWORD,
                vncHost = "127.0.0.1", vncPort = 5901)
        val secrets = ProviderSecrets(apiKey = markers.getValue(R.id.apiKeyInput),
                token = markers.getValue(R.id.tokenInput),
                sshPassword = markers.getValue(R.id.sshPasswordInput),
                privateKey = markers.getValue(R.id.privateKeyInput),
                vncPassword = markers.getValue(R.id.vncPasswordInput))
        val id = runBlocking { repository.save(settings, secrets) }
        try {
            val intent = Intent(targetContext, ProviderEditorActivity::class.java)
                    .putExtra(ProviderEditorActivity.EXTRA_ID, id)
            ActivityScenario.launch<ProviderEditorActivity>(intent).use { scenario ->
                pollingAssert { scenario.onActivity { activity -> assertSecretFields(activity) } }
                scenario.onActivity { activity -> assertSecretsAbsentFromSavedState(activity) }
                scenario.recreate()
                scenario.onActivity { activity -> assertSecretFields(activity) }
            }
        } finally {
            runBlocking { repository.delete(id) }
        }
    }

    private fun assertSecretFields(activity: ProviderEditorActivity) {
        markers.forEach { (id, marker) ->
            assertEquals(marker, activity.findViewById<EditText>(id).text.toString())
        }
    }

    private fun assertSecretsAbsentFromSavedState(activity: ProviderEditorActivity) {
        val state = Bundle()
        instrumentation.callActivityOnSaveInstanceState(activity, state)
        val bytes = marshall(state)
        markers.values.forEach { marker ->
            assertFalse("Secret was preserved in instance state",
                    bytes.contains(marker.toByteArray(Charsets.UTF_8)) ||
                            bytes.contains(marker.toByteArray(Charsets.UTF_16LE)) ||
                            bytes.contains(marker.toByteArray(Charsets.UTF_16BE)))
        }
    }

    private fun marshall(state: Bundle): ByteArray {
        val parcel = Parcel.obtain()
        try {
            parcel.writeBundle(state)
            return parcel.marshall()
        } finally {
            parcel.recycle()
        }
    }

    private fun ByteArray.contains(needle: ByteArray): Boolean {
        if (needle.isEmpty() || needle.size > size) return false
        outer@ for (start in 0..size - needle.size) {
            for (offset in needle.indices) {
                if (this[start + offset] != needle[offset]) continue@outer
            }
            return true
        }
        return false
    }
}
