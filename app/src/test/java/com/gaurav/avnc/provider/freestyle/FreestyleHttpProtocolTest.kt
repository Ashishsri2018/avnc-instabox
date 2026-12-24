/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.gaurav.avnc.provider.freestyle

import com.gaurav.avnc.provider.ProviderSecrets
import com.gaurav.avnc.provider.ProviderRegistry
import com.gaurav.avnc.provider.ProviderSettings
import com.sun.net.httpserver.HttpExchange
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

/** Verifies the documented Freestyle role-for-role protocol without contacting an account. */
class FreestyleHttpProtocolTest {
    private lateinit var server: HttpServer
    private val requests = mutableListOf<Request>()

    data class Request(val method: String, val path: String, val body: String, val bearer: String?)

    @Before
    fun start() {
        server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/") { exchange: HttpExchange ->
            val path = exchange.requestURI.path
            val body = exchange.requestBody.readBytes().decodeToString()
            requests += Request(exchange.requestMethod, path, body,
                    exchange.requestHeaders.getFirst("Authorization"))
            assertNull(exchange.requestHeaders.getFirst("X-API-Key"))
            assertEquals("Bearer unit-test-key", exchange.requestHeaders.getFirst("Authorization"))
            val response = when {
                exchange.requestMethod == "GET" && path == "/v5/vms/dev-slug" ->
                    """{"id":"vm-identified-by-server","state":"stopped"}"""
                exchange.requestMethod == "POST" && path == "/v5/vms/vm-identified-by-server/start" ->
                    """{"id":"vm-identified-by-server","state":"running"}"""
                exchange.requestMethod == "GET" && path == "/v5/vms/vm-identified-by-server" ->
                    """{"id":"vm-identified-by-server","state":"running"}"""
                exchange.requestMethod == "POST" && path == "/v5/identities" ->
                    """{"id":"temporary-identity"}"""
                exchange.requestMethod == "POST" && path == "/v5/identities/temporary-identity/permissions/vm" -> {
                    assertEquals("""{"vmId":"vm-identified-by-server"}""", body)
                    "{}"
                }
                exchange.requestMethod == "POST" && path == "/v5/identities/temporary-identity/tokens" -> {
                    assertEquals("""{"expiresAt":"2023-11-14T22:28:20Z"}""", body)
                    """{"token":"synthetic-v5-token"}"""
                }
                exchange.requestMethod == "DELETE" && path == "/v5/identities/temporary-identity" -> "{}"
                else -> throw AssertionError("Unexpected Freestyle request: ${exchange.requestMethod} $path")
            }
            exchange.responseHeaders.add("Content-Type", "application/json")
            val bytes = response.toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
    }

    @After
    fun stop() = server.stop(0)

    @Test
    fun completeSlugIdentityGrantTokenAndCleanupFlow() = runBlocking {
        val endpoint = URI.create("http://127.0.0.1:${server.address.port}")
        val provider = FreestyleProvider({ HttpFreestyleApi(endpoint) }, clock = { 1_700_000_000_000L })
        val settings = ProviderRegistry.defaults(ProviderRegistry.FREESTYLE)
                .copy(apiBaseUrl = endpoint.toString(), machineId = "dev-slug")
        val prepared = provider.prepare(settings, ProviderSecrets(apiKey = "unit-test-key"))

        assertEquals("vm-identified-by-server+root:synthetic-v5-token", prepared.username)
        assertEquals(1_700_000_900_000L, prepared.expiryMs)
        assertEquals("beta-ssh.freestyle.sh", prepared.sshHost)
        assertEquals(5901, prepared.vncPort)
        assertTrue(prepared.canRefreshToken)
        assertTrue(requests.all { it.bearer == "Bearer unit-test-key" })
        assertFalse(requests.any { it.path.contains("/desktop") })
        assertFalse(prepared.toString().contains("synthetic-v5-token"))
        prepared.lease!!.revoke()
        assertEquals("DELETE", requests.last().method)
        assertEquals("/v5/identities/temporary-identity", requests.last().path)
    }
}
