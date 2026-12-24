/*
 * Copyright (c) 2026  AVNC for Instabox contributors.
 * Copyright (c) 2021  Gaurav Ujjwal.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaurav.avnc.provider.instabox

import kotlinx.serialization.Serializable

/** The machine fields needed by this client. Unknown API fields are ignored. */
@Serializable
data class Machine(
        val id: String,
        val name: String,
        val state: String,
        val operationId: String? = null,
)

@Serializable
internal data class MachineListPage(
        val machines: List<Machine> = emptyList(),
        val nextCursor: String? = null,
)

/** Provider logs and commands are deliberately not deserialized or logged. */
@Serializable
data class DesktopStatus(
        val installed: Boolean = false,
        val installing: Boolean = false,
        val running: Boolean = false,
        val failed: Boolean = false,
        val hint: String? = null,
)

@Serializable
data class MachineOperation(
        val id: String,
        val machineId: String,
        val type: String,
        val state: String,
        val error: InstaboxError? = null,
        val machine: Machine? = null,
)

@Serializable
data class InstaboxError(
        val code: String = "unknown",
        val message: String = "Instabox request failed",
        val requestId: String? = null,
        val retryable: Boolean = false,
        val operationId: String? = null,
        val retryAfterSeconds: Long? = null,
)

@Serializable
internal data class InstaboxErrorBody(val error: InstaboxError)

@Serializable
internal data class DesktopRequest(
        val action: String,
        val width: Int? = null,
        val height: Int? = null,
)

/** Ordinary SSH token request. There is intentionally no background/noExpiry option. */
@Serializable
internal data class CreateTokenRequest(val ttlSeconds: Long, val name: String)

/**
 * A secret embedded credential. Its toString excludes token and command (which contains the token).
 */
@Serializable
class EmbeddedToken(
        val id: String,
        val name: String,
        val machineId: String,
        val host: String,
        val port: Int,
        val token: String,
        val hostKeyFingerprint: String = "",
        val expiresAt: String? = null,
) {
    init {
        require(id.isNotBlank())
        require(machineId.isNotBlank())
        require(host.isNotBlank())
        require(token.isNotBlank())
        require(port in 1..65535) { "Invalid SSH port" }
    }

    override fun toString() = "EmbeddedToken(id=$id, machineId=$machineId, expiresAt=$expiresAt)"
}

class InstaboxException(
        val status: Int,
        val error: InstaboxError,
) : Exception("${error.code} (HTTP $status)")

/** Network/transport errors are separate from the documented provider Error envelope. */
class InstaboxTransportException(cause: java.io.IOException) : java.io.IOException("Cannot contact Instabox", cause)

interface ProviderApi {
    suspend fun listMachines(apiKey: String): List<Machine>
    suspend fun getMachine(apiKey: String, machineId: String): Machine
    suspend fun startMachine(apiKey: String, machineId: String): MachineOperation
    suspend fun resumeMachine(apiKey: String, machineId: String): MachineOperation
    suspend fun suspendMachine(apiKey: String, machineId: String): MachineOperation
    suspend fun wakeMachine(apiKey: String, machineId: String): Machine
    suspend fun awaitOperation(apiKey: String, operationId: String): MachineOperation
    suspend fun desktop(apiKey: String, machineId: String, action: String, width: Int? = null, height: Int? = null): DesktopStatus
    suspend fun createOrdinaryToken(apiKey: String, machineId: String, ttlSeconds: Long): EmbeddedToken
}

data class PreparedConnection(
        val machine: Machine,
        val token: EmbeddedToken,
        val vncHost: String = "127.0.0.1",
        val vncPort: Int = 5901,
)
