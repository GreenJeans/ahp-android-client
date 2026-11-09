package dev.ahpclient.clienttools

import com.microsoft.agenthostprotocol.Ahp
import com.microsoft.agenthostprotocol.generated.ChatState
import com.microsoft.agenthostprotocol.generated.StateAction
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Keeping the phone's tools on offer to a session across reconnects (nexus docs/proposals/2026-11-08-hostline-nexus-integration-spec.md, 5.2). */
class ToolProvisionTest {
    private val me = "11111111-1111-1111-1111-111111111111"
    private val host = ClientToolHost(me, "Hostline", listOf(ClientTool("phone_echo", "t", "d", stringArguments("text"), true) { ClientToolResult.Success("ok") }))

    private fun type(a: StateAction): String = wire(a).getValue("type").jsonPrimitive.content

    private fun wire(a: StateAction): JsonObject = Ahp.json.encodeToJsonElement(StateAction.serializer(), a).jsonObject

    private fun chat(call: String): ChatState = Ahp.json.decodeFromString(
        ChatState.serializer(),
        """{"resource":"ahp-chat:/c","title":"","status":8,"modifiedAt":"2026-11-08T17:00:00.000Z","turns":[],
          "activeTurn":{"id":"turn-1","startedAt":"2026-11-08T17:00:00.000Z","message":{"text":"hi","origin":{"kind":"user"}},
          "responseParts":[{"kind":"toolCall","toolCall":$call}]}}""",
    )

    private val pending =
        """{"status":"pending-confirmation","toolCallId":"a","toolName":"phone_echo","displayName":"x","invocationMessage":"x","contributor":{"kind":"client","clientId":"$me"}}"""

    // --- offering -----------------------------------------------------------------------------------------------

    @Test
    fun `the tools are offered each time the connection comes up, and not while it is down or when nothing changed`() = runTest {
        val sent = mutableListOf<StateAction>()
        val online = MutableStateFlow(false)
        val job = launch { ToolProvision(host, { sent += it }).offer(online) }
        runCurrent()
        assertEquals(emptyList(), sent.map(::type), "nothing while the connection is down")

        online.value = true
        runCurrent()
        assertEquals(listOf("session/activeClientSet"), sent.map(::type))
        assertEquals(me, wire(sent.single()).getValue("activeClient").jsonObject.getValue("clientId").jsonPrimitive.content)

        online.value = false
        runCurrent()
        online.value = true
        runCurrent()
        assertEquals(listOf("session/activeClientSet", "session/activeClientSet"), sent.map(::type), "offered again after a reconnect, because the host drops a client that left")
        job.cancelAndJoin()
    }

    @Test
    fun `a publish that fails is tried again a few times, and then left until the next reconnect`() = runTest {
        var failures = 2
        val sent = mutableListOf<StateAction>()
        val online = MutableStateFlow(true)
        val job = launch {
            ToolProvision(host, { if (type(it) == "session/activeClientSet" && failures-- > 0) throw IllegalStateException("offline") else sent += it }, retryDelayMillis = 1_000).offer(online)
        }
        runCurrent()
        assertEquals(emptyList(), sent)
        assertEquals(0, currentTime)
        testScheduler.advanceTimeBy(2_000)
        runCurrent()
        assertEquals(listOf("session/activeClientSet"), sent.map(::type), "the third try went through")
        assertEquals(2_000, currentTime)

        failures = Int.MAX_VALUE
        online.value = false
        runCurrent()
        online.value = true
        testScheduler.advanceTimeBy(10_000)
        runCurrent()
        assertEquals(1, sent.size, "three failures and it stops trying; it does not loop")

        failures = 0
        online.value = false
        runCurrent()
        online.value = true
        runCurrent()
        assertEquals(2, sent.size, "the next reconnect tries again")
        job.cancelAndJoin()
    }

    @Test
    fun `stopping withdraws the tools, and a withdraw that fails or hangs does not hold the stop`() = runTest {
        val sent = mutableListOf<StateAction>()
        val first = launch { ToolProvision(host, { sent += it }).offer(MutableStateFlow(true)) }
        runCurrent()
        first.cancelAndJoin()
        assertEquals(listOf("session/activeClientSet", "session/activeClientRemoved"), sent.map(::type))
        assertEquals(me, wire(sent.last()).getValue("clientId").jsonPrimitive.content)

        val failing = launch { ToolProvision(host, { if (type(it) == "session/activeClientRemoved") throw IllegalStateException("gone") }).offer(MutableStateFlow(true)) }
        runCurrent()
        failing.cancelAndJoin()
        assertTrue(failing.isCancelled, "it ended, with no error from the failed withdraw")

        val before = currentTime
        val hanging = launch { ToolProvision(host, { if (type(it) == "session/activeClientRemoved") awaitCancellation() }).offer(MutableStateFlow(true)) }
        runCurrent()
        hanging.cancelAndJoin()
        assertEquals(2_000, currentTime - before, "a withdraw that never answers is given two seconds")
    }

    // --- serving ------------------------------------------------------------------------------------------------

    @Test
    fun `a chat's calls are answered only from a state the host has just confirmed`() = runTest {
        val state = MutableStateFlow<ChatState?>(null)
        val fresh = MutableStateFlow(false)
        val sent = mutableListOf<StateAction>()
        val job = launch { ToolProvision(host, { }).serve(state, fresh) { sent += it } }
        runCurrent()

        state.value = chat(pending)
        runCurrent()
        assertEquals(emptyList(), sent.map(::type), "a copy kept from an earlier visit is not acted on")

        fresh.value = true
        runCurrent()
        assertEquals(listOf("chat/toolCallConfirmed"), sent.map(::type))

        state.value = null
        fresh.value = false
        runCurrent()
        fresh.value = true
        runCurrent()
        assertEquals(1, sent.size)
        job.cancelAndJoin()
    }

    @Test
    fun `serving several chats at once, one that waits does not stop another`() = runTest {
        val release = CompletableDeferred<Unit>()
        val slowHost = ClientToolHost(
            me,
            "Hostline",
            listOf(
                ClientTool("phone_slow", "t", "d", stringArguments("text"), true) {
                    release.await()
                    ClientToolResult.Success("late")
                },
                ClientTool("phone_echo", "t", "d", stringArguments("text"), true) { ClientToolResult.Success("fast") },
            ),
        )
        val provision = ToolProvision(slowHost, { })
        fun running(name: String) =
            """{"status":"running","toolCallId":"$name","toolName":"$name","displayName":"x","invocationMessage":"x","confirmed":"user-action","contributor":{"kind":"client","clientId":"$me"},"toolInput":"{}"}"""
        fun chatOf(resource: String, call: String): ChatState = Ahp.json.decodeFromString(
            ChatState.serializer(),
            """{"resource":"$resource","title":"","status":8,"modifiedAt":"2026-11-08T17:00:00.000Z","turns":[],
              "activeTurn":{"id":"t","startedAt":"2026-11-08T17:00:00.000Z","message":{"text":"hi","origin":{"kind":"user"}},
              "responseParts":[{"kind":"toolCall","toolCall":$call}]}}""",
        )
        val answered = mutableListOf<String>()
        val a = launch { provision.serve(MutableStateFlow(chatOf("ahp-chat:/a", running("phone_slow"))), MutableStateFlow(true)) { answered += wire(it).getValue("toolCallId").jsonPrimitive.content } }
        val b = launch { provision.serve(MutableStateFlow(chatOf("ahp-chat:/b", running("phone_echo"))), MutableStateFlow(true)) { answered += wire(it).getValue("toolCallId").jsonPrimitive.content } }
        runCurrent()
        assertEquals(listOf("phone_echo"), answered)
        release.complete(Unit)
        runCurrent()
        assertEquals(listOf("phone_echo", "phone_slow"), answered)
        a.cancelAndJoin()
        b.cancelAndJoin()
    }
}
