package dev.ahpclient.monitor

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import dev.ahpclient.MainActivity
import dev.ahpclient.R
import dev.ahpclient.clienttools.Notifier
import dev.ahpclient.clienttools.SessionLinks
import dev.ahpclient.phone.PhoneDecisionRequest
import java.util.concurrent.atomic.AtomicInteger

/*
 * What the phone's tools put in the notification shade (nexus docs/proposals/2026-11-08-hostline-nexus-integration-spec.md, 5 and M13): a short message
 * an agent sent with phone_notify, and the notice that a Nexus approval is waiting. Both carry text an agent or a gate wrote, so it is shown as plain
 * text, cut short, and never as anything the person could mistake for the app or the system. A notification can do one thing: open the app (at a
 * session, for a message that names one).
 */

/**
 * Shows one notification for each `phone_notify` call. Posted only when the person can see it: with notifications blocked for the app, with the
 * permission not granted (Android 13 and later), or with this channel switched off, nothing is posted and the call reports it was not delivered.
 * The text has already passed [dev.ahpclient.clienttools.PhoneTools.plain]; the link, when there is one, has passed the check for a session link.
 */
class NotificationPhoneNotifier(
    private val context: Context,
    /** Builds what a tap starts. Replaceable so a test can see which session a message points at; the app always uses [openAppIntent]. */
    private val openIntent: (Context, String?) -> Intent = ::openAppIntent,
) : Notifier {
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val counter = AtomicInteger()

    override suspend fun show(title: String, body: String, sessionLink: String?): Boolean {
        MonitorChannels.ensure(context)
        if (!visible(context, manager, MonitorChannels.PHONE_NOTIFY)) return false
        val sessionUri = sessionLink?.let(SessionLinks::toSessionUri)
        // A link that names no session is not shown as if it did: the tool checks it first, and this is the second look.
        if (sessionLink != null && sessionUri == null) return false
        val id = FIRST_ID + Math.floorMod(counter.getAndIncrement(), SLOTS)
        val open = PendingIntent.getActivity(
            context,
            id,
            openIntent(context, sessionUri),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val lockScreen = Notification.Builder(context, MonitorChannels.PHONE_NOTIFY)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(PUBLIC_TITLE)
            .build()
        manager.notify(
            TAG,
            id,
            Notification.Builder(context, MonitorChannels.PHONE_NOTIFY)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(Notification.BigTextStyle().bigText(body))
                // Said on every one, so what an agent wrote cannot pass for a message from the app.
                .setSubText(FROM_AN_AGENT)
                .setContentIntent(open)
                .setAutoCancel(true)
                .setCategory(Notification.CATEGORY_MESSAGE)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setPublicVersion(lockScreen)
                .build(),
        )
        return true
    }

    companion object {
        const val TAG = "phone_notify"
        const val FROM_AN_AGENT = "From an agent"
        const val PUBLIC_TITLE = "An agent sent you a message"

        /** Distinct from the ids of the other notifications of the app, with room for the most one session may send in a while (five) from several sessions. */
        private const val FIRST_ID = 1000
        private const val SLOTS = 64
    }
}

/**
 * The notice that a Nexus approval waits for the person: one per gate, taken away when the gate is decided, dismissed, or runs out. Tapping it opens the
 * app, which shows the decision card. The lock-screen version says only that an approval waits.
 */
class NotificationDecisionNotice(private val context: Context) {
    private val manager = context.getSystemService(NotificationManager::class.java)

    fun post(request: PhoneDecisionRequest) {
        MonitorChannels.ensure(context)
        if (!visible(context, manager, MonitorChannels.PHONE_DECISION)) return
        val open = PendingIntent.getActivity(
            context,
            request.gateId.hashCode(),
            openAppIntent(context, sessionUri = null),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val lockScreen = Notification.Builder(context, MonitorChannels.PHONE_DECISION)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(PUBLIC_TITLE)
            .build()
        manager.notify(
            request.gateId,
            NOTIFICATION_ID,
            Notification.Builder(context, MonitorChannels.PHONE_DECISION)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(TITLE)
                .setContentText(request.title)
                .setSubText(if (request.rows.size == 1) "1 item" else "${request.rows.size} items")
                .setContentIntent(open)
                .setAutoCancel(true)
                .setCategory(Notification.CATEGORY_MESSAGE)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setPublicVersion(lockScreen)
                .build(),
        )
    }

    fun clear(request: PhoneDecisionRequest) {
        manager.cancel(request.gateId, NOTIFICATION_ID)
    }

    companion object {
        const val TITLE = "An approval is waiting for you"
        const val PUBLIC_TITLE = "An approval is waiting"

        /** Not an id another notification of the app uses (1 and 2 per session, 100 to 102, and the 1000s of phone_notify). */
        const val NOTIFICATION_ID = 4
    }
}

/**
 * What a tap on one of these notifications starts: the app, and when [sessionUri] is given, that session (the app only opens a session its host lists).
 * Nothing else is ever carried: a notification cannot make the app do anything but open.
 */
internal fun openAppIntent(context: Context, sessionUri: String?): Intent =
    Intent(context, MainActivity::class.java)
        .apply { if (sessionUri != null) putExtra(EXTRA_SESSION_URI, sessionUri) }
        .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)

/** Whether the person would see a notification on [channel]: the app is allowed to post (and on Android 13 and later has the permission), and the channel is not switched off. */
private fun visible(context: Context, manager: NotificationManager, channel: String): Boolean {
    val permitted = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    return shouldShow(permitted, manager.areNotificationsEnabled(), manager.getNotificationChannel(channel)?.importance)
}

/** All three must hold. A channel the system does not know is not switched off; one the person switched off has importance none. */
internal fun shouldShow(permitted: Boolean, enabled: Boolean, channelImportance: Int?): Boolean =
    permitted && enabled && channelImportance != NotificationManager.IMPORTANCE_NONE
