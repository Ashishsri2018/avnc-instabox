/*
 * Copyright (c) 2026  AVNC provider contributors. SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.gaurav.avnc.provider.instabox

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI

/** Shared bounded HTTP transport; protocol/error parsing remains specific to each provider adapter. */
object ProviderProtocolApi {
    fun requireEndpoint(endpoint: URI): URI {
        val host = endpoint.host.orEmpty().lowercase()
        require(endpoint.scheme == "https" || (endpoint.scheme == "http" && host in setOf("localhost", "127.0.0.1", "::1"))) {
            "Remote provider endpoints must use HTTPS"
        }
        require(host.isNotBlank() && endpoint.userInfo == null && endpoint.query == null && endpoint.fragment == null) {
            "Provider URL must contain only a host, optional port and trusted base path"
        }
        return endpoint
    }

    /** Encode individual path/query values first, then join them as an already-escaped URI. */
    fun resolve(endpoint: URI, pathAndQuery: String): URI {
        require(pathAndQuery.startsWith("/"))
        return URI.create(endpoint.toASCIIString().trimEnd('/') + pathAndQuery)
    }

    suspend fun execute(name: String, url: URI, method: String, body: String?,
                        configure: (HttpURLConnection) -> Unit): String = withContext(Dispatchers.IO) {
        val request = url.toURL().openConnection() as HttpURLConnection
        var fullyConsumed = false
        try {
            request.requestMethod = method
            request.connectTimeout = 15_000
            request.readTimeout = 45_000
            request.instanceFollowRedirects = false
            request.useCaches = false
            request.setRequestProperty("Accept", "application/json")
            configure(request)
            if (body != null) {
                request.doOutput = true
                request.setRequestProperty("Content-Type", "application/json")
                request.outputStream.bufferedWriter().use { it.write(body) }
            }
            val status = request.responseCode
            val text = (if (status in 200..299) request.inputStream else request.errorStream)?.boundedText() ?: ""
            fullyConsumed = true
            if (status !in 200..299) throw ProviderHttpException(status, name, text,
                    request.getHeaderField("Retry-After")?.trim()?.toLongOrNull()?.takeIf { it >= 0 })
            text
        } catch (error: ProviderHttpException) {
            throw error
        } catch (error: java.io.IOException) {
            throw InstaboxTransportException(error)
        } finally {
            // Closing a fully consumed stream returns the socket to the keep-alive pool.
            if (!fullyConsumed) request.disconnect()
        }
    }

    fun <T> parseError(text: String, status: Int, decode: (String) -> T): T = try { decode(text) }
    catch (_: Exception) { throw IllegalStateException("Malformed provider error response (HTTP $status)") }

    /** Error bodies from proxies are not guaranteed to follow the provider envelope. */
    fun <T> parseErrorOr(text: String, status: Int, decode: (String) -> T, fallback: () -> T): T =
            try { decode(text) } catch (_: Exception) { fallback() }

    private fun InputStream.boundedText(): String = use { stream ->
        val buffer = ByteArray(8_192)
        val output = java.io.ByteArrayOutputStream()
        while (true) {
            val read = stream.read(buffer)
            if (read < 0) break
            if (output.size() + read > 1024 * 1024) throw IllegalStateException("Provider response exceeds 1 MB limit")
            output.write(buffer, 0, read)
        }
        output.toString("UTF-8")
    }
}

class ProviderHttpException(val status: Int, name: String, private val body: String,
                             val retryAfterSeconds: Long? = null) :
        IllegalStateException("$name HTTP $status") {
    fun from(): Nothing = throw this
    fun <T> from(decode: (String) -> T): T = ProviderProtocolApi.parseError(body, status, decode)
    fun <T> fromOrElse(decode: (String) -> T, fallback: () -> T): T =
            ProviderProtocolApi.parseErrorOr(body, status, decode, fallback)
}
