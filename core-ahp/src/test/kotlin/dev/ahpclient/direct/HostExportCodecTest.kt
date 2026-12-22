package dev.ahpclient.direct

import dev.ahpclient.auth.Secret
import dev.ahpclient.platform.parseInstant
import dev.ahpclient.tunnel.DemoAhpHost
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class HostExportCodecTest {
    private val at = parseInstant("2026-12-21T10:15:30Z")
    private val fleet = ExportedHost("pve2 fleet", "ws://100.68.246.116:9191", Secret("s3cret \"quoted\" ü"))
    private val open = ExportedHost("Server", "wss://agents.example.com", null)

    private fun entries(text: String) = assertIs<HostExportRead.Entries>(HostExportCodec.decode(text)).entries
    private fun file(hosts: String) = """{"format":"hostline-hosts","version":1,"hosts":$hosts}"""
    private fun refused(text: String) = assertIs<HostExportRead.Refused>(HostExportCodec.decode(text)).reason

    @Test
    fun `hosts survive a round trip, with and without a token`() {
        val text = HostExportCodec.encode(listOf(fleet, open), at)
        assertEquals(listOf(fleet, open).map { HostExportEntry.Valid(it) }, entries(text))
        assertEquals(emptyList(), entries(HostExportCodec.encode(emptyList(), at)))
    }

    @Test
    fun `the file has the documented shape, one line for each field`() {
        val text = HostExportCodec.encode(listOf(fleet, open), at)
        val root = Json.parseToJsonElement(text).jsonObject
        assertEquals(listOf("format", "version", "exportedAt", "hosts"), root.keys.toList())
        assertEquals("hostline-hosts", root["format"]!!.jsonPrimitive.content)
        assertEquals("1", root["version"].toString())
        assertEquals("2026-12-21T10:15:30Z", root["exportedAt"]!!.jsonPrimitive.content)
        assertEquals(listOf(setOf("name", "url", "token"), setOf("name", "url")), root["hosts"]!!.jsonArray.map { it.jsonObject.keys.toSet() })
        assertTrue(text.lines().any { it.trim() == "\"name\": \"pve2 fleet\"," }, text)
    }

    @Test
    fun `a file of another format, or none, is refused whole`() {
        listOf("""{"version":1,"hosts":[]}""", """{"format":"other","version":1,"hosts":[]}""", "[]", "5").forEach {
            assertTrue(refused(it).contains("not a Hostline hosts file"), it)
        }
        assertTrue(refused("""{"format":"hostline-hosts","version":1}""").contains("no list of hosts"))
        listOf("", "not json", """{"format":"hostline-hosts",""").forEach { assertTrue(refused(it).contains("not valid JSON"), it) }
    }

    @Test
    fun `a version this app does not know is refused whole`() {
        listOf("2", "0", "\"1\"", "null", "1.5", "{}").forEach {
            assertTrue(refused("""{"format":"hostline-hosts","version":$it,"hosts":[{"url":"wss://a.example.com"}]}""").contains("version"), it)
        }
        assertTrue(refused("""{"format":"hostline-hosts","hosts":[]}""").contains("version"))
    }

    @Test
    fun `a bad entry is reported with its reason and the good ones are kept, in order`() {
        val read = entries(
            file("""[{"name":"Public","url":"ws://8.8.8.8:9187"},{"name":"Good","url":"192.168.1.20"},{"name":"No address"},5,{"name":"Number","url":"wss://a.example.com","token":123}]"""),
        )
        assertEquals(HostExportEntry.Valid(ExportedHost("Good", "ws://192.168.1.20:9191", null)), read[1])
        val invalid = read.filterIsInstance<HostExportEntry.Invalid>()
        assertEquals(listOf("“Public”", "“No address”", "Entry 4", "“Number”"), invalid.map { it.label })
        assertTrue(invalid[0].reason.contains("wss://"))
        assertTrue(invalid[1].reason.contains("no address"))
        assertTrue(invalid[3].reason.contains("quotes"))
    }

    @Test
    fun `an entry with no token, an empty one or null takes none`() {
        val read = entries(file("""[{"url":"wss://a.example.com"},{"url":"wss://b.example.com","token":""},{"url":"wss://c.example.com","token":null},{"url":"wss://d.example.com","token":" t "}]"""))
        val hosts = read.map { assertIs<HostExportEntry.Valid>(it).host }
        hosts.take(3).forEach { assertNull(it.token) }
        assertEquals("t", hosts[3].token?.reveal())
        assertEquals("a.example.com", hosts[0].name, "a host with no name is called by its address")
    }

    @Test
    fun `nothing said about a file repeats a token`() {
        val inAddress = entries(file("""[{"url":"ws://10.0.0.1:9187/?tkn=hunter2"}]""")).single()
        assertFalse(inAddress.toString().contains("hunter2"))
        assertFalse(refused("""{"format":"hostline-hosts","token":hunter2""").contains("hunter2"))
        assertFalse(HostExportEntry.Valid(ExportedHost("a", "wss://a.example.com", Secret("hunter2"))).toString().contains("hunter2"))
    }

    @Test
    fun `a byte order mark from an editor is not a fault`() {
        assertEquals(1, entries("\uFEFF" + file("""[{"url":"wss://a.example.com"}]""")).size)
    }

    @Test
    fun `only the demo host is not exportable`() {
        assertFalse(HostExportCodec.isExportable(DirectHost("direct:x", "renamed", DemoAhpHost.URL)))
        assertTrue(HostExportCodec.isExportable(DirectHost("direct:y", DemoAhpHost.NAME, "ws://localhost:9187")))
    }
}
