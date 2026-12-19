package dev.ahpclient.state

import com.microsoft.agenthostprotocol.Ahp
import com.microsoft.agenthostprotocol.generated.ListSessionsResult
import dev.ahpclient.app.HostRef
import dev.ahpclient.direct.DirectHost
import dev.ahpclient.tunnel.TunnelInfo
import kotlin.test.Test
import kotlin.test.assertEquals

/** The label a session row gives its host: the name the app already knows the host by, or its address when it has none. */
class HostLabelTest {
    private fun tunnel(name: String, id: String = "tunnel-abc123") = HostRef.Tunnel(TunnelInfo(id, "usw2", name, 6, 1, emptyList()))
    private fun direct(name: String, url: String = "ws://192.168.1.20:9191") = HostRef.Direct(DirectHost("direct:11111111-aaaa", name, url))

    @Test
    fun `a named tunnel host is labelled with its tunnel name`() {
        assertEquals("rig", HostLabel.of(tunnel("rig")))
    }

    @Test
    fun `a named direct host is labelled with the name it was saved under`() {
        assertEquals("Mac", HostLabel.of(direct("Mac")))
    }

    @Test
    fun `an unnamed direct host is labelled with its address`() {
        assertEquals("192.168.1.20", HostLabel.of(direct("")))
        assertEquals("192.168.1.20", HostLabel.of(direct("   ")))
        assertEquals("box.tail1234.ts.net", HostLabel.of(direct("", url = "wss://box.tail1234.ts.net")))
    }

    @Test
    fun `an unnamed tunnel host is labelled with its tunnel id, as the hosts list names it`() {
        assertEquals("tunnel-abc123", HostLabel.of(tunnel("")))
    }

    @Test
    fun `a name is trimmed`() {
        assertEquals("Foil's host", HostLabel.of(direct("  Foil's host ")))
    }

    @Test
    fun `a session entry made from a host carries the host's label`() {
        val session = Ahp.json.decodeFromString(ListSessionsResult.serializer(), fixture("live/list-sessions.json")).items.first()
        assertEquals("rig", HostSessionEntry(host = tunnel("rig"), summary = session).hostName)
        assertEquals("192.168.1.20", HostSessionEntry(host = direct(""), summary = session).hostName)
        assertEquals("Mac", HostSessionEntry(host = direct("Mac"), summary = session).hostName)
    }
}
