/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.gaurav.avnc.provider

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderRetryTest {
    private val now = 1_700_000_000_000L

    @Test
    fun unexpiredProviderLeaseSurvivesTransportReconnect() {
        val state = ProviderRetryState()
        val action = state.nextAction(true, true, false, now + 600_000, now)
        assertEquals(ProviderRetryAction.REUSE_TUNNEL, action)
        assertFalse(state.tokenRefreshUsed)
    }

    @Test
    fun oneConfirmedAuthRejectionGetsExactlyOneRefresh() {
        val state = ProviderRetryState()
        assertEquals(ProviderRetryAction.REFRESH_CREDENTIAL,
                state.nextAction(true, true, true, now + 600_000, now))
        assertTrue(state.tokenRefreshUsed)
        assertEquals(ProviderRetryAction.STOP,
                state.nextAction(true, true, true, now + 600_000, now))
    }

    @Test
    fun forcedRefreshReconnectCannotCauseSecondAuthenticationRetry() {
        val state = ProviderRetryState(initialForcedRefresh = true)
        assertEquals(ProviderRetryAction.STOP,
                state.nextAction(true, true, true, now + 600_000, now))
    }

    @Test
    fun genericTransportFailureCannotClearCachedProviderToken() {
        val state = ProviderRetryState()
        assertEquals(ProviderRetryAction.REUSE_TUNNEL,
                state.nextAction(true, true, false, now + 600_000, now))
        assertFalse(state.tokenRefreshUsed)
    }

    @Test
    fun manualTokenHasNoProviderApiRefreshOrRevocation() {
        val state = ProviderRetryState()
        assertEquals(ProviderRetryAction.STOP,
                state.nextAction(true, false, true, null, now))
        assertEquals(ProviderRetryAction.REUSE_TUNNEL,
                state.nextAction(true, false, false, null, now))
    }

    @Test
    fun expiredFreestyleTokenIsReprovisionedWithoutTransportRetryLoop() {
        val state = ProviderRetryState()
        assertEquals(ProviderRetryAction.REFRESH_CREDENTIAL,
                state.nextAction(true, true, false, now + 1_000, now))
        assertEquals(ProviderRetryAction.STOP,
                state.nextAction(true, false, false, now + 1_000, now))
    }

    @Test
    fun missingProviderCannotBeRetried() {
        assertEquals(ProviderRetryAction.STOP,
                ProviderRetryState().nextAction(false, true, true, now + 600_000, now))
    }
}
