/*
 * Copyright (c) 2026  AVNC provider contributors.
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaurav.avnc.provider.instabox

import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.util.UUID

/** Instabox-compatible REST adapter. API credentials and token-bearing usernames never reach a shell. */
class HttpProviderApi(baseUri: URI,
                       internal val idempotencyKey: () -> String = { UUID.randomUUID().toString() }) : ProviderApi {
    private val baseUri: URI = ProviderProtocolApi.requireEndpoint(baseUri)
    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }

    override suspend fun listMachines(apiKey: String): List<Machine> {
        val result = mutableListOf<Machine>()
        val seenCursors = mutableSetOf<String>()
        var cursor: String? = null
        do {
            val suffix = if (cursor == null) "" else "?cursor=${encode(cursor)}"
            val page = request<MachineListPage>("GET", "/v1/machines$suffix", apiKey)
            result += page.machines
            if (page.nextCursor != null && !seenCursors.add(page.nextCursor))
                throw IOException("Provider returned a repeated machine-list cursor")
            check(result.size <= MAX_MACHINES) { "Machine list exceeded trusted client limit" }
            cursor = page.nextCursor
        } while (cursor != null && result.size < MAX_MACHINES)
        return result
    }

    override suspend fun getMachine(apiKey: String, machineId: String): Machine = request("GET", machinePath(machineId), apiKey)
    override suspend fun startMachine(apiKey: String, machineId: String): MachineOperation = request("POST", "${machinePath(machineId)}/start", apiKey, null, idempotencyKey())
    override suspend fun resumeMachine(apiKey: String, machineId: String): MachineOperation = request("POST", "${machinePath(machineId)}/resume", apiKey, null, idempotencyKey())
    override suspend fun suspendMachine(apiKey: String, machineId: String): MachineOperation = request("POST", "${machinePath(machineId)}/suspend", apiKey, null, idempotencyKey())
    override suspend fun wakeMachine(apiKey: String, machineId: String): Machine = request("POST", "${machinePath(machineId)}/wake", apiKey, null, idempotencyKey())
    override suspend fun awaitOperation(apiKey: String, operationId: String): MachineOperation =
            request("GET", "/v1/operations/${encode(operationId)}?wait=25s", apiKey)
    override suspend fun desktop(apiKey: String, machineId: String, action: String, width: Int?, height: Int?): DesktopStatus =
            request("POST", "${machinePath(machineId)}/desktop", apiKey,
                    json.encodeToString(DesktopRequest(action, width, height)),
                    if (action == "status") null else idempotencyKey())
    override suspend fun createOrdinaryToken(apiKey: String, machineId: String, ttlSeconds: Long): EmbeddedToken =
            request("POST", "${machinePath(machineId)}/ssh-tokens", apiKey,
                    json.encodeToString(CreateTokenRequest(ttlSeconds, "avnc-android")), null)

    private suspend inline fun <reified T> request(method: String, path: String, apiKey: String,
                                                    body: String? = null, idempotency: String? = null): T {
        val url = ProviderProtocolApi.resolve(baseUri, path)
        val response = try {
            ProviderProtocolApi.execute("Instabox", url, method, body) { request ->
                // Instabox authenticates with X-API-Key, not OpenSSH or Freestyle's Authorization header.
                request.setRequestProperty("X-API-Key", apiKey)
                if (idempotency != null) request.setRequestProperty("Idempotency-Key", idempotency)
            }
        } catch (error: ProviderHttpException) {
            val envelope = error.fromOrElse({ responseBody -> json.decodeFromString<InstaboxErrorBody>(responseBody) }) {
                InstaboxErrorBody(InstaboxError(
                        code = "http_${error.status}",
                        message = "Instabox request failed (HTTP ${error.status})",
                        retryable = error.status in TRANSIENT_HTTP_STATUSES,
                        retryAfterSeconds = error.retryAfterSeconds))
            }
            throw InstaboxException(error.status, envelope.error.copy(
                    retryAfterSeconds = envelope.error.retryAfterSeconds ?: error.retryAfterSeconds))
        }
        return try {
            json.decodeFromString<T>(response)
        } catch (error: Exception) {
            throw IllegalStateException("Invalid or incomplete provider response for $path", error)
        }
    }

    companion object {
        private const val MAX_MACHINES = 500
        private val TRANSIENT_HTTP_STATUSES = setOf(429, 500, 502, 503, 504)
        private fun encode(value: String) = URLEncoder.encode(value, "UTF-8").replace("+", "%20")
        private fun machinePath(machineId: String): String {
            require(machineId.isNotBlank()) { "Machine ID is required" }
            return "/v1/machines/${encode(machineId)}"
        }
    }
}
