package dev.ahpclient.monitor

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.service.notification.StatusBarNotification
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ahpclient.MainActivity
import dev.ahpclient.state.FinishedSession
import dev.ahpclient.push.PushNotifier
import dev.ahpclient.push.PushPost
import dev.ahpclient.state.InputNeeded
import dev.ahpclient.state.NotificationClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The Android side of background monitoring that cannot be checked on the JVM: channels, notifications and the manifest. */
@RunWith(AndroidJUnit4::class)
class MonitorInstrumentedTest {
    @get:Rule
    val rule = createAndroidComposeRule<MainActivity>()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val manager = context.getSystemService(NotificationManager::class.java)

    @Before
    fun allowNotifications() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        manager.cancelAll()
    }

    private fun waitForNotification(tag: String): StatusBarNotification? {
        repeat(30) {
            manager.activeNotifications.firstOrNull { it.tag == tag }?.let { return it }
            Thread.sleep(100)
        }
        return null
    }

    @Test
    fun aNeedsInputNotificationCarriesTheTitleButHidesItOnALockedScreen() {
        NotificationInputNeededSink(context).post(InputNeeded("ahp-session:/abc", "Fix the build", place = "dev-box"))

        val shown = checkNotNull(waitForNotification("ahp-session:/abc")) { "the notification was never posted" }.notification
        assertEquals("Needs you on dev-box", shown.extras.getString(Notification.EXTRA_TITLE))
        assertEquals("Fix the build", shown.extras.getString(Notification.EXTRA_TEXT))
        assertEquals(Notification.VISIBILITY_PRIVATE, shown.visibility)
        assertEquals(NotificationClass.NEEDS_YOU.channelId, shown.channelId)
        val lockScreen = checkNotNull(shown.publicVersion) { "no lock-screen version" }
        assertEquals("Needs you on dev-box", lockScreen.extras.getString(Notification.EXTRA_TITLE))
        assertFalse("the title must not reach the lock screen", lockScreen.extras.keySet().any { lockScreen.extras.get(it)?.toString()?.contains("Fix the build") == true })
        assertNotNull(shown.contentIntent)
    }

    @Test
    fun theAlertShowsWhatTheSessionWaitsForWithTheTitleBesideItAndHidesBothOnALockedScreen() {
        NotificationInputNeededSink(context).post(InputNeeded("ahp-session:/abc", "Color preference", "Which season do you prefer?", shape = "question", place = "dev-box"))

        val shown = checkNotNull(waitForNotification("ahp-session:/abc")) { "the notification was never posted" }.notification
        assertEquals("Needs you: question on dev-box", shown.extras.getString(Notification.EXTRA_TITLE))
        assertEquals("Which season do you prefer?", shown.extras.getString(Notification.EXTRA_TEXT))
        assertEquals("Color preference", shown.extras.getString(Notification.EXTRA_SUB_TEXT))
        assertEquals("Which season do you prefer?", shown.extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString())
        val lockScreen = checkNotNull(shown.publicVersion) { "no lock-screen version" }
        assertEquals("Needs you on dev-box", lockScreen.extras.getString(Notification.EXTRA_TITLE))
        val everythingOnTheLockScreen = lockScreen.extras.keySet().mapNotNull { lockScreen.extras.get(it)?.toString() }.joinToString("\n")
        assertFalse("the question must not reach the lock screen", everythingOnTheLockScreen.contains("season"))
        assertFalse("the title must not reach the lock screen", everythingOnTheLockScreen.contains("Color preference"))
    }

    @Test
    fun postingTheSameSessionAgainReplacesItAndClearingRemovesIt() {
        val sink = NotificationInputNeededSink(context)
        sink.post(InputNeeded("ahp-session:/abc", "First"))
        sink.post(InputNeeded("ahp-session:/abc", "Second"))
        waitForNotification("ahp-session:/abc")
        Thread.sleep(300)

        val now = manager.activeNotifications.filter { it.tag == "ahp-session:/abc" }
        assertEquals(1, now.size)
        assertEquals("Second", now.single().notification.extras.getString(Notification.EXTRA_TEXT))

        sink.clear("ahp-session:/abc")
        Thread.sleep(300)
        assertNull(manager.activeNotifications.firstOrNull { it.tag == "ahp-session:/abc" })
    }

    @Test
    fun theChannelsHaveTheRightImportance() {
        MonitorChannels.ensure(context)

        assertEquals(NotificationManager.IMPORTANCE_LOW, manager.getNotificationChannel(MonitorChannels.MONITOR).importance)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, manager.getNotificationChannel(NotificationClass.NEEDS_YOU.channelId).importance)
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, manager.getNotificationChannel(NotificationClass.VERDICT.channelId).importance)
        assertEquals("silent", NotificationManager.IMPORTANCE_LOW, manager.getNotificationChannel(NotificationClass.FINISHED.channelId).importance)
    }

    @Test
    fun aFinishedNotificationNamesTheSessionAndHowItEndedAndHidesBothOnALockedScreen() {
        NotificationFinishedSink(context).post(FinishedSession("ahp-session:/abc", "Fix the build", failed = false, tookMs = 496_000, place = "dev-box"))

        val shown = checkNotNull(waitForNotification("ahp-session:/abc")) { "the notification was never posted" }.notification
        assertEquals("Fix the build", shown.extras.getString(Notification.EXTRA_TITLE))
        assertEquals("Done · 8m 16s", shown.extras.getString(Notification.EXTRA_TEXT))
        assertEquals(NotificationClass.FINISHED.channelId, shown.channelId)
        assertEquals(Notification.VISIBILITY_PRIVATE, shown.visibility)
        assertNotNull(shown.contentIntent)
        assertTrue("tapping it clears it", shown.flags and Notification.FLAG_AUTO_CANCEL != 0)
        val lockScreen = checkNotNull(shown.publicVersion) { "no lock-screen version" }
        assertEquals("Finished on dev-box", lockScreen.extras.getString(Notification.EXTRA_TITLE))
        val everythingOnTheLockScreen = lockScreen.extras.keySet().mapNotNull { lockScreen.extras.get(it)?.toString() }.joinToString("\n")
        assertFalse("the title must not reach the lock screen", everythingOnTheLockScreen.contains("Fix the build"))
        assertFalse("the result must not reach the lock screen", everythingOnTheLockScreen.contains("8m"))
    }

    @Test
    fun aFailedSessionSaysFailedAndAnUnknownLengthIsLeftOut() {
        val sink = NotificationFinishedSink(context)
        sink.post(FinishedSession("ahp-session:/f", "Broke", failed = true, tookMs = 4_000))
        sink.post(FinishedSession("ahp-session:/n", "No length", failed = false, tookMs = null))

        assertEquals("Failed · 4s", checkNotNull(waitForNotification("ahp-session:/f")).notification.extras.getString(Notification.EXTRA_TEXT))
        assertEquals("Done", checkNotNull(waitForNotification("ahp-session:/n")).notification.extras.getString(Notification.EXTRA_TEXT))
    }

    @Test
    fun aVeryLongTitleIsCut() {
        NotificationFinishedSink(context).post(FinishedSession("ahp-session:/long", "x".repeat(500), failed = false, tookMs = null))

        val title = checkNotNull(waitForNotification("ahp-session:/long")).notification.extras.getString(Notification.EXTRA_TITLE)!!
        assertEquals(120, title.length)
    }

    @Test
    fun postingAFinishedAlertAgainReplacesItAndClearingRemovesOnlyThat() {
        val finished = NotificationFinishedSink(context)
        NotificationInputNeededSink(context).post(InputNeeded("ahp-session:/abc", "Asking"))
        finished.post(FinishedSession("ahp-session:/abc", "First", failed = false, tookMs = null))
        finished.post(FinishedSession("ahp-session:/abc", "Second", failed = false, tookMs = null))
        waitForNotification("ahp-session:/abc")
        Thread.sleep(300)

        val now = manager.activeNotifications.filter { it.tag == "ahp-session:/abc" }
        assertEquals("the needs-input and the finished alert of one session live side by side", 2, now.size)
        assertEquals(setOf("Needs you", "Second"), now.map { it.notification.extras.getString(Notification.EXTRA_TITLE) }.toSet())

        finished.clear("ahp-session:/abc")
        Thread.sleep(300)
        val left = manager.activeNotifications.filter { it.tag == "ahp-session:/abc" }
        assertEquals(1, left.size)
        assertEquals(NotificationClass.NEEDS_YOU.channelId, left.single().notification.channelId)
    }

    private fun finishedLine() = manager.activeNotifications.firstOrNull { it.tag == SessionNotices.GROUP_TAG }?.notification

    @Test
    fun finishedSessionsAreOneGroupWhoseLineCountsThemAndGoesWithTheLast() {
        val sink = NotificationFinishedSink(context)
        sink.post(FinishedSession("ahp-session:/g1", "First", failed = false, tookMs = null, place = "dev-box"))
        sink.post(FinishedSession("ahp-session:/g2", "Second", failed = false, tookMs = null, place = "dev-box"))
        waitForNotification("ahp-session:/g2")
        Thread.sleep(300)

        val line = checkNotNull(finishedLine()) { "no line for the group" }
        assertEquals("2 sessions finished", line.extras.getString(Notification.EXTRA_TITLE))
        assertEquals("Finished on dev-box", line.publicVersion.extras.getString(Notification.EXTRA_TITLE))
        assertTrue(line.flags and Notification.FLAG_GROUP_SUMMARY != 0)
        listOf("g1", "g2").forEach { assertEquals(line.group, checkNotNull(waitForNotification("ahp-session:/$it")).notification.group) }

        // One straight after the other, before the system has taken the first away.
        sink.clear("ahp-session:/g1")
        sink.clear("ahp-session:/g2")
        Thread.sleep(500)
        assertNull("the line must not outlive its sessions", finishedLine())
    }

    private fun push(cls: NotificationClass, uri: String, ended: Boolean = false) = PushPost(cls, "Session: A", "Words of the host", uri, "host-a", uri, ended)

    @Test
    fun aVerdictPushHasItsOwnChannelAndHidesItsWordsOnALockedScreen() {
        PushNotifier(context, "secret").post(push(NotificationClass.VERDICT, "ahp-session:/v"), "dev-box", sentAt = 1_000)

        val shown = checkNotNull(waitForNotification("ahp-session:/v")) { "the notification was never posted" }.notification
        assertEquals(NotificationClass.VERDICT.channelId, shown.channelId)
        assertEquals("Session: A", shown.extras.getString(Notification.EXTRA_TITLE))
        assertEquals("Verdict on dev-box", shown.publicVersion.extras.getString(Notification.EXTRA_TITLE))
    }

    @Test
    fun aPushForAnAskTheMonitorHasJustToldOfLeavesTheMonitorsNotification() {
        NotificationInputNeededSink(context).post(InputNeeded("ahp-session:/dup", "Fix the build", "Which branch?"))
        waitForNotification("ahp-session:/dup")

        PushNotifier(context, "secret").post(push(NotificationClass.NEEDS_YOU, "ahp-session:/dup"), null, sentAt = 1_000)
        Thread.sleep(300)

        assertEquals("Which branch?", checkNotNull(waitForNotification("ahp-session:/dup")).notification.extras.getString(Notification.EXTRA_TEXT))
    }

    @Test
    fun theMonitorsAlertTakesThePlaceOfAPushForTheSameAskWithoutAlertingAgain() {
        PushNotifier(context, "secret").post(push(NotificationClass.NEEDS_YOU, "ahp-session:/dup2"), null, sentAt = 1_000)
        waitForNotification("ahp-session:/dup2")

        NotificationInputNeededSink(context).post(InputNeeded("ahp-session:/dup2", "Fix the build", "Which branch?"))
        Thread.sleep(300)

        val shown = manager.activeNotifications.single { it.tag == "ahp-session:/dup2" }.notification
        assertEquals("Which branch?", shown.extras.getString(Notification.EXTRA_TEXT))
        assertTrue(shown.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
    }

    @Test
    fun aPushedStopTakesAwayTheAskPushedBeforeItAndNotOnePushedAfter() {
        val notifier = PushNotifier(context, "secret")
        notifier.post(push(NotificationClass.NEEDS_YOU, "ahp-session:/s"), null, sentAt = 2_000)
        waitForNotification("ahp-session:/s")

        notifier.settle(push(NotificationClass.FINISHED, "ahp-session:/s", ended = true), sentAt = 1_000)
        Thread.sleep(300)
        assertNotNull("a stop sent before the ask is not about it", manager.activeNotifications.firstOrNull { it.tag == "ahp-session:/s" })

        notifier.settle(push(NotificationClass.FINISHED, "ahp-session:/s", ended = true), sentAt = 3_000)
        Thread.sleep(300)
        assertNull(manager.activeNotifications.firstOrNull { it.tag == "ahp-session:/s" })
    }

    @Test
    fun theManifestDeclaresTheServiceAsDataSyncAndSpecialUseWithItsPermissions() {
        val service = context.packageManager.getServiceInfo(ComponentName(context, MonitorService::class.java), 0)
        // Foreground-service types were introduced in API 29; older systems do not record one.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            assertTrue(service.foregroundServiceType and ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC != 0)
        }
        // specialUse arrived with API 34; the service starts as it on Android 14 and later.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            assertTrue(service.foregroundServiceType and ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE != 0)
        }
        assertFalse("nothing outside the app may start it", service.exported)
        assertEquals(0, MonitorService.foregroundServiceTypeFor(Build.VERSION_CODES.O))
        assertEquals(0, MonitorService.foregroundServiceTypeFor(Build.VERSION_CODES.P))
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC, MonitorService.foregroundServiceTypeFor(Build.VERSION_CODES.Q))
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC, MonitorService.foregroundServiceTypeFor(Build.VERSION_CODES.TIRAMISU))
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE, MonitorService.foregroundServiceTypeFor(Build.VERSION_CODES.UPSIDE_DOWN_CAKE))
        val runtimeType = MonitorService.foregroundServiceTypeFor(Build.VERSION.SDK_INT)
        if (runtimeType != 0) {
            assertTrue("runtime foreground service type must be declared in the manifest", service.foregroundServiceType and runtimeType != 0)
        }

        val requested = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS).requestedPermissions.orEmpty().toSet()
        assertTrue(
            requested.containsAll(
                listOf(
                    Manifest.permission.INTERNET,
                    Manifest.permission.FOREGROUND_SERVICE,
                    Manifest.permission.FOREGROUND_SERVICE_DATA_SYNC,
                    Manifest.permission.FOREGROUND_SERVICE_SPECIAL_USE,
                    Manifest.permission.POST_NOTIFICATIONS,
                ),
            ),
        )
    }

    @Test
    fun startingTheServiceWithNothingToMonitorDoesNotCrashAndLeavesNothingBehind() {
        AndroidMonitorService(context).start()
        Thread.sleep(3_000)

        assertNull("a service with nothing to monitor must not leave its notification", manager.activeNotifications.firstOrNull { it.id == 100 })
    }
}
