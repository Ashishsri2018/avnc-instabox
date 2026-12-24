/*
 * Copyright (c) 2026  AVNC for Instabox contributors.
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaurav.avnc.viewmodel.service

import java.security.MessageDigest
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/** A single provider- or user-authorized SSH host key, never an accept-all shortcut. */
class SshHostKeyPin(fingerprint: String) {
    @OptIn(ExperimentalEncodingApi::class)
    val expectedDigest: ByteArray = fingerprint.trim()
            .removePrefix("SHA256:")
            .let { encoded ->
                require(encoded.isNotEmpty()) { "SSH host-key fingerprint is required" }
                val padding = "=".repeat((4 - encoded.length % 4) % 4)
                Base64.decode(encoded + padding)
            }
            .also { require(it.size == 32) { "SSH fingerprint must be a SHA256: Base64 digest" } }

    /** The keyAlgorithm describes its encoding, so the digest covers the exact offered key. */
    fun matches(keyAlgorithm: String, key: ByteArray): Boolean {
        if (keyAlgorithm.isBlank() || key.isEmpty()) return false
        return MessageDigest.isEqual(expectedDigest, MessageDigest.getInstance("SHA-256").digest(key))
    }
}
