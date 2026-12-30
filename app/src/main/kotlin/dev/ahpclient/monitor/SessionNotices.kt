package dev.ahpclient.monitor

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.service.notification.StatusBarNotification
import dev.ahpclient.MainActivity
import dev.ahpclient.R
import dev.ahpclient.app.ShownNotices
import dev.ahpclient.state.NotificationClass
import dev.ahpclient.state.NotificationText

/** On a notification that came by push: when the push service says it was sent. One from the app's own monitoring has none. */
private const val EXTRA_PUSH_SENT_AT = "dev.ahpclient.extra.PUSH_SENT_AT"

/** On a finished session's notification: its host's name, for the line the group is shown as. */
private const val EXTRA_PLACE = "dev.ahpclient.extra.PLACE"

/** The id a session's notification of this class is posted under, with the session's address as its tag: one of each class for a session. */
internal val NotificationClass.notificationId: Int
    get() = when (this) {
        NotificationClass.NEEDS_YOU -> 1
        NotificationClass.FINISHED -> 2
        NotificationClass.VERDICT -> 3
    }

/** What a locked phone shows in place of a notification of [cls]: the class and the place, and nothing of the session. */
internal fun lockScreenVersion(context: Context, cls: NotificationClass, place: String?): Notification =
    Notification.Builder(context, cls.channelId)
        .setSmallIcon(R.drawable.ic_notification)
        .setContentTitle(NotificationText.lockScreen(cls, place))
        .build()

/** The session notifications showing now, whether the monitor or a push posted them, and how one is posted and taken away. */
class SessionNotices(private val context: Context) : ShownNotices {
    private val manager = context.getSystemService(NotificationManager::class.java)

    private fun active(cls: NotificationClass): List<StatusBarNotification> =
        manager.activeNotifications.filter { it.id == cls.notificationId && it.tag != null && it.notification.channelId == cls.channelId }

    private fun find(cls: NotificationClass, resource: String) = active(cls).firstOrNull { it.tag == resource }

    override fun showing(cls: NotificationClass): Map<String, Long> = active(cls).associate { it.tag to it.postTime }

    /** When the notification of [cls] showing for [resource] was posted, if it came by push ([byPush]) or by the app's own monitoring (not). */
    internal fun shownAt(cls: NotificationClass, resource: String, byPush: Boolean): Long? =
        find(cls, resource)?.takeIf { it.notification.extras.containsKey(EXTRA_PUSH_SENT_AT) == byPush }?.postTime

    /** When the push behind the notification of [cls] showing for [resource] was sent; null when none is showing or it did not come by push. */
    internal fun pushSentAt(cls: NotificationClass, resource: String): Long? =
        find(cls, resource)?.notification?.extras?.takeIf { it.containsKey(EXTRA_PUSH_SENT_AT) }?.getLong(EXTRA_PUSH_SENT_AT)

    /**
     * Posts [builder] as the notification of [cls] for [tag], with its lock-screen version. [sentAt] is given for one that came by push. A
     * finished session goes into the group that is shown as one line.
     */
    internal fun post(cls: NotificationClass, tag: String, place: String?, builder: Notification.Builder, sentAt: Long? = null) {
        builder.setVisibility(Notification.VISIBILITY_PRIVATE).setPublicVersion(lockScreenVersion(context, cls, place))
        val extras = Bundle()
        if (sentAt != null) extras.putLong(EXTRA_PUSH_SENT_AT, sentAt)
        if (cls == NotificationClass.FINISHED) {
            extras.putString(EXTRA_PLACE, place)
            builder.setGroup(GROUP_FINISHED)
        }
        builder.addExtras(extras)
        if (cls != NotificationClass.FINISHED) {
            manager.notify(tag, cls.notificationId, builder.build())
            return
        }
        synchronized(leaving) {
            leaving -= tag
            manager.notify(tag, cls.notificationId, builder.build())
            group(finishedPlaces() + (tag to place))
        }
    }

    override fun clear(cls: NotificationClass, resource: String) {
        if (cls != NotificationClass.FINISHED) {
            manager.cancel(resource, cls.notificationId)
            return
        }
        synchronized(leaving) {
            val showing = finishedPlaces()
            if (resource !in showing) return
            leaving += resource
            manager.cancel(resource, cls.notificationId)
            group(showing - resource)
        }
    }

    /** The finished sessions showing, each with its host's name. The system takes one away a moment after it is asked to, so those are left out here. */
    private fun finishedPlaces(): Map<String, String?> {
        val showing = active(NotificationClass.FINISHED).associate { it.tag to it.notification.extras.getString(EXTRA_PLACE) }
        leaving.retainAll(showing.keys)
        return showing - leaving
    }

    /** The group's own line. Android shows it for two or more, and the one notification itself when there is only one. */
    private fun group(places: Map<String, String?>) {
        if (places.isEmpty()) {
            manager.cancel(GROUP_TAG, GROUP_ID)
            return
        }
        val text = NotificationText.finishedGroup(places.size)
        val place = places.values.distinct().singleOrNull()
        val open = PendingIntent.getActivity(
            context,
            GROUP_ID,
            Intent(context, MainActivity::class.java)
                .putExtra(EXTRA_OPEN_INBOX, true)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        manager.notify(
            GROUP_TAG,
            GROUP_ID,
            Notification.Builder(context, NotificationClass.FINISHED.channelId)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(text)
                .setStyle(Notification.InboxStyle().setSummaryText(text))
                .setContentIntent(open)
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .setGroup(GROUP_FINISHED)
                .setGroupSummary(true)
                .setGroupAlertBehavior(Notification.GROUP_ALERT_CHILDREN)
                .setCategory(Notification.CATEGORY_STATUS)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setPublicVersion(lockScreenVersion(context, NotificationClass.FINISHED, place))
                .build(),
        )
    }

    internal companion object {
        const val GROUP_FINISHED = "dev.ahpclient.group.FINISHED"
        const val GROUP_TAG = "hostline-finished"

        /** Not an id any session's notification, or the service (100 to 102), uses. */
        const val GROUP_ID = 103

        /** Finished notifications asked to go and perhaps not gone yet; also the lock that keeps the group's count right. */
        private val leaving = HashSet<String>()
    }
}
