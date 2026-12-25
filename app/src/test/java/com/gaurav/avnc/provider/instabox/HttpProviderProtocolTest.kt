/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.gaurav.avnc.provider.instabox

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.util.UUID
import kotlin.test.assertFailsWith

/** Loopback-only HTTP tests; neither provider accounts nor real credentials are used. */
class HttpProviderProtocolTest {
    private lateinit var server: HttpServer
    private lateinit var api: HttpProviderApi
    private val requests = mutableListOf<Request>()
    private val mutationKeys = List(2) { UUID.randomUUID().toString() }
    private var issuedKeyCount = 0
    private var errorStatus: Int? = null
    private var errorBody = ""
    private var errorRetryAfter: String? = null

    data class Request(val method: String, val path: String, val body: String, val headers: Map<String, String>) {
        fun header(name: String) = headers.entries.singleOrNull { it.key.equals(name, true) }?.value
    }

    @Before fun start() {
        server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/") { exchange ->
            val body = exchange.requestBody.readBytes().decodeToString()
            requests += Request(exchange.requestMethod, exchange.requestURI.toString(), body,
                    exchange.requestHeaders.mapValues { it.value.joinToString(",") })
            errorStatus?.let { status ->
                val bytes = errorBody.encodeToByteArray()
                exchange.responseHeaders.add("Content-Type", "text/html")
                errorRetryAfter?.let { exchange.responseHeaders.add("Retry-After", it) }
                exchange.sendResponseHeaders(status, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
                return@createContext
            }
            val response = when {
                exchange.requestURI.path.endsWith("/ssh-tokens") -> """{"id":"token-id","name":"native","machineId":"machine&grant","host":"gateway.invalid","port":22,"token":"synthetic-token-only-for-unit-test","expiresAt":"2030-01-01T00:00:00Z"}"""
                exchange.requestURI.path.contains("/operations/") -> """{"id":"op/id","machineId":"machine&grant","type":"resume","state":"succeeded"}"""
                exchange.requestURI.path.endsWith("/desktop") -> """{"installed":true,"running":true}"""
                exchange.requestURI.path.endsWith("/resume") -> """{"id":"op-1","machineId":"machine&grant","type":"resume","state":"queued"}"""
                else -> """{"id":"machine&grant","name":"Test VM","state":"running"}"""
            }
            val bytes = response.encodeToByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        requests.clear()
        issuedKeyCount = 0
        api = HttpProviderApi(URI.create("http://127.0.0.1:${server.address.port}"), idempotencyKey = {
                    val next = mutationKeys[issuedKeyCount]
                    issuedKeyCount++
                    next
                })
    }

    @After fun stop() = server.stop(0)

    @Test fun xapiKeyAndOperationWaitMatchDocumentedRequests() = runBlocking {
        val apiKey = "synthetic-unit-test-api-key"
        api.getMachine(apiKey, "machine&grant")
        api.resumeMachine(apiKey, "machine&grant")
        api.awaitOperation(apiKey, "op/id")
        api.desktop(apiKey, "machine&grant", "install")
        val token = api.createOrdinaryToken(apiKey, "machine&grant", 86_400)
        api.desktop(apiKey, "machine&grant", "status")

        assertEquals("/v1/machines/machine%26grant", requests[0].path)
        assertEquals("/v1/operations/op%2Fid?wait=25s", requests[2].path)
        requests.forEach { it ->
            assertEquals(apiKey, it.header("X-API-Key"))
            assertNull(it.header("Authorization"))
            assertFalse(it.body.contains(apiKey))
        }
        assertNull(requests[0].header("Idempotency-Key"))
        assertNull(requests[2].header("Idempotency-Key"))
        assertNull(requests[5].header("Idempotency-Key"))
        val mutations = requests.filter { it.method == "POST" &&
                !it.path.endsWith("/ssh-tokens") && it.body != """{"action":"status"}""" }
        assertEquals(2, issuedKeyCount)
        assertEquals(listOf(mutationKeys[0], mutationKeys[1]), mutations.map { it.header("Idempotency-Key") })
        // Instabox documents that creating an SSH token takes no Idempotency-Key.
        assertNull(requests.single { it.path.endsWith("/ssh-tokens") }.header("Idempotency-Key"))
        assertEquals("", token.hostKeyFingerprint)
        assertFalse(token.toString().contains(token.token))
    }

    @Test fun malformedErrorBodyKeepsHttpStatusRetryAfterAndTransientClassification() = runBlocking {
        errorStatus = 502
        errorBody = "<html>bad gateway</html>"
        errorRetryAfter = "9"
        val error = assertFailsWith<InstaboxException> { api.getMachine("test", "machine-1") }
        assertEquals(502, error.status)
        assertEquals(9L, error.error.retryAfterSeconds)
        assertTrue(error.error.retryable)
        assertFalse(error.error.message.contains("<html>"))
    }

    @Test fun ordinaryTokenRequestHasRequestedTtlWithoutBackgroundFlag() = runBlocking {
        api.createOrdinaryToken("test", "machine&grant", 86_400)
        val request = requests.single()
        assertTrue(request.body.contains("\"ttlSeconds\":86400"))
        assertFalse(request.body.contains("background"))
        assertFalse(request.body.contains("noExpiry"))
        assertNull(request.header("Idempotency-Key"))
    }
}
