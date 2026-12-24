/*
 * Copyright (c) 2026  AVNC provider contributors. SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.gaurav.avnc.provider

import com.gaurav.avnc.provider.instabox.InstaboxException
import com.gaurav.avnc.provider.instabox.InstaboxTransportException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import java.io.IOException
import java.net.SocketTimeoutException

/** Do not serialize arbitrary provider responses, commands, credentials or private keys into the UI. */
fun providerErrorMessage(error: Throwable): String = when (error) {
    is TimeoutCancellationException, is SocketTimeoutException -> "Provider did not become ready before the connection deadline. Check its machine/desktop state and retry."
    is CancellationException -> error.message ?: "Connection setup was cancelled"
    is InstaboxException -> buildText(error)
    is InstaboxTransportException -> error.cause?.message ?: "Cannot contact provider API"
    is java.security.GeneralSecurityException -> "Cannot open encrypted provider settings. The stored credentials may be locked or invalid; add the connection again."
    is UnsupportedOperationException, is IllegalArgumentException, is IllegalStateException,
    is IOException -> error.message ?: error.javaClass.simpleName
    else -> "Connection failed"
}

private fun buildText(error: InstaboxException): String {
    val detail = error.error.message.take(500)
    val suffix = if (error.error.operationId != null) " (operation ID: ${error.error.operationId})" else ""
    return "Provider error ${error.status}: $detail$suffix"
}
