/* SPDX-License-Identifier: GPL-3.0-or-later */
package com.gaurav.avnc.provider

import android.content.Context
import android.os.Build
import android.util.Base64
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.gaurav.avnc.SshTunnelScenario
import com.gaurav.avnc.model.ServerProfile
import com.trilead.ssh2.Connection
import com.trilead.ssh2.LocalPortForwarder
import com.trilead.ssh2.crypto.cipher.BlockCipherFactory
import org.apache.sshd.server.auth.AbstractUserAuthFactory
import org.apache.sshd.common.util.buffer.Buffer
import org.apache.sshd.server.auth.UserAuth
import org.apache.sshd.server.session.ServerSession
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Entirely in-Android, local-only proof of the library used by [SshClient]. Token auth is passed
 * to sshlib's none-auth method, not to a password field or an SSH executable. The same connection
 * then carries the complete RFB handshake for a Freestyle-shaped, colon-containing login.
 */
@RunWith(AndroidJUnit4::class)
class NativeTokenTunnelTest {
    private val scenario = SshTunnelScenario()
    private val sshServer = scenario.sshServer
    private val vncSession = scenario.vncSession
    private val profile get() = scenario.profile
    private val logins = CopyOnWriteArrayList<String>()
    private var acceptedToken = ""
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private var connection: Connection? = null
    private var forwarder: LocalPortForwarder? = null
    private lateinit var knownHostsFile: File

    @Before
    fun startFixtureServers() {
        sshServer.userAuthFactories = listOf(object : AbstractUserAuthFactory("none") {
            override fun createUserAuth(session: ServerSession): UserAuth = object : UserAuth {
                private var login = ""

                override fun getName() = "none"
                override fun getUsername() = login
                override fun getSession() = session
                override fun getServerSession() = session

                override fun auth(session: ServerSession, username: String, service: String, buffer: Buffer): Boolean {
                    login = username
                    logins += username
                    return username == acceptedToken && service == "ssh-connection"
                }

                override fun next(buffer: Buffer) = false
                override fun destroy() = Unit
            }
        })
        sshServer.start()
        vncSession.startServer()
        knownHostsFile = File.createTempFile("known-hosts", ".fixture", context.cacheDir)
        knownHostsFile.writeBytes(byteArrayOf())
    }

    @Test
    fun tokenForwardedSocketCompletesRealRfbHandshake() {
        acceptedToken = "resolved-vm-id+root:synthetic-token"
        scenario.setupAuthWithToken(acceptedToken)
        openTunnel()
        try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(profile.host, profile.port), 10_000)
                socket.soTimeout = 10_000
                val input = DataInputStream(socket.getInputStream())
                val output = DataOutputStream(socket.getOutputStream())
                val version = ByteArray(12)
                input.readFully(version)
                assertEquals("RFB 003.008\n", String(version, Charsets.US_ASCII))
                output.write(version)
                assertEquals(1, input.readUnsignedByte())
                assertEquals(1, input.readUnsignedByte()) // no-auth security type
                output.writeByte(1)
                assertEquals(0, input.readInt())
                output.writeByte(1) // shared desktop
                assertEquals(10, input.readUnsignedShort())
                assertEquals(10, input.readUnsignedShort())
                input.skipBytes(16)
                assertEquals("Friends", ByteArray(input.readInt()).also { input.readFully(it) }.decodeToString())
            }
            assertEquals(listOf(acceptedToken), logins)
            assertEquals("", profile.sshUsername)
            assertEquals(ServerProfile.SSH_AUTH_TOKEN, profile.sshAuthType)
        } finally {
            forwarder?.close()
            forwarder = null
        }
    }

    @Test
    fun rejectedTokenIsAuthenticationFailureNotTransportFailure() {
        acceptedToken = "vm-real-id+root:synthetic-token"
        scenario.setupAuthWithToken("vm-real-id+root:expired-token")
        val error = assertThrows(IOException::class.java) { openTunnel() }
        assertEquals("Token authentication was rejected by the SSH gateway", error.message)
        assertEquals(listOf("vm-real-id+root:expired-token"), logins)
    }

    @Test
    fun fingerprintMismatchIsRejectedBeforeTokenAuthentication() {
        acceptedToken = "synthetic-token"
        scenario.setupAuthWithToken(acceptedToken)
        profile.sshHostKeyFingerprint = "SHA256:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
        assertThrows(IOException::class.java) { openTunnel() }
        assertTrue(logins.isEmpty())
    }

    @After
    fun releaseLocalFixture() {
        forwarder?.close()
        connection?.close()
        knownHostsFile.delete()
        vncSession.stop()
        sshServer.stop()
    }

    private fun openTunnel() {
        val acceptedKeys = mutableListOf<String>()
        val ssh = Connection(profile.sshHost, profile.sshPort)
        if (Build.VERSION.SDK_INT < 28) {
            val ciphers = BlockCipherFactory.getDefaultCipherList()
                    .filter { !it.contains("chacha20") }
                    .toTypedArray()
            ssh.setClient2ServerCiphers(ciphers)
            ssh.setServer2ClientCiphers(ciphers)
        }
        val connection = try {
            ssh.connect({ hostname, _, keyAlgorithm, serverKey ->
                val encodedKey = Base64.encodeToString(serverKey, Base64.NO_WRAP)
                val fingerprint = "SHA256:" + Base64.encodeToString(
                        MessageDigest.getInstance("SHA-256").digest(serverKey), Base64.NO_WRAP or Base64.NO_PADDING)
                // This fixture is local-only, so no private key or remote known-hosts file is needed.
                acceptedKeys += "$hostname $keyAlgorithm $encodedKey"
                val configured = profile.sshHostKeyFingerprint
                if (configured.isNotBlank()) configured == fingerprint else false
            })
            // Token is the entire SSH username, including Freestyle's literal '+' and ':' separators.
            if (!ssh.authenticateWithNone(profile.sshRuntimeToken))
                throw IOException("Token authentication was rejected by the SSH gateway")
            ssh
        } catch (error: Throwable) {
            ssh.close()
            if (acceptedKeys.isNotEmpty() && profile.sshHostKeyFingerprint.isBlank()) {
                knownHostsFile.bufferedWriter().use { writer ->
                    acceptedKeys.forEach { writer.appendLine(it) }
                }
            }
            throw error
        }
        this.connection = connection
        val listener = ServerSocket(0).use { it.localPort }
        forwarder = connection.createLocalPortForwarder(listener, profile.host, profile.port)
        profile.host = "127.0.0.1"
        profile.port = listener
        assertTrue(profile.port in 1..65535)
    }
}
