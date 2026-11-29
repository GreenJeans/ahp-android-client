package dev.ahpclient.state

import com.microsoft.agenthostprotocol.Ahp
import com.microsoft.agenthostprotocol.generated.Implementation
import com.microsoft.agenthostprotocol.generated.StateAction
import dev.ahpclient.ahp.CapabilityDeniedException
import dev.ahpclient.ahp.CapabilityPolicy
import dev.ahpclient.ahp.RootConfigKeys
import dev.ahpclient.ahp.ROOT_CHANNEL
import dev.ahpclient.ahp.error
import dev.ahpclient.ahp.result
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Writing the master switch over the wire: merge-only frames, no optimistic value, and the re-read after a rejection or timeout. */
@OptIn(ExperimentalCoroutinesApi::class)
class HostSessionRootConfigTest {
    private val info = Implementation(name = "ahp-android-client-test", version = "0.0.1")
    private val key = RootConfigKeys.AUTOMATIONS_ENABLED

    private class Rig(val connector: ScriptedConnector, val host: HostSession) {
        val socket get() = connector.sockets.last()

        fun dispatched() = socket.sent.filter { it["method"]?.jsonPrimitive?.content == "dispatchAction" }

        fun rootSubscribes() = socket.sent.filter {
            it["method"]?.jsonPrimitive?.content == "subscribe" && it["params"]?.jsonObject?.get("channel")?.jsonPrimitive?.content == ROOT_CHANNEL
        }

        val shownValue: Boolean get() = RootConfig.booleanValue(host.root.root.value?.config, RootConfigKeys.AUTOMATIONS_ENABLED)
    }

    private fun TestScope.rig(vararg scripts: HostScript, policy: CapabilityPolicy = CapabilityPolicy.MANAGE, requestTimeoutMs: Long = 5_000): Rig {
        val connector = ScriptedConnector(*scripts, policy = policy, requestTimeoutMs = requestTimeoutMs)
        return Rig(connector, HostSession(connector, backgroundScope, info, Backoff(jitter = 0.0), "client-1"))
    }

    private suspend fun Rig.start(): Rig = also {
        host.start()
        withTimeout(300_000) { host.connection.first { it == ConnState.Online } }
    }

    private fun TestScope.settle() {
        advanceTimeBy(100)
        runCurrent()
    }

    @Test
    fun `an accepted write is one merged key on the root channel and shows only once the host echoes it`() = runTest {
        val rig = rig(HostScript(rootConfig = rootConfigJson(value = false), onDispatch = { echoOf(it, SNAPSHOT_SEQ + 1) })).start()
        assertFalse(rig.shownValue)

        val result = rig.host.rootConfig.setBoolean(key, true)
        settle()

        assertEquals(RootWriteResult.Done, result)
        assertTrue(rig.shownValue)
        val params = rig.dispatched().single()["params"]!!.jsonObject
        assertEquals(ROOT_CHANNEL, params["channel"]!!.jsonPrimitive.content)
        val action = params["action"]!!.jsonObject
        assertEquals(setOf("type", "config"), action.keys, "never replace")
        assertEquals(setOf(key), action["config"]!!.jsonObject.keys)
        // The sibling keys are untouched: merged, not replaced.
        assertEquals(true, (rig.host.root.root.value!!.config!!.values["editTelemetryEnabled"] as JsonPrimitive).booleanOrNull)
        assertFalse(rig.host.rootConfig.pending.value)
    }

    @Test
    fun `while waiting for the host the switch is pending and shows the old value, and a second tap sends nothing`() = runTest {
        val rig = rig(HostScript(rootConfig = rootConfigJson(value = false))).start()

        val first = async { rig.host.rootConfig.setBoolean(key, true) }
        settle()

        assertTrue(rig.host.rootConfig.pending.value)
        assertFalse(rig.shownValue, "no optimistic value")
        assertEquals(RootWriteResult.Busy, rig.host.rootConfig.setBoolean(key, true))
        assertEquals(1, rig.dispatched().size)
        first.cancel()
    }

    @Test
    fun `a rejection re-subscribes to the root channel and shows what the host holds, never the requested value`() = runTest {
        val rig = rig(
            HostScript(
                rootConfig = rootConfigJson(value = false),
                onDispatch = { echoOf(it, SNAPSHOT_SEQ + 1, rejection = "read-only for this client") },
                onRootSubscribe = { id -> result(id, """{"snapshot":${HostScript().rootSnapshotJson(rootConfigJson(value = false))}}""") },
            ),
        ).start()
        val subscribesBefore = rig.rootSubscribes().size

        val result = rig.host.rootConfig.setBoolean(key, true)
        settle()

        assertEquals(RootWriteResult.Unconfirmed(DispatchOutcome.Rejected("read-only for this client")), result)
        assertEquals(subscribesBefore + 1, rig.rootSubscribes().size, "re-read by re-subscribing on the same connection")
        assertFalse(rig.shownValue, "no optimistic hold of the requested value")
        assertFalse(rig.host.rootConfig.pending.value)
        assertEquals(1, rig.connector.connects.size, "no reconnect when the re-read works")
    }

    @Test
    fun `after a rejection the fresh snapshot wins over the cached value, since another client may have flipped it`() = runTest {
        val rig = rig(
            HostScript(
                rootConfig = rootConfigJson(value = false),
                onDispatch = { echoOf(it, SNAPSHOT_SEQ + 1, rejection = "no") },
                // Meanwhile someone else turned it on.
                onRootSubscribe = { id -> result(id, """{"snapshot":${HostScript().rootSnapshotJson(rootConfigJson(value = true))}}""") },
            ),
        ).start()

        rig.host.rootConfig.setBoolean(key, true)
        settle()

        assertTrue(rig.shownValue, "re-seeded from the host's snapshot")
    }

    @Test
    fun `no answer in time re-reads the root state too`() = runTest {
        val rig = rig(
            HostScript(
                rootConfig = rootConfigJson(value = true),
                onDispatch = { null },
                onRootSubscribe = { id -> result(id, """{"snapshot":${HostScript().rootSnapshotJson(rootConfigJson(value = true))}}""") },
            ),
        ).start()
        val subscribesBefore = rig.rootSubscribes().size

        val result = rig.host.rootConfig.setBoolean(key, false)
        settle()

        assertEquals(RootWriteResult.Unconfirmed(DispatchOutcome.NoReply), result)
        assertEquals(subscribesBefore + 1, rig.rootSubscribes().size)
        assertTrue(rig.shownValue)
        assertFalse(rig.host.rootConfig.pending.value)
    }

    @Test
    fun `when the re-read fails the connection is dropped and the normal backoff reconnects it`() = runTest {
        val rig = rig(
            HostScript(
                rootConfig = rootConfigJson(value = false),
                onDispatch = { echoOf(it, SNAPSHOT_SEQ + 1, rejection = "no") },
                onRootSubscribe = { id -> error(id, -32603, "internal error") },
            ),
            HostScript(rootConfig = rootConfigJson(value = false)),
        ).start()

        val result = rig.host.rootConfig.setBoolean(key, true)
        runCurrent()

        assertIs<RootWriteResult.Unconfirmed>(result)
        val reconnecting = withTimeout(300_000) { rig.host.connection.first { it is ConnState.Reconnecting } }
        assertEquals(1, (reconnecting as ConnState.Reconnecting).attempt, "the backoff schedule owns it, not a tight loop")
        assertEquals(1, rig.connector.connects.size, "not reconnected at once")
        withTimeout(300_000) { rig.host.connection.first { it == ConnState.Online } }
        assertEquals(2, rig.connector.connects.size)
        assertFalse(rig.shownValue)
    }

    @Test
    fun `a readOnly key is refused before anything is sent`() = runTest {
        val rig = rig(HostScript(rootConfig = rootConfigJson(value = false, readOnly = true))).start()

        assertEquals(RootWriteResult.Refused(RootConfig.Refusal.READ_ONLY), rig.host.rootConfig.setBoolean(key, true))
        assertTrue(rig.dispatched().isEmpty())
    }

    @Test
    fun `a key outside the allowlist is refused before anything is sent`() = runTest {
        val rig = rig(HostScript(rootConfig = rootConfigJson())).start()

        assertEquals(RootWriteResult.Refused(RootConfig.Refusal.NOT_ALLOWLISTED), rig.host.rootConfig.setBoolean(RootConfigKeys.GLOBAL_AUTO_APPROVE_ENABLED, true))
        assertTrue(rig.dispatched().isEmpty())
    }

    @Test
    fun `below the manage tier nothing is sent`() = runTest {
        val rig = rig(HostScript(rootConfig = rootConfigJson()), policy = CapabilityPolicy.INTERACT).start()

        assertEquals(RootWriteResult.NotAllowed, rig.host.rootConfig.setBoolean(key, true))
        assertTrue(rig.dispatched().isEmpty())
    }

    @Test
    fun `a hand-built replace never leaves the device, even on MANAGE`() = runTest {
        val rig = rig(HostScript(rootConfig = rootConfigJson())).start()
        listOf(true, false).forEach { replace ->
            val action = Ahp.json.decodeFromString(
                StateAction.serializer(),
                """{"type":"root/configChanged","config":{"automationsEnabled":true},"replace":$replace}""",
            )
            assertFailsWith<CapabilityDeniedException> { rig.host.dispatch(ROOT_CHANNEL, action) }
        }
        assertTrue(rig.dispatched().isEmpty())
    }

    @Test
    fun `asking for the value the host already holds sends nothing`() = runTest {
        val rig = rig(HostScript(rootConfig = rootConfigJson(value = true))).start()

        assertEquals(RootWriteResult.Unchanged, rig.host.rootConfig.setBoolean(key, true))
        assertTrue(rig.dispatched().isEmpty())
    }

    // ---- fix list item 1: the write belongs to the session, not to the screen that asked ----------------------------

    @Test
    fun `a caller cancelled mid-wait does not cancel the write - it settles, the re-read runs, pending holds until then, and a second tap is Busy`() = runTest {
        val rig = rig(HostScript(rootConfig = rootConfigJson(value = false), onDispatch = { null })).start()
        val subscribesBefore = rig.rootSubscribes().size

        val caller = async { rig.host.rootConfig.setBoolean(key, true) }
        settle()
        assertEquals(1, rig.dispatched().size)
        // The sheet is dismissed while the write waits for its echo.
        caller.cancel()
        runCurrent()

        assertTrue(rig.host.rootConfig.pending.value, "the write is still waiting on the host")
        assertEquals(RootWriteResult.Busy, rig.host.rootConfig.setBoolean(key, true))
        assertEquals(1, rig.dispatched().size, "the second tap sent nothing")
        assertFalse(rig.shownValue, "nothing optimistic")

        // No echo ever comes: the write settles as NoReply and its re-read still runs.
        advanceTimeBy(15_000 + 1_000) // HostSession's dispatch timeout, and a second
        runCurrent()

        assertEquals(subscribesBefore + 1, rig.rootSubscribes().size, "recover() ran after the caller went away")
        assertFalse(rig.host.rootConfig.pending.value, "pending clears once the write and re-read have settled")
        assertFalse(rig.shownValue)
    }

    // ---- fix list item 4: the connection drops while the echo is awaited --------------------------------------------

    @Test
    fun `an interrupted write re-subscribes on the next connection, re-seeds from its snapshot, and holds nothing optimistic`() = runTest {
        lateinit var rig: Rig
        rig = rig(
            HostScript(rootConfig = rootConfigJson(value = false), onDispatch = { rig.socket.serverCloses(); null }),
            // The host after the drop: still off.
            HostScript(rootConfig = rootConfigJson(value = false)),
        ).start()
        val first = rig.socket

        val write = async { rig.host.rootConfig.setBoolean(key, true) }
        runCurrent()

        assertTrue(rig.host.rootConfig.pending.value, "pending through the reconnect")
        assertFalse(rig.shownValue)

        val result = write.await()

        assertEquals(RootWriteResult.Unconfirmed(DispatchOutcome.Interrupted), result)
        assertEquals(2, rig.connector.connects.size, "the backoff reconnected it")
        val second = rig.socket
        assertTrue(second !== first)
        assertEquals(1, rig.rootSubscribes().size, "re-subscribed to the root on the new connection")
        assertFalse(rig.shownValue, "re-seeded from the host's snapshot, not the requested value")
        assertFalse(rig.host.rootConfig.pending.value)
    }

    // ---- fix list item 7: the re-read is bounded ----------------------------------------------------------------------

    @Test
    fun `a re-read that hangs ends at its bound, clears pending, and hands over to the normal reconnect`() = runTest {
        val rig = rig(
            HostScript(rootConfig = rootConfigJson(value = false), onDispatch = { echoOf(it, SNAPSHOT_SEQ + 1, rejection = "no") }, onRootSubscribe = { null }),
            HostScript(rootConfig = rootConfigJson(value = false)),
            // Longer than the bound: only the writer's own timeout can end the wait.
            requestTimeoutMs = 120_000,
        ).start()
        val started = currentTime

        val write = async { rig.host.rootConfig.setBoolean(key, true) }
        advanceTimeBy(RootConfigWriter.REREAD_TIMEOUT_MS - 1_000)
        runCurrent()
        assertTrue(rig.host.rootConfig.pending.value, "pending for the whole re-read")

        val result = write.await()

        assertEquals(RootWriteResult.Unconfirmed(DispatchOutcome.Rejected("no")), result)
        assertTrue(currentTime - started <= RootConfigWriter.REREAD_TIMEOUT_MS + 1_000, "ended at the bound, not the request timeout")
        assertFalse(rig.host.rootConfig.pending.value)
        withTimeout(300_000) { rig.host.connection.first { it is ConnState.Reconnecting } }
        assertFalse(rig.shownValue)
    }

    @Test
    fun `closing the session during a hung re-read ends the write at once, clears pending, and schedules no reconnect`() = runTest {
        val rig = rig(
            HostScript(rootConfig = rootConfigJson(value = false), onDispatch = { echoOf(it, SNAPSHOT_SEQ + 1, rejection = "no") }, onRootSubscribe = { null }),
            HostScript(rootConfig = rootConfigJson(value = false)),
            requestTimeoutMs = 120_000,
        ).start()

        val write = async { rig.host.rootConfig.setBoolean(key, true) }
        advanceTimeBy(1_000)
        runCurrent()
        assertTrue(rig.host.rootConfig.pending.value)
        val closedAt = currentTime

        rig.host.stop()
        val result = write.await()

        assertEquals(RootWriteResult.Cancelled, result)
        assertTrue(currentTime - closedAt < RootConfigWriter.REREAD_TIMEOUT_MS, "well within the bound")
        assertFalse(rig.host.rootConfig.pending.value)
        advanceTimeBy(10 * 60_000)
        runCurrent()
        assertEquals(1, rig.connector.connects.size, "a closed session schedules no reconnect")
        assertEquals(ConnState.Stopped, rig.host.connection.value)
    }
}
