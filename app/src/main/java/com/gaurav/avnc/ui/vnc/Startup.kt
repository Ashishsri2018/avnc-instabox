/*
 * Copyright (c) 2026  Gaurav Ujjwal.
 *
 * SPDX-License-Identifier:  GPL-3.0-or-later
 *
 * See COPYING.txt for more details.
 */

package com.gaurav.avnc.ui.vnc

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.core.os.BundleCompat
import com.gaurav.avnc.model.ServerProfile
import com.gaurav.avnc.model.db.MainDb
import com.gaurav.avnc.model.db.ServerProfileDao
import com.gaurav.avnc.viewmodel.VncViewModel
import com.gaurav.avnc.vnc.VncUri


/**********************************************************************************************
 * [VncActivity] startup utilities
 *********************************************************************************************/
private const val PROFILE_KEY = "com.gaurav.avnc.server_profile"
private const val PROFILE_ID_KEY = "com.gaurav.avnc.server_profile_id"
private const val PROVIDER_ID_KEY = "com.gaurav.avnc.provider_id"
private const val PROVIDER_FORCE_REFRESH_KEY = "com.gaurav.avnc.provider_force_token_refresh"

fun Bundle.putProfile(profile: ServerProfile) {
    putParcelable(PROFILE_KEY, profile)
}

fun Bundle.getProfile(): ServerProfile? {
    return BundleCompat.getParcelable(this, PROFILE_KEY, ServerProfile::class.java)
}

fun createVncIntent(context: Context, profile: ServerProfile): Intent {
    return Intent(context, VncActivity::class.java).apply {
        if (profile.isSaved())
            putExtra(PROFILE_ID_KEY, profile.ID)
        else
            putExtra(PROFILE_KEY, profile)
    }
}

fun startVncActivity(source: Activity, profile: ServerProfile) {
    source.startActivity(createVncIntent(source, profile))
}

fun startVncActivity(source: Activity, uri: VncUri) {
    startVncActivity(source, uri.toServerProfile())
}

/** Only the opaque saved-provider ID enters the Intent. Credential-bearing profiles never cross this boundary. */
internal fun createProviderVncIntent(context: Context, providerId: String, forceTokenRefresh: Boolean = false): Intent =
        Intent(context, VncActivity::class.java).putExtra(PROVIDER_ID_KEY, providerId)
                .putExtra(PROVIDER_FORCE_REFRESH_KEY, forceTokenRefresh)

fun startProviderVncActivity(source: Activity, providerId: String) {
    source.startActivity(createProviderVncIntent(source, providerId))
}


/**********************************************************************************************
 * Argument parser
 *********************************************************************************************/
sealed class StartupArg {
    data class Profile(val profile: ServerProfile) : StartupArg()
    data class ProfileId(val id: Long) : StartupArg()
    data class ProviderConnection(val id: String, val forceTokenRefresh: Boolean = false) : StartupArg()
}

class MissingStartupArgException : Exception()

fun parseStartupArg(intent: Intent, savedState: Bundle?): StartupArg {
    // Prefer to use profile if available to keep changes across activity restarts.
    val profile = savedState?.getProfile() ?: intent.extras?.getProfile()
    if (profile != null)
        return StartupArg.Profile(profile.copy())  //Create a copy to avoid modification to source profile


    val id = intent.getLongExtra(PROFILE_ID_KEY, 0)
    if (id != 0L)
        return StartupArg.ProfileId(id)

    val providerId = intent.getStringExtra(PROVIDER_ID_KEY)
            ?: savedState?.getString(PROVIDER_ID_KEY)
    if (providerId != null)
        return StartupArg.ProviderConnection(providerId,
                    intent.getBooleanExtra(PROVIDER_FORCE_REFRESH_KEY, false))

    throw MissingStartupArgException()
}

/**********************************************************************************************
 * Session start
 *********************************************************************************************/

fun putOutStateProviderId(outState: Bundle, providerId: String) {
    outState.putString(PROVIDER_ID_KEY, providerId)
}

class InvalidProfileIdException(val id: Long) : Exception("Error: Invalid Server ID")

suspend fun startSession(startupArg: StartupArg, viewModel: VncViewModel) {
    val dao = MainDb.getInstance(viewModel.app).serverProfileDao
    when (startupArg) {
        is StartupArg.ProviderConnection -> viewModel.initProviderConnection(startupArg.id, startupArg.forceTokenRefresh)
        is StartupArg.Profile -> viewModel.initConnection(loadProfile(startupArg, dao))
        is StartupArg.ProfileId -> viewModel.initConnection(loadProfile(startupArg, dao))
    }
}

private suspend fun loadProfile(startupArg: StartupArg, dao: ServerProfileDao): ServerProfile {
    when (startupArg) {
        is StartupArg.Profile -> return startupArg.profile
        is StartupArg.ProfileId -> return dao.getByID(startupArg.id)
                                          ?: throw InvalidProfileIdException(startupArg.id)
        is StartupArg.ProviderConnection -> throw IllegalArgumentException("Provider connections use encrypted provider IDs, not Room profiles")
    }
}