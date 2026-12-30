package dev.ahpclient.push

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import dev.ahpclient.MainActivity
import dev.ahpclient.R
import dev.ahpclient.monitor.EXTRA_PUSH_HOST_ID
import dev.ahpclient.monitor.EXTRA_PUSH_SECRET
import dev.ahpclient.monitor.EXTRA_SESSION_URI
import dev.ahpclient.monitor.MonitorChannels
import dev.ahpclient.monitor.SessionNotices
import dev.ahpclient.state.NotificationClass
import dev.ahpclient.state.NotificationText
import dev.ahpclient.state.OneBuzz

/**
 * Posts what a push message decided on ([PushPost]) into the channel of its class, the ones background monitoring uses, under the same tag
 * (the session's address) and ids, so a push and a monitoring alert for one session replace each other rather than stack. What the host
 * wrote can be sensitive (a session's title), so the lock-screen version says only the class and the place.
 */
class PushNotifier(private val context: Context, private val intentSecret: String) {
    private val notices = SessionNotices(context)

    /** Takes away what [post], sent at [sentAt], says is over: the finished alert of a session that now asks, or the ask of one that has stopped. */
    fun settle(post: PushPost, sentAt: Long) {
        val uri = post.uri ?: return
        if (post.cls == NotificationClass.NEEDS_YOU) notices.clear(NotificationClass.FINISHED, uri)
        if (PushDelivery.endsAsk(post, sentAt, notices.pushSentAt(NotificationClass.NEEDS_YOU, uri))) notices.clear(NotificationClass.NEEDS_YOU, uri)
    }

    /** @param place the name of the host it came from, when this phone knows it. */
    fun post(post: PushPost, place: String?, sentAt: Long) {
        // The monitor has just told of this ask, with more of it than a push carries: a second notification would only buzz again.
        val monitored = if (post.cls == NotificationClass.NEEDS_YOU) notices.shownAt(NotificationClass.NEEDS_YOU, post.tag, byPush = false) else null
        if (OneBuzz.sameAsk(monitored, System.currentTimeMillis())) return
        MonitorChannels.ensure(context)
        val intent = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        post.hostId?.let { intent.putExtra(EXTRA_PUSH_HOST_ID, it).putExtra(EXTRA_PUSH_SECRET, intentSecret) }
        post.uri?.let { intent.putExtra(EXTRA_SESSION_URI, it) }
        val open = PendingIntent.getActivity(
            context,
            (post.hostId + post.tag).hashCode(),
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val builder = Notification.Builder(context, post.cls.channelId)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(post.title.take(PushNotice.MAX_TITLE))
            .setContentIntent(open)
            .setAutoCancel(true)
            .setCategory(if (post.cls == NotificationClass.NEEDS_YOU) Notification.CATEGORY_MESSAGE else Notification.CATEGORY_STATUS)
        post.body?.let { builder.setContentText(it.take(PushNotice.MAX_BODY)) }
        NotificationText.place(place)?.let { builder.setSubText(it) }
        notices.post(post.cls, post.tag, place, builder, sentAt)
    }
}
