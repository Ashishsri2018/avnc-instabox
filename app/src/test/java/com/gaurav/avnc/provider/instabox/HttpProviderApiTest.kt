/*
 * Copyright (c) 2026  AVNC for Instabox contributors.
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaurav.avnc.provider.instabox

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import kotlin.test.assertFailsWith

class HttpProviderApiTest {
    private lateinit var server: HttpServer
    private lateinit var api: HttpProviderApi
    private val requests = mutableListOf<Request>()
    private var responses = ArrayDeque<Response>()

    data class Request(val method: String, val path: String, val body: String, val headers: Map<String, String>)
    data class Response(val status: Int, val json: String, val headers: Map<String, String> = emptyMap())

    @Before
    fun startServer() {
        server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/") { exchange -> handle(exchange) }
        server.start()
        api = HttpProviderApi(URI.create("http://127.0.0.1:${server.address.port}"), idempotencyKey = { "test-request-id" })
        requests.clear()
        responses = ArrayDeque()
        responses += Response(200, """{"id":"machine","name":"Machine","state":"running"}""")
    }

    @After
    fun stopServer() = server.stop(0)

    @Test
    fun listsEveryMachinePageWithoutTrustingNamesAsIdentity() = runBlocking {
        responses.clear()
        responses += Response(200, """{"machines":[{"id":"box one/id","name":"Duplicate","state":"running","futureField":true}],"nextCursor":"opaque cursor"}""")
        responses += Response(200, """{"machines":[{"id":"box-two","name":"Duplicate","state":"stopped"}],"nextCursor":null}""")

        val machines = api.listMachines("synthetic-api-key")

        assertEquals(listOf("box one/id", "box-two"), machines.map { it.id })
        assertEquals("/v1/machines", requests[0].path)
        assertEquals("/v1/machines?cursor=opaque%20cursor", requests[1].path)
    }

    @Test
    fun urlEncodesMachineIdInEveryEndpoint() = runBlocking {
        api.getMachine("test-key", "box/id ?#")
        assertEquals("/v1/machines/box%2Fid%20%3F%23", requests.single().path)
    }

    @Test
    fun desktopInstallationAndStartFollowProviderContract() = runBlocking {
        responses.clear()
        responses += Response(200, """{"installed":false,"installing":false,"running":false,"failed":false,"agentPausable":true,"hint":"send install next"}""")
        responses += Response(200, """{"installed":true,"installing":false,"running":true,"failed":false,"agentPausable":true,"ignored":"future"}""")

        api.desktop("test-key", "machine", "install")
        api.desktop("test-key", "machine", "start", 1280, 800)

        assertEquals("{\"action\":\"install\"}", requests[0].body)
        assertTrue(requests[1].body.contains("\"width\":1280"))
        assertTrue(requests[1].body.contains("\"height\":800"))
    }

    @Test
    fun issuesOnlyOrdinaryExpiringTokenAndNeverStoresRawCommand() = runBlocking {
        responses.clear()
        responses += Response(201, """
            {"id":"cn_test","name":"Test","machineId":"machine","host":"gateway.test","port":22,
             "token":"ibssh_synthetic_token","hostKeyFingerprint":"SHA256:synthetic","command":"ssh -p 22 ibssh_synthetic_token@gateway.test",
             "expiresAt":"2030-01-01T00:00:00Z"}
        """)

        val token = api.createOrdinaryToken("test-key", "machine", 86_400)

        assertEquals("cn_test", token.id)
        assertEquals("ibssh_synthetic_token", token.token)
        assertFalse(requests.single().body.contains("background"))
        assertFalse(requests.single().body.contains("noExpiry"))
        assertTrue(requests.single().body.contains("86400"))
        assertFalse(token.toString().contains(token.token))
    }

    @Test
    fun parsesDocumentedErrorBodyAndRetryAfterHeader() = runBlocking {
        responses.clear()
        responses += Response(429, """{"error":{"code":"rate_limited","message":"Too many requests","requestId":"r1","retryable":true,"operationId":null}}""", mapOf("Retry-After" to "12"))

        val error = assertFailsWith<InstaboxException> { api.getMachine("secret-key-not-logged", "box") }

        assertEquals("rate_limited", error.error.code)
        assertEquals("r1", error.error.requestId)
        assertEquals(12L, error.error.retryAfterSeconds)
        assertEquals(429, error.status)
        assertFalse(error.message!!.contains("secret-key-not-logged"))
    }

    @Test
    fun rejectsNonHttpsRemoteApiEndpoints() {
        assertFailsWith<IllegalArgumentException> { HttpProviderApi(URI.create("http://api.instabox.sh")) }
    }

    private fun handle(exchange: HttpExchange) {
        val body = exchange.requestBody.readBytes().decodeToString()
        requests += Request(exchange.requestMethod, exchange.requestURI.toString(), body,
                exchange.requestHeaders.mapValues { it.value.joinToString(",") })
        val response = responses.removeFirstOrNull() ?: Response(500, """{"error":{"code":"unexpected_test_request","message":"Unexpected test request","retryable":false,"operationId":null}}""")
        response.headers.forEach { (name, value) -> exchange.responseHeaders.add(name, value) }
        exchange.responseHeaders.add("Content-Type", "application/json")
        val bytes = response.json.encodeToByteArray()
        exchange.sendResponseHeaders(response.status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }
}
