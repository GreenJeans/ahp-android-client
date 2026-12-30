package dev.ahpclient.push

import dev.ahpclient.state.FinishedChoices
import dev.ahpclient.state.HostChoices
import dev.ahpclient.state.NotificationClass
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PushDeliveryTest {
    private fun notice(json: String) = PushNotice.parse(json.toByteArray())

    @Test
    fun `a readable notice is shown as the host worded it, linked to its session on that host`() {
        val opened = PushDelivery.Opened("host-a", notice("""{"title":"Session: A","body":"Session completed.","data":{"uri":"claude:/s1","kind":"idle"}}"""))
        val post = assertNotNull(PushDelivery.decide(opened, highPriority = false, urgency = "normal"))
        assertEquals(PushPost(NotificationClass.FINISHED, title = "Session: A", body = "Session completed.", tag = "claude:/s1", hostId = "host-a", uri = "claude:/s1", ended = true), post)
    }

    @Test
    fun `every high-priority message ends in a notification, and an unreadable one says nothing of itself`() {
        val cases = listOf(
            null,
            PushDelivery.Opened("host-a", null),
            PushDelivery.Opened("host-a", notice("""{"body":"no title"}""")),
        )
        cases.forEach { opened ->
            listOf(true to null, false to "high", true to "normal").forEach { (high, urgency) ->
                val post = assertNotNull(PushDelivery.decide(opened, high, urgency), "$opened $high $urgency")
                if (opened?.notice == null) {
                    assertEquals(PushNotice.PLACEHOLDER_TITLE, post.title)
                    assertNull(post.body)
                    assertNull(post.uri)
                    assertEquals(PushDelivery.PLACEHOLDER_TAG, post.tag)
                    assertEquals(NotificationClass.NEEDS_YOU, post.cls)
                }
            }
        }
    }

    @Test
    fun `with no push keys on the phone at all, a message that does not open is dropped, however urgent`() {
        assertNull(PushDelivery.decide(null, highPriority = true, urgency = "high", hasKeys = false))
        assertNull(PushDelivery.decide(null, highPriority = true, urgency = null, hasKeys = false))
        // With keys, the same message is the placeholder.
        assertEquals(PushNotice.PLACEHOLDER_TITLE, PushDelivery.decide(null, highPriority = true, urgency = "high", hasKeys = true)?.title)
        // A host whose key opened it but whose body was unreadable still had keys: placeholder.
        assertNotNull(PushDelivery.decide(PushDelivery.Opened("h", null), highPriority = true, urgency = null, hasKeys = true))
    }

    @Test
    fun `a normal-priority message that cannot be read is dropped`() {
        assertNull(PushDelivery.decide(null, highPriority = false, urgency = "normal"))
        assertNull(PushDelivery.decide(null, highPriority = false, urgency = null))
    }

    private fun posted(kind: String?, uri: String? = "claude:/s1") = assertNotNull(
        PushDelivery.decide(
            PushDelivery.Opened("host-a", notice("""{"title":"t","data":{${uri?.let { "\"uri\":\"$it\"," }.orEmpty()}"kind":${kind?.let { "\"$it\"" }}}}""")),
            highPriority = true,
            urgency = "high",
        ),
    )

    @Test
    fun `each kind goes to its own class, and one this app does not know is routine`() {
        assertEquals(NotificationClass.NEEDS_YOU, posted("needsInput").cls)
        assertEquals(NotificationClass.VERDICT, posted("verdict").cls)
        assertEquals(NotificationClass.FINISHED, posted("idle").cls)
        assertEquals(NotificationClass.FINISHED, posted("somethingNew").cls)
        assertEquals(NotificationClass.FINISHED, posted(null).cls)
        assertEquals(listOf("idle"), listOf("needsInput", "verdict", "idle", "somethingNew", null).filter { posted(it).ended }, "only the host's own word for it is a stop")
    }

    @Test
    fun `a finished push is shown only when chosen for its host or its session, and the other classes always are`() {
        val host = FinishedChoices(HostChoices(byHost = mapOf("host-a" to true)))
        val otherHost = FinishedChoices(HostChoices(byHost = mapOf("host-b" to true)))
        val session = FinishedChoices(sessions = setOf("claude:/s1"))

        assertFalse(PushDelivery.isWanted(posted("idle"), FinishedChoices(), viewing = null), "off by default")
        assertFalse(PushDelivery.isWanted(posted("idle"), null, viewing = null), "a choice that cannot be read is no choice")
        assertFalse(PushDelivery.isWanted(posted("idle"), otherHost, viewing = null))
        assertTrue(PushDelivery.isWanted(posted("idle"), host, viewing = null))
        assertTrue(PushDelivery.isWanted(posted("idle"), session, viewing = null))
        assertFalse(PushDelivery.isWanted(posted("idle"), host, viewing = "claude:/s1"), "the session on screen")
        assertTrue(PushDelivery.isWanted(posted("idle", uri = null), host, viewing = null))
        listOf("needsInput", "verdict").forEach { kind ->
            assertTrue(PushDelivery.isWanted(posted(kind), null, viewing = "claude:/s1"), kind)
        }
        val placeholder = assertNotNull(PushDelivery.decide(null, highPriority = true, urgency = "high"))
        assertTrue(PushDelivery.isWanted(placeholder, FinishedChoices(), viewing = null), "an unreadable urgent message is still said")
    }

    @Test
    fun `a stop ends only an ask that was pushed before it`() {
        assertTrue(PushDelivery.endsAsk(posted("idle"), sentAt = 2_000, askSentAt = 1_000))
        assertFalse(PushDelivery.endsAsk(posted("idle"), sentAt = 1_000, askSentAt = 2_000), "a stop held back until after a newer ask")
        assertFalse(PushDelivery.endsAsk(posted("idle"), sentAt = 2_000, askSentAt = null), "no pushed ask is showing")
        assertFalse(PushDelivery.endsAsk(posted("somethingNew"), sentAt = 2_000, askSentAt = 1_000))
        assertFalse(PushDelivery.endsAsk(posted("verdict"), sentAt = 2_000, askSentAt = 1_000))
    }

    @Test
    fun `trial opening finds the host whose key opens the message`() {
        val keys = linkedMapOf("a" to 1, "b" to 2, "c" to 3)
        val tried = mutableListOf<Int>()
        val opened = PushDelivery.trialOpen(keys) { key -> tried += key; if (key == 2) """{"title":"t"}""".toByteArray() else null }
        assertEquals("b", opened?.hostId)
        assertEquals(listOf(1, 2), tried)
        assertNull(PushDelivery.trialOpen(keys) { null })
    }

    @Test
    fun `notices are clamped and cleaned, and only a session-like uri is kept`() {
        val long = "x".repeat(500)
        val n = assertNotNull(notice("""{"title":"$long","body":"a\n\tb   c","data":{"uri":"javascript:alert(1)","kind":"needsInput"}}"""))
        assertEquals(PushNotice.MAX_TITLE, n.title.length)
        assertTrue(n.title.endsWith("…"))
        assertEquals("a b c", n.body)
        assertNull(n.uri)
        assertEquals(NotificationClass.NEEDS_YOU, n.cls)
        listOf("https://x/y", "push://vapid", "intent:#Intent;end", "file:///etc", "nouri", "", ":x", "a b:/c", "copilot:").forEach { assertFalse(PushNotice.isSessionUri(it), it) }
        listOf("copilot:/abc", "claude:/2f4c", "ahp-session:/s1", "agent-host+x:/y").forEach { assertTrue(PushNotice.isSessionUri(it), it) }
        assertNull(notice("not json"))
        assertNull(notice("[]"))
        assertNull(notice("""{"title":42}"""))
        assertNull(notice("""{"title":"   "}"""))
        assertNotNull(notice("""{"title":"t","data":"oops"}"""))
    }
}
