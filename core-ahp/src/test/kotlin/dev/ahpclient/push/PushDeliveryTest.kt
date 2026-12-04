package dev.ahpclient.push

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
        assertEquals(PushPost(needsInput = false, title = "Session: A", body = "Session completed.", tag = "claude:/s1", hostId = "host-a", uri = "claude:/s1"), post)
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
                    assertTrue(post.needsInput)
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
        assertTrue(n.needsInput)
        listOf("https://x/y", "push://vapid", "intent:#Intent;end", "file:///etc", "nouri", "", ":x", "a b:/c", "copilot:").forEach { assertFalse(PushNotice.isSessionUri(it), it) }
        listOf("copilot:/abc", "claude:/2f4c", "ahp-session:/s1", "agent-host+x:/y").forEach { assertTrue(PushNotice.isSessionUri(it), it) }
        assertNull(notice("not json"))
        assertNull(notice("[]"))
        assertNull(notice("""{"title":42}"""))
        assertNull(notice("""{"title":"   "}"""))
        assertNotNull(notice("""{"title":"t","data":"oops"}"""))
    }
}
