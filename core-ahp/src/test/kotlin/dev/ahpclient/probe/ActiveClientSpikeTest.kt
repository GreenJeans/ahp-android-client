package dev.ahpclient.probe

import com.microsoft.agenthostprotocol.Ahp
import com.microsoft.agenthostprotocol.generated.StateAction
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class ActiveClientSpikeTest {
    private fun wire(action: StateAction): JsonObject = Ahp.json.encodeToJsonElement(StateAction.serializer(), action).jsonObject

    @Test
    fun `activeClientSet carries this client's id and exactly one tool with a schema`() {
        val action = wire(activeClientSetAction("client-1"))
        assertEquals("session/activeClientSet", action.getValue("type").jsonPrimitive.content)
        val client = action.getValue("activeClient").jsonObject
        assertEquals("client-1", client.getValue("clientId").jsonPrimitive.content)
        val tools = client.getValue("tools").jsonArray
        assertEquals(1, tools.size)
        val tool = tools.single().jsonObject
        assertEquals(SPIKE_TOOL, tool.getValue("name").jsonPrimitive.content)
        assertNotNull(tool["inputSchema"])
    }

    @Test
    fun `the tool a client claims at createSession is the same one activeClientSet carries`() {
        val claimed = activeClientOf("client-1")
        assertEquals("client-1", claimed.clientId)
        assertEquals(listOf(SPIKE_TOOL), claimed.tools.map { it.name })
        val viaAction = wire(activeClientSetAction("client-1")).getValue("activeClient").jsonObject
        assertEquals(Ahp.json.encodeToJsonElement(com.microsoft.agenthostprotocol.generated.SessionActiveClient.serializer(), claimed), viaAction)
    }

    @Test
    fun `activeClientRemoved names the client`() {
        val action = wire(activeClientRemovedAction("client-1"))
        assertEquals("session/activeClientRemoved", action.getValue("type").jsonPrimitive.content)
        assertEquals("client-1", action.getValue("clientId").jsonPrimitive.content)
    }

    @Test
    fun `the turn is a user message with the prompt text`() {
        val action = wire(startTurnAction("t1", "hello", "2026-11-08T16:00:00Z"))
        assertEquals("chat/turnStarted", action.getValue("type").jsonPrimitive.content)
        assertEquals("t1", action.getValue("turnId").jsonPrimitive.content)
        val message = action.getValue("message").jsonObject
        assertEquals("hello", message.getValue("text").jsonPrimitive.content)
        assertEquals("user", message.getValue("origin").jsonObject.getValue("kind").jsonPrimitive.content)
    }

    @Test
    fun `a named model rides in the message and none is added when not named`() {
        val named = wire(startTurnAction("t1", "hello", "2026-11-08T16:00:00Z", "claude-sonnet-5.5")).getValue("message").jsonObject
        assertEquals("claude-sonnet-5.5", named.getValue("model").jsonObject.getValue("id").jsonPrimitive.content)
        val unnamed = wire(startTurnAction("t1", "hello", "2026-11-08T16:00:00Z")).getValue("message").jsonObject
        assertEquals(null, unnamed["model"])
    }

    @Test
    fun `the tool result is a success with one text block`() {
        val action = wire(toolCallCompleteAction("t1", "call-1", "echo:x"))
        assertEquals("chat/toolCallComplete", action.getValue("type").jsonPrimitive.content)
        assertEquals("call-1", action.getValue("toolCallId").jsonPrimitive.content)
        val result = action.getValue("result").jsonObject
        assertEquals(true, result.getValue("success").jsonPrimitive.content.toBoolean())
        val content = result.getValue("content") as JsonArray
        assertEquals("echo:x", content.single().jsonObject.getValue("text").jsonPrimitive.content)
    }

    @Test
    fun `both means echo then hang`() {
        assertEquals(listOf(SpikeVariant.ECHO, SpikeVariant.HANG), parseSpikeVariants("both"))
        assertEquals(listOf(SpikeVariant.HANG), parseSpikeVariants("HANG"))
        kotlin.test.assertFailsWith<IllegalArgumentException> { parseSpikeVariants("all") }
    }

    @Test
    fun `a folder in a git repository is recognised and one outside is not`() {
        val root = java.nio.file.Files.createTempDirectory("spike-git-test")
        try {
            val inside = java.nio.file.Files.createDirectories(root.resolve("repo/sub"))
            java.nio.file.Files.createDirectories(root.resolve("repo/.git"))
            val outside = java.nio.file.Files.createDirectories(root.resolve("plain"))
            kotlin.test.assertTrue(ActiveClientSpike.insideGitRepository(inside))
            kotlin.test.assertFalse(ActiveClientSpike.insideGitRepository(outside))
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun `a Windows folder is written the way VS Code writes a working directory`() {
        assertEquals("file:///c%3A/Users/me/x", hostFileUri(Paths.get("C:\\Users\\me\\x")))
        assertEquals("file:///c%3A/Users/me/my%20dir", hostFileUri(Paths.get("C:\\Users\\me\\my dir")))
    }
}
