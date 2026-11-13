package dev.ahpclient.monitor

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import android.service.notification.StatusBarNotification
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ahpclient.MainActivity
import dev.ahpclient.phone.GateRow
import dev.ahpclient.phone.PhoneDecision
import dev.ahpclient.phone.PhoneDecisionRequest
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * What the phone's tools put in the notification shade, through the system's own list of active notifications (nexus docs/proposals/2026-11-08-hostline-nexus-integration-spec.md,
 * 5 and M13): a message an agent sent is plain text from "an agent" that can only open the app, and the notice of an approval waiting comes and goes with the gate.
 */
@RunWith(AndroidJUnit4::class)
class PhoneNotificationsInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val notifier = NotificationPhoneNotifier(context)
    private val notices = NotificationDecisionNotice(context)
    private val rows = listOf(GateRow("1", "Guard null user"), GateRow("2", "Rename helper"))
    private val run = System.nanoTime()
    private val gates = mutableListOf<PhoneDecisionRequest>()

    private fun gate(title: String = "Cycle 1 of 2", rows: List<GateRow> = this.rows) =
        PhoneDecisionRequest("g-$run-${gates.size}", title, rows, PhoneDecision.rowsHash(rows), "ab".repeat(32)).also { gates += it }

    @Before
    fun allowNotifications() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        clearMessages()
    }

    @After
    fun clearUp() {
        clearMessages()
        gates.forEach(notices::clear)
    }

    private fun clearMessages() = manager.activeNotifications.filter { it.tag == NotificationPhoneNotifier.TAG }.forEach { manager.cancel(it.tag, it.id) }

    private fun messages(): List<StatusBarNotification> = manager.activeNotifications.filter { it.tag == NotificationPhoneNotifier.TAG }

    private fun waitFor(what: String, condition: () -> Boolean) {
        repeat(40) {
            if (condition()) return
            Thread.sleep(100)
        }
        error("never happened: $what")
    }

    private fun text(n: Notification, key: String) = n.extras.getCharSequence(key)?.toString()

    // --- a message an agent sent ------------------------------------------------------------------------------------

    @Test
    fun aMessageIsPostedOnItsOwnChannelAsPlainTextFromAnAgent() {
        val shown = runBlocking { notifier.show("Build failed", "The tests on main are red.\nSee the session.", null) }

        assertTrue(shown)
        waitFor("the message") { messages().size == 1 }
        val n = messages().single().notification
        assertEquals(MonitorChannels.PHONE_NOTIFY, n.channelId)
        assertEquals("Build failed", text(n, Notification.EXTRA_TITLE))
        assertEquals("The tests on main are red.\nSee the session.", text(n, Notification.EXTRA_BIG_TEXT))
        assertEquals("from an agent, so it cannot pass for one from the app", NotificationPhoneNotifier.FROM_AN_AGENT, text(n, Notification.EXTRA_SUB_TEXT))
        assertEquals(Notification.VISIBILITY_PRIVATE, n.visibility)
        assertEquals("the lock screen says only that a message came", NotificationPhoneNotifier.PUBLIC_TITLE, text(checkNotNull(n.publicVersion), Notification.EXTRA_TITLE))
        assertNotNull("a tap opens the app", n.contentIntent)
        assertTrue(n.flags and Notification.FLAG_AUTO_CANCEL != 0)
        assertEquals("no buttons: a notification can only open the app", 0, n.actions?.size ?: 0)
    }

    @Test
    fun eachMessageIsItsOwnNotification() {
        runBlocking {
            assertTrue(notifier.show("One", "first", null))
            assertTrue(notifier.show("Two", "second", null))
        }

        waitFor("both messages") { messages().size == 2 }
        assertEquals(setOf("One", "Two"), messages().map { text(it.notification, Notification.EXTRA_TITLE) }.toSet())
        assertEquals("they do not replace each other", 2, messages().map { it.id }.toSet().size)
    }

    @Test
    fun aMessageIsNotMarkedAsFromTheMonitor() {
        runBlocking { notifier.show("Hi", "there", null) }
        waitFor("the message") { messages().isNotEmpty() }

        val n = messages().single().notification
        assertFalse(n.channelId == MonitorChannels.INPUT_NEEDED || n.channelId == MonitorChannels.FINISHED || n.channelId == MonitorChannels.MONITOR)
    }

    @Test
    fun aLinkThatIsNotASessionIsNotShownAtAll() {
        val shown = runBlocking {
            listOf("https://evil.example/", "agent-host-session://ahp-session/", "ahp-session:/x", "javascript:alert(1)", "agent-host-session://ahp-session/a b").map { notifier.show("Hi", "there", it) }
        }

        assertEquals(List(5) { false }, shown)
        Thread.sleep(500)
        assertEquals(emptyList<StatusBarNotification>(), messages())
    }

    @Test
    fun aSessionLinkIsShownAndATapOnItOpensThatSessionAndNothingElse() {
        val opened = mutableListOf<String?>()
        val recording = NotificationPhoneNotifier(context) { c, uri -> opened += uri; openAppIntent(c, uri) }

        val shown = runBlocking { recording.show("Needs you", "Pick one.", "agent-host-session://ahp-session/abc-123") }

        assertTrue(shown)
        waitFor("the message") { messages().size == 1 }
        assertEquals("the tap names the session by its address, not by the link", listOf<String?>("ahp-session:/abc-123"), opened)
        val tap = openAppIntent(context, "ahp-session:/abc-123")
        assertEquals("ahp-session:/abc-123", tap.getStringExtra(EXTRA_SESSION_URI))
        assertEquals(MainActivity::class.java.name, tap.component?.className)
        assertEquals(setOf(EXTRA_SESSION_URI), tap.extras!!.keySet())
        assertEquals(null, tap.action)
        assertEquals(null, tap.data)
    }

    @Test
    fun aMessageWithNoLinkOpensTheAppWithNoSession() {
        val opened = mutableListOf<String?>()
        val recording = NotificationPhoneNotifier(context) { c, uri -> opened += uri; openAppIntent(c, uri) }

        runBlocking { recording.show("Hi", "there", null) }

        assertEquals(listOf<String?>(null), opened)
    }

    @Test
    fun aTapWithNoSessionOpensTheAppAtWhereItWas() {
        val tap = openAppIntent(context, sessionUri = null)

        assertNull(tap.extras)
        assertEquals(MainActivity::class.java.name, tap.component?.className)
    }

    @Test
    fun theChannelsAreHighImportanceSoBothComeUpAsABanner() {
        MonitorChannels.ensure(context)

        assertEquals("a message from an agent is a banner, not a small icon", NotificationManager.IMPORTANCE_HIGH, manager.getNotificationChannel(MonitorChannels.PHONE_NOTIFY).importance)
        assertEquals("so is an approval that is waiting", NotificationManager.IMPORTANCE_HIGH, manager.getNotificationChannel(MonitorChannels.PHONE_DECISION).importance)
        assertEquals("phone_notify_v2", MonitorChannels.PHONE_NOTIFY)
        assertEquals("phone_decision", MonitorChannels.PHONE_DECISION)
    }

    @Test
    fun theFirstMessagesChannelIsRemovedAndNeverPostedOn() {
        // What an earlier build left on the phone: Android keeps the importance a channel was made with, so the new one needs a new id.
        manager.createNotificationChannel(NotificationChannel(MonitorChannels.LEGACY_PHONE_NOTIFY, "Messages from agents", NotificationManager.IMPORTANCE_DEFAULT))
        assertNotNull(manager.getNotificationChannel(MonitorChannels.LEGACY_PHONE_NOTIFY))

        MonitorChannels.ensure(context)

        assertNull("the old one is gone, so settings does not list two", manager.getNotificationChannel(MonitorChannels.LEGACY_PHONE_NOTIFY))
        assertEquals(NotificationManager.IMPORTANCE_HIGH, manager.getNotificationChannel(MonitorChannels.PHONE_NOTIFY).importance)
        assertTrue("a message is delivered", runBlocking { notifier.show("Hi", "there", null) })
        waitFor("the message") { messages().size == 1 }
        assertEquals(MonitorChannels.PHONE_NOTIFY, messages().single().notification.channelId)
        assertNotEquals(MonitorChannels.LEGACY_PHONE_NOTIFY, MonitorChannels.PHONE_NOTIFY)
    }

    @Test
    fun aMessageIsShownOnlyWhenThePersonCouldSeeIt() {
        val none = NotificationManager.IMPORTANCE_NONE
        assertTrue(shouldShow(permitted = true, enabled = true, channelImportance = NotificationManager.IMPORTANCE_DEFAULT))
        assertTrue("a channel the system does not know is not switched off", shouldShow(permitted = true, enabled = true, channelImportance = null))
        assertFalse("the permission is not granted", shouldShow(permitted = false, enabled = true, channelImportance = NotificationManager.IMPORTANCE_DEFAULT))
        assertFalse("notifications are blocked for the app", shouldShow(permitted = true, enabled = false, channelImportance = NotificationManager.IMPORTANCE_DEFAULT))
        assertFalse("the person switched the channel off", shouldShow(permitted = true, enabled = true, channelImportance = none))
        assertFalse(shouldShow(permitted = false, enabled = false, channelImportance = none))
    }

    @Test
    fun withNotificationsAllowedTheRealCheckSaysYes() {
        assertTrue(manager.areNotificationsEnabled())
        assertTrue(runBlocking { notifier.show("Hi", "there", null) })
    }

    // --- an approval waiting ----------------------------------------------------------------------------------------

    @Test
    fun aNoticeIsPostedWhileAGateWaitsAndGoesWhenItDoes() {
        val request = gate()

        notices.post(request)

        waitFor("the notice") { manager.activeNotifications.any { it.tag == request.gateId && it.id == NotificationDecisionNotice.NOTIFICATION_ID } }
        val n = manager.activeNotifications.first { it.tag == request.gateId }.notification
        assertEquals(MonitorChannels.PHONE_DECISION, n.channelId)
        assertEquals(NotificationDecisionNotice.TITLE, text(n, Notification.EXTRA_TITLE))
        assertEquals("Cycle 1 of 2", text(n, Notification.EXTRA_TEXT))
        assertEquals("2 items", text(n, Notification.EXTRA_SUB_TEXT))
        assertEquals(NotificationDecisionNotice.PUBLIC_TITLE, text(checkNotNull(n.publicVersion), Notification.EXTRA_TITLE))
        assertNotNull(n.contentIntent)
        assertEquals("no buttons: the decision is made in the app, after the device check", 0, n.actions?.size ?: 0)

        notices.clear(request)

        waitFor("the notice to go") { manager.activeNotifications.none { it.tag == request.gateId } }
    }

    @Test
    fun oneGatesNoticeIsNotAnotherAndClearingOneLeavesTheOther() {
        val first = gate()
        val second = gate(title = "Cycle 2 of 2")
        notices.post(first)
        notices.post(second)
        waitFor("both notices") { manager.activeNotifications.count { it.tag == first.gateId || it.tag == second.gateId } == 2 }

        notices.clear(first)

        waitFor("the first to go") { manager.activeNotifications.none { it.tag == first.gateId } }
        assertTrue(manager.activeNotifications.any { it.tag == second.gateId })
    }

    @Test
    fun aGateOfOneRowSaysOneItem() {
        val request = gate(rows = rows.take(1))
        notices.post(request)
        waitFor("the notice") { manager.activeNotifications.any { it.tag == request.gateId } }

        assertEquals("1 item", text(manager.activeNotifications.first { it.tag == request.gateId }.notification, Notification.EXTRA_SUB_TEXT))
    }

    @Test
    fun clearingANoticeThatWasNeverPostedDoesNothing() {
        notices.clear(gate())
    }
}
