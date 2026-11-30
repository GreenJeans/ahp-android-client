package dev.ahpclient.state

import com.microsoft.agenthostprotocol.generated.StateAction
import dev.ahpclient.ahp.AhpException
import dev.ahpclient.ahp.RootConfigKeys
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/** The writer on its own: a send that fails part-way is recovered from like a timeout (fix list item 6). */
@OptIn(ExperimentalCoroutinesApi::class)
class RootConfigWriterTest {
    private val key = RootConfigKeys.AUTOMATIONS_ENABLED
    private val config = rootConfig(rootConfigJson(value = false))

    private class Fake {
        val reread = CompletableDeferred<Unit>()
        var rereads = 0
        var drops = 0
        var sent = 0
    }

    private fun TestScope.writer(fake: Fake, send: suspend (StateAction) -> DispatchOutcome) = RootConfigWriter(
        scope = backgroundScope,
        config = { config },
        dispatchRoot = { fake.sent++; send(it) },
        resubscribeRoot = { fake.rereads++; fake.reread.await() },
        dropConnection = { fake.drops++ },
    )

    @Test
    fun `an IOException mid-send on a live connection re-reads root state, holds nothing optimistic, and keeps pending until it settles`() = runTest {
        val fake = Fake()
        val writer = writer(fake) { throw IOException("broken pipe") }

        val write = async { writer.setBoolean(key, true) }
        runCurrent()

        assertEquals(1, fake.sent)
        assertEquals(1, fake.rereads, "re-subscribed after the failed send")
        assertTrue(writer.pending.value, "pending until the re-read settles")
        assertFalse(write.isCompleted)
        assertEquals(RootWriteResult.Busy, writer.setBoolean(key, true))

        fake.reread.complete(Unit)
        val result = write.await()

        assertIs<RootWriteResult.NotSent>(result)
        assertFalse(writer.pending.value)
        assertEquals(0, fake.drops, "the re-read worked: no reconnect")
        assertFalse(MasterSwitchMessages.describe(result)!!.contains("before anything reached the host"))
        assertTrue(MasterSwitchMessages.describe(result)!!.contains("may or may not"))
    }

    @Test
    fun `the connection closing mid-send is recovered from the same way`() = runTest {
        val fake = Fake()
        val writer = writer(fake) { throw AhpException.ConnectionClosed(null) }

        val write = async { writer.setBoolean(key, true) }
        runCurrent()
        assertEquals(1, fake.rereads)
        assertTrue(writer.pending.value)
        fake.reread.complete(Unit)

        assertIs<RootWriteResult.NotSent>(write.await())
        assertFalse(writer.pending.value)
    }

    @Test
    fun `a refusal by the capability policy sends nothing, so there is nothing to re-read`() = runTest {
        val fake = Fake()
        val writer = writer(fake) { throw dev.ahpclient.ahp.CapabilityDeniedException("dispatchAction", "root/configChanged") }

        assertEquals(RootWriteResult.NotAllowed, writer.setBoolean(key, true))
        assertEquals(0, fake.rereads)
        assertFalse(writer.pending.value)
    }
}
