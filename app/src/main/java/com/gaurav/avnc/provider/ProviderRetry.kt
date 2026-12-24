/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.gaurav.avnc.provider

/** Retry bookkeeping is independent of HTTP and native sockets; transport failures are not auth failures. */
enum class ProviderRetryAction { STOP, REUSE_TUNNEL, REFRESH_CREDENTIAL }

class ProviderRetryState(initialForcedRefresh: Boolean = false) {
    var tokenRefreshUsed = initialForcedRefresh
        private set

    fun nextAction(processHasProvider: Boolean, canRefreshToken: Boolean, tokenAuthenticationFailed: Boolean,
                   expiryMs: Long?, nowMs: Long = System.currentTimeMillis()): ProviderRetryAction {
        if (!processHasProvider) return ProviderRetryAction.STOP
        if (tokenAuthenticationFailed) {
            if (!canRefreshToken || tokenRefreshUsed) return ProviderRetryAction.STOP
            tokenRefreshUsed = true
            // A usable credential can fail for a reason other than the native SSH authentication transaction.
            // Provision again only after the explicitly classified authentication rejection.
            return ProviderRetryAction.REFRESH_CREDENTIAL
        }
        val usable = expiryMs == null || expiryMs > nowMs + REFRESH_MARGIN_MS
        if (!usable) {
            return if (canRefreshToken) ProviderRetryAction.REFRESH_CREDENTIAL else ProviderRetryAction.STOP
        }
        return ProviderRetryAction.REUSE_TUNNEL
    }

    companion object {
        private const val REFRESH_MARGIN_MS = 5_000L
    }
}
