package dev.ahpclient.monitor

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.net.Uri
import dev.ahpclient.MainActivity
import dev.ahpclient.R
import dev.ahpclient.app.FinishedSink
import dev.ahpclient.app.InputNeededSink
import dev.ahpclient.app.MonitorProblemSink
import dev.ahpclient.state.ApprovalTarget
import dev.ahpclient.state.AskChoice
import dev.ahpclient.state.NotificationDecisions
import dev.ahpclient.state.FinishedSession
import dev.ahpclient.state.FinishedText
import dev.ahpclient.state.InputNeeded
import dev.ahpclient.state.NotificationClass
import dev.ahpclient.state.NotificationText
import dev.ahpclient.state.OneBuzz
import dev.ahpclient.state.QuestionTarget

/** The extra that carries the session a notification points at. The app only opens it if the host lists that session. */
const val EXTRA_SESSION_URI = "dev.ahpclient.extra.SESSION_URI"

/**
 * The extra a push notification adds beside [EXTRA_SESSION_URI]: the host whose key opened the message. The app connects to that host if it
 * is not, and opens the session only if that host lists it; with no session (or one it does not list) it shows that host's inbox.
 */
const val EXTRA_PUSH_HOST_ID = "dev.ahpclient.extra.PUSH_HOST_ID"

/** Carried with [EXTRA_PUSH_HOST_ID]: this install's own secret, so only this app's own push notification can ask for a host to be connected to. */
const val EXTRA_PUSH_SECRET = "dev.ahpclient.extra.PUSH_SECRET"

/** The extra that asks the activity to return to the inbox rather than staying on an open session. */
const val EXTRA_OPEN_INBOX = "dev.ahpclient.extra.OPEN_INBOX"

/**
 * The app's channels: one for each [NotificationClass], and the two monitoring needs for itself. "Finished" used to make a sound. Creating a
 * channel again with a lower importance makes it silent on a phone where the person has changed nothing about it; where they have, Android
 * keeps what they set.
 */
object MonitorChannels {
    const val MONITOR = "monitor"
    const val PROBLEM = "monitor_problem"

    private fun importanceOf(cls: NotificationClass): Int = when (cls) {
        NotificationClass.NEEDS_YOU -> NotificationManager.IMPORTANCE_HIGH
        NotificationClass.VERDICT -> NotificationManager.IMPORTANCE_DEFAULT
        NotificationClass.FINISHED -> NotificationManager.IMPORTANCE_LOW
    }

    fun ensure(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(MONITOR, "Background monitoring", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Shown while the app keeps watching your sessions with the screen off."
            },
        )
        NotificationClass.entries.forEach { cls ->
            manager.createNotificationChannel(NotificationChannel(cls.channelId, cls.label, importanceOf(cls)).apply { description = cls.description })
        }
        manager.createNotificationChannel(
            NotificationChannel(PROBLEM, "Monitoring problems", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "Background monitoring stopped, or could not start. Tap to open the app and resume it."
            },
        )
    }
}

/**
 * The one warning that background monitoring is not running: "Monitoring stopped", from the periodic check, or "could not start", from
 * the coordinator. It has a fixed id so a second one replaces the first, makes a sound only the first time, and opens the app when
 * tapped, which connects again when monitoring is on. Nothing in it is sensitive.
 */
class NotificationMonitorProblemSink(private val context: Context) : MonitorProblemSink {
    private val manager = context.getSystemService(NotificationManager::class.java)

    override fun post(text: String) {
        MonitorChannels.ensure(context)
        val open = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        manager.notify(
            NOTIFICATION_ID,
            Notification.Builder(context, MonitorChannels.PROBLEM)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(text)
                .setContentIntent(open)
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_STATUS)
                .build(),
        )
    }

    override fun clear() {
        manager.cancel(NOTIFICATION_ID)
    }

    internal companion object {
        /** Not an id the service uses for its own notifications (100 and 101). */
        const val NOTIFICATION_ID = 102
    }
}

/**
 * One notification per session that starts waiting on the user, posted by tag so it can be replaced or cleared when the
 * question goes away. The title names what kind of ask it is and the host it is on. The body is what the session is waiting for (the
 * question, or the tool to approve) with the session title beside it; when that could not be read in time it is the title alone. Both
 * can be sensitive, so a phone set to hide sensitive content shows only the class and the host. When a push for the same ask came just
 * before, this takes its place without a second buzz.
 *
 * When what it waits for is one tool call and the app may act for the user ([canDecide]), the notification also has a button to refuse it, or
 * for a single free-text question a field to answer it. It never offers an approval, which is made in the app ([NotificationDecisions]
 * says why, and holds these rules). The lock screen version has no buttons, since it does not show what they would decide. A button
 * carries only which call and option to refuse; the live chat is what says whether it still can be.
 */
class NotificationInputNeededSink(
    private val context: Context,
    /** Asked each time one is posted: only while the user has allowed the app to act for them are buttons offered. */
    private val canDecide: () -> Boolean = { false },
) : InputNeededSink {
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val notices = SessionNotices(context)

    override fun post(request: InputNeeded) {
        MonitorChannels.ensure(context)
        val open = PendingIntent.getActivity(
            context,
            request.resource.hashCode(),
            Intent(context, MainActivity::class.java)
                .putExtra(EXTRA_SESSION_URI, request.resource)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val pushed = notices.shownAt(NotificationClass.NEEDS_YOU, request.resource, byPush = true)
        val builder = Notification.Builder(context, NotificationClass.NEEDS_YOU.channelId)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(NotificationText.needsYou(request))
            .setContentText(request.detail ?: request.title)
            .setContentIntent(open)
            .setAutoCancel(true)
            .setOnlyAlertOnce(OneBuzz.sameAsk(pushed, System.currentTimeMillis()))
            .setCategory(Notification.CATEGORY_MESSAGE)
        request.detail?.let { detail ->
            builder.setSubText(request.title).setStyle(Notification.BigTextStyle().bigText(NotificationDecisions.body(request) ?: detail))
        }
        if (canDecide()) {
            request.approval?.let { target ->
                NotificationDecisions.refusal(request)?.let { builder.addAction(refusalAction(request.resource, target, it)) }
            }
            NotificationDecisions.answer(request)?.let { builder.addAction(answerAction(request.resource, it, request.place)) }
        }
        notices.post(NotificationClass.NEEDS_YOU, request.resource, request.place, builder)
    }

    override fun clear(resource: String) = notices.clear(NotificationClass.NEEDS_YOU, resource)

    /**
     * Replaces the notification after an inline reply is sent with [status] ("Sent", or why it could not be sent), so the
     * system's sending spinner stops. It keeps the session's tag and id, so when the host's echo clears the waiting state the
     * notification is removed as usual. A locked phone shows the class and [place] only, not the status.
     */
    fun postReplyStatus(resource: String, status: String, place: String? = null) {
        MonitorChannels.ensure(context)
        // Some Android notification services keep the original content text when a post is replaced under the same tag/id.
        // Cancel first so the status is observable immediately and the reply affordance cannot remain on the old notification.
        manager.cancel(resource, NotificationClass.NEEDS_YOU.notificationId)
        val open = PendingIntent.getActivity(
            context,
            resource.hashCode(),
            Intent(context, MainActivity::class.java)
                .putExtra(EXTRA_SESSION_URI, resource)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        notices.post(
            NotificationClass.NEEDS_YOU,
            resource,
            place,
            Notification.Builder(context, NotificationClass.NEEDS_YOU.channelId)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(NotificationText.lockScreen(NotificationClass.NEEDS_YOU, place))
                .setContentText(status)
                .setContentIntent(open)
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_MESSAGE),
        )
    }

    private fun answerAction(resource: String, target: QuestionTarget, place: String?): Notification.Action {
        val icon = Icon.createWithResource(context, R.drawable.ic_notification)
        val intent = Intent(context, AnswerReceiver::class.java)
            .setAction(ACTION_ANSWER_QUESTION)
            .putExtra(EXTRA_SESSION_URI, resource)
            .putExtra(EXTRA_CHAT_URI, target.chat)
            .putExtra(EXTRA_REQUEST_ID, target.requestId)
            .putExtra(EXTRA_HOST_NAME, place)
            .setData(
                Uri.Builder()
                    .scheme("ahp-decision")
                    .authority("answer")
                    .appendQueryParameter("session", resource)
                    .appendQueryParameter("chat", target.chat)
                    .appendQueryParameter("request", target.requestId)
                    .build(),
            )
        // Android requires FLAG_MUTABLE so the system can attach the RemoteInput bundle; the component is explicit and unexported.
        val pending = PendingIntent.getBroadcast(
            context,
            0,
            intent,
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val input = RemoteInput.Builder(KEY_TEXT_REPLY).setLabel("Answer").build()
        return Notification.Action.Builder(icon, "Answer", pending).addRemoteInput(input).build()
    }

    private fun refusalAction(resource: String, target: ApprovalTarget, refusal: AskChoice): Notification.Action {
        val pending = PendingIntent.getBroadcast(
            context,
            0,
            refusalIntent(resource, target, refusal.optionId),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Action.Builder(Icon.createWithResource(context, R.drawable.ic_notification), refusal.label, pending).build()
    }

    /**
     * Android treats two intents that differ only in their extras as the same one, so a second notification's buttons would
     * overwrite the first's. The data address differs for every session, call and option, which keeps each button its own.
     */
    private fun refusalIntent(resource: String, target: ApprovalTarget, optionId: String?): Intent =
        Intent(context, DecisionReceiver::class.java)
            .setAction(ACTION_DENY_TOOL_CALL)
            .putExtra(EXTRA_CHAT_URI, target.chat)
            .putExtra(EXTRA_TOOL_CALL_ID, target.toolCallId)
            .apply { if (optionId != null) putExtra(EXTRA_OPTION_ID, optionId) }
            .setData(
                Uri.Builder()
                    .scheme("ahp-decision")
                    .authority("deny")
                    .appendQueryParameter("session", resource)
                    .appendQueryParameter("chat", target.chat)
                    .appendQueryParameter("call", target.toolCallId)
                    .apply { if (optionId != null) appendQueryParameter("option", optionId) }
                    .build(),
            )
}

/**
 * One notification per session that has stopped working, posted by tag so it is replaced if the session finishes again and can
 * be taken away when it starts working. They are silent, and several are grouped into one line ([SessionNotices]). The title is the
 * session's and the text says the result and how long it took; both can be sensitive, so the lock-screen version says only the class and
 * the host. Tapping it opens the session. There are no buttons: nothing here is waiting on a decision.
 */
class NotificationFinishedSink(private val context: Context) : FinishedSink {
    private val notices = SessionNotices(context)

    override fun post(finished: FinishedSession) {
        MonitorChannels.ensure(context)
        val open = PendingIntent.getActivity(
            context,
            finished.resource.hashCode(),
            Intent(context, MainActivity::class.java)
                .putExtra(EXTRA_SESSION_URI, finished.resource)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val builder = Notification.Builder(context, NotificationClass.FINISHED.channelId)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(finished.title.take(MAX_TITLE))
            .setContentText(FinishedText.detail(finished))
            .setContentIntent(open)
            .setAutoCancel(true)
            .setCategory(Notification.CATEGORY_STATUS)
        NotificationText.place(finished.place)?.let { builder.setSubText(it) }
        notices.post(NotificationClass.FINISHED, finished.resource, finished.place, builder)
    }

    override fun clear(resource: String) = notices.clear(NotificationClass.FINISHED, resource)

    private companion object {
        const val MAX_TITLE = 120
    }
}
