package dev.ahpclient.monitor

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.os.Bundle
import android.os.SystemClock
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After
import android.content.ComponentName
import android.content.Intent
import android.os.Build
import android.service.notification.StatusBarNotification
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ahpclient.state.ApprovalTarget
import dev.ahpclient.state.DecisionOption
import dev.ahpclient.state.InputNeeded
import dev.ahpclient.state.QuestionTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Deny on a notification: when it exists, that there is never an Approve, that no button can reach another's call, and that nothing outside the app can press it. */
@RunWith(AndroidJUnit4::class)
class NotificationDecisionInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val manager = context.getSystemService(NotificationManager::class.java)

    private val target = ApprovalTarget("ahp-chat://default/x", "call-1")

    private val withOptions = target.copy(
        options = listOf(
            DecisionOption("o-no", "Skip", approves = false),
            DecisionOption("o-once", "Allow once", approves = true),
            DecisionOption("o-session", "Allow in this session", approves = true),
        ),
    )

    // Cancelling is asynchronous, so a notification from an earlier test may still be up: every test uses tags of its own.
    private val run = System.nanoTime()
    private val postedTags = mutableSetOf<String>()

    private fun tag(name: String) = "ahp-session:/$run-$name".also { postedTags += it }



    @Before
    fun allowNotifications() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        // Do not call manager.cancelAll(); clean up only the tags posted by this test in @After.
    }

    @After
    fun clearPostedNotifications() {
        val sink = NotificationInputNeededSink(context)
        postedTags.forEach(sink::clear)
    }

    private fun shown(tag: String): StatusBarNotification {
        repeat(30) {
            manager.activeNotifications.firstOrNull { it.tag == tag }?.let { return it }
            Thread.sleep(100)
        }
        error("the notification was never posted")
    }

    private fun titles(notification: Notification): List<String> = notification.actions.orEmpty().map { it.title.toString() }

    private fun post(resource: String, approval: ApprovalTarget?, canDecide: Boolean = true, cut: Boolean = false): Notification {
        val unique = tag(resource.removePrefix("ahp-session:/"))
        NotificationInputNeededSink(context, canDecide = { canDecide }).post(InputNeeded(unique, "Fix the build", "Run command: Run the tests", approval, detailCut = cut))
        return shown(unique).notification
    }

    @Test
    fun aPlainToolCallHasDenyAndNeverApproveAndSaysWhereToApprove() {
        val notification = post("ahp-session:/a", target)

        assertEquals(listOf("Deny"), titles(notification))
        assertTrue(notification.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString().endsWith("Open the app to approve."))
        assertEquals("the lock screen version hides the request, so it decides nothing", emptyList<String>(), titles(checkNotNull(notification.publicVersion)))
    }

    @Test
    fun noButtonsBesideWordsThatWereCut() {
        assertEquals(emptyList<String>(), titles(post("ahp-session:/a", target, cut = true)))
    }

    @Test
    fun noButtonsWhileTheAppIsNotAllowedToActForTheUser() {
        val notification = post("ahp-session:/a", target, canDecide = false)

        assertEquals(emptyList<String>(), titles(notification))
        assertEquals(emptyList<String>(), titles(checkNotNull(notification.publicVersion)))
    }

    @Test
    fun noButtonsWhenThereIsNoSingleToolCallToDecide() {
        val notification = post("ahp-session:/a", approval = null)

        assertEquals(emptyList<String>(), titles(notification))
        assertEquals(emptyList<String>(), titles(checkNotNull(notification.publicVersion)))
    }

    @Test
    fun theLockScreenVersionStillHidesWhatTheSessionIsWaitingFor() {
        val lockScreen = checkNotNull(post("ahp-session:/a", target).publicVersion)

        val everything = lockScreen.extras.keySet().mapNotNull { lockScreen.extras.get(it)?.toString() }.joinToString("\n")
        assertFalse(everything.contains("Run the tests"))
        assertFalse(everything.contains("Fix the build"))
    }

    @Test
    fun theButtonsOfOneNotificationNeverReachAnothersToolCall() {
        val first = post("ahp-session:/a", target)
        val otherSession = post("ahp-session:/b", target.copy(chat = "ahp-chat://default/y"))
        val sameSessionOtherCall = post("ahp-session:/a2", target.copy(toolCallId = "call-2"))

        val buttons = listOf(first, otherSession, sameSessionOtherCall).map { it.actions.single().actionIntent }
        assertEquals("each button is its own", 3, buttons.toSet().size)
    }

    @Test
    fun ofTheHostsOwnOptionsOnlyTheRefusalIsAButtonInItsWords() {
        assertEquals(listOf("Skip"), titles(post("ahp-session:/a", withOptions)))
    }

    @Test
    fun aRefusalOptionIsItsOwnButtonAndNeverAnotherNotificationsButton() {
        val buttons = listOf(withOptions, withOptions.copy(toolCallId = "call-2"), target).mapIndexed { index, it -> post("ahp-session:/a$index", it).actions.single().actionIntent }

        assertEquals("three buttons, three different intents", 3, buttons.toSet().size)
    }

    @Test
    fun noOptionButtonsWhileTheAppIsNotAllowedToActForTheUser() {
        assertEquals(emptyList<String>(), titles(post("ahp-session:/a", withOptions, canDecide = false)))
    }

    @Test
    fun postingTheSameCallAgainKeepsTheSameButtonsRatherThanAddingMore() {
        val before = post("ahp-session:/a", target)
        val after = post("ahp-session:/a", target)

        assertEquals(before.actions[0].actionIntent, after.actions[0].actionIntent)
        assertEquals(1, manager.activeNotifications.count { it.tag == tag("a") })
    }

    @Test
    fun nothingOutsideTheAppCanPressDenyOrAnswer() {
        val receiver = context.packageManager.getReceiverInfo(ComponentName(context, DecisionReceiver::class.java), 0)

        assertFalse("another app must not be able to send Deny", receiver.exported)
        val answerReceiver = context.packageManager.getReceiverInfo(ComponentName(context, AnswerReceiver::class.java), 0)
        assertFalse("another app must not be able to send an answer", answerReceiver.exported)
    }

    private val questionTarget = QuestionTarget("ahp-chat:/c1", "req-1")

    private fun postQuestion(session: String, question: QuestionTarget? = questionTarget, canDecide: Boolean = true): Notification {
        val unique = tag(session)
        NotificationInputNeededSink(context, canDecide = { canDecide }).post(InputNeeded(unique, "Color preference", "Which season do you prefer?", question = question))
        return shown(unique).notification
    }

    @Test
    fun aSingleTextQuestionHasAnAnswerFieldOnlyWhenTheAppMayActForTheUser() {
        val allowed = postQuestion("q-allowed", canDecide = true)
        assertEquals(listOf("Answer"), titles(allowed))
        assertEquals(emptyList<String>(), titles(checkNotNull(allowed.publicVersion)))
        val remoteInput = allowed.actions.single().remoteInputs?.singleOrNull()
        assertEquals(KEY_TEXT_REPLY, remoteInput?.resultKey)

        val readOnly = postQuestion("q-readonly", canDecide = false)
        assertEquals(emptyList<String>(), titles(readOnly))

        val sink = NotificationInputNeededSink(context, canDecide = { true })
        sink.postReplyStatus(tag("q-allowed"), "Sent")
        val deadline = SystemClock.uptimeMillis() + 5_000
        var updated: Notification? = null
        while (SystemClock.uptimeMillis() < deadline) {
            updated = manager.activeNotifications.firstOrNull { it.tag == tag("q-allowed") }?.notification
            if (updated?.extras?.getString(Notification.EXTRA_TEXT) == "Sent") break
            SystemClock.sleep(50)
        }
        assertEquals("Sent", updated?.extras?.getString(Notification.EXTRA_TEXT))
        assertEquals(emptyList<String>(), titles(checkNotNull(updated)))
    }

    @Test
    fun denyAndAnswerNotificationButtonsRunThroughTheirReceiversWithinBudget() {
        val approvalNotification = post("ahp-session:/d-receiver", target)
        val denyDone = CountDownLatch(1)
        val denyStart = System.nanoTime()
        approvalNotification.actions[0].actionIntent.send(
            context,
            0,
            null,
            PendingIntent.OnFinished { _, _, _, _, _ -> denyDone.countDown() },
            null,
        )
        assertTrue("DecisionReceiver must finish within its 12 s budget", denyDone.await(13, TimeUnit.SECONDS))
        val denyMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - denyStart)
        assertTrue("DecisionReceiver finished in ${denyMs}ms", denyMs <= 12_500L)

        val questionNotification = postQuestion("q-receiver", canDecide = true)
        val fillIn = Intent()
        RemoteInput.addResultsToIntent(
            questionNotification.actions.single().remoteInputs,
            fillIn,
            Bundle().apply { putCharSequence(KEY_TEXT_REPLY, "Autumn") },
        )
        val answerDone = CountDownLatch(1)
        questionNotification.actions.single().actionIntent.send(
            context,
            0,
            fillIn,
            PendingIntent.OnFinished { _, _, _, _, _ -> answerDone.countDown() },
            null,
        )
        assertTrue("AnswerReceiver must finish within its 12 s budget", answerDone.await(13, TimeUnit.SECONDS))
        val updated = checkNotNull(manager.activeNotifications.firstOrNull { it.tag == tag("q-receiver") }).notification
        val statusText = updated.extras.getString(Notification.EXTRA_TEXT).orEmpty()
        assertNotEquals("Which season do you prefer?", statusText)
        assertFalse("must never claim Sent when the synthetic question does not exist", statusText == "Sent")
        assertEquals(emptyList<String>(), titles(updated))
    }
}
