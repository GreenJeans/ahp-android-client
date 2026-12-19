package dev.ahpclient.state

import dev.ahpclient.ahp.AhpException
import dev.ahpclient.app.HostRef
import dev.ahpclient.direct.DirectHost
import dev.ahpclient.tunnel.SocketClosedException
import dev.ahpclient.tunnel.TunnelInfo
import dev.ahpclient.tunnel.UpgradeRejectedException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ConnectionTroubleTest {
    private val address = "ws://192.168.1.20:9191"

    // What OkHttp throws for a port nothing listens on: a vague failure wrapping the refusal.
    private val refused = ConnectException("Failed to connect to /192.168.1.20:9191").apply { initCause(ConnectException("Connection refused")) }

    @Test
    fun `nothing more is said during the first attempts`() {
        assertNull(ConnectionTrouble.of(ConnState.Reconnecting(1, refused), address))
        assertNull(ConnectionTrouble.of(ConnState.Reconnecting(2, refused), address))
    }

    @Test
    fun `from the third failed attempt the address and the last error are said`() {
        val line = ConnectionTrouble.of(ConnState.Reconnecting(ConnectionTrouble.AFTER_ATTEMPTS, refused), address)
        assertEquals("Can't reach ws://192.168.1.20:9191. Last error: connection refused: nothing is accepting connections at that address and port.", line)
        assertEquals(line, ConnectionTrouble.of(ConnState.Reconnecting(9, refused), address))
    }

    @Test
    fun `other states say nothing more`() {
        listOf(ConnState.Online, ConnState.Connecting, ConnState.Stopped, ConnState.WaitingForNetwork, ConnState.Failed(refused), null)
            .forEach { assertNull(ConnectionTrouble.of(it, address), "$it") }
    }

    @Test
    fun `the error is put in plain words by its kind`() {
        assertTrue(ConnectionTrouble.plain(UnknownHostException("laptop.local")).contains("host name couldn't be found"))
        assertTrue(ConnectionTrouble.plain(SocketTimeoutException("connect timed out")).startsWith("timed out"))
        assertTrue(ConnectionTrouble.plain(NoRouteToHostException("No route to host")).contains("no route"))
        assertTrue(ConnectionTrouble.plain(SSLHandshakeException("PKIX path building failed")).contains("certificate or TLS"))
        assertEquals("the host refused the connection (HTTP 502).", ConnectionTrouble.plain(UpgradeRejectedException(502)))
        assertEquals("the connection was closed (code 1006).", ConnectionTrouble.plain(SocketClosedException(1006, "")))
        assertTrue(ConnectionTrouble.plain(AhpException.Timeout("initialize")).contains("didn't answer in time"))
        assertEquals("none was reported.", ConnectionTrouble.plain(null))
    }

    @Test
    fun `an unknown error is named by its kind, never by its raw message`() {
        val odd = IllegalStateException("secret-looking text tkn=abc")
        val words = ConnectionTrouble.plain(odd)
        assertEquals("couldn't connect (IllegalStateException).", words)
        assertFalse(words.contains("tkn"))
    }

    @Test
    fun `a direct host is named by the address it is connected to, with its port`() {
        assertEquals("ws://192.168.1.20:9191", ConnectionTrouble.addressOf(HostRef.Direct(DirectHost("direct:1", "Laptop", "ws://192.168.1.20"))))
        assertEquals("ws://192.168.1.20:9187", ConnectionTrouble.addressOf(HostRef.Direct(DirectHost("direct:1", "Laptop", "ws://192.168.1.20:9187"))))
        assertEquals("the tunnel “dev-box”", ConnectionTrouble.addressOf(HostRef.Tunnel(TunnelInfo("t1", "usw2", "dev-box", 5, 1, emptyList()))))
    }
}
