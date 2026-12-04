package dev.ahpclient.push

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import dev.ahpclient.MainActivity
import dev.ahpclient.R
import dev.ahpclient.monitor.EXTRA_PUSH_HOST_ID
import dev.ahpclient.monitor.EXTRA_PUSH_SECRET
import dev.ahpclient.monitor.EXTRA_SESSION_URI
import dev.ahpclient.monitor.MonitorChannels
import dev.ahpclient.monitor.NotificationFinishedSink
import dev.ahpclient.monitor.NotificationInputNeededSink

/**
 * Posts what a push message decided on ([PushPost]) into the channels background monitoring uses, under the same tag (the session's
 * address) and ids, so a push and a monitoring alert for one session replace each other rather than stack. What the host wrote can be
 * sensitive (a session's title), so the lock-screen version says only that a session needs you or finished.
 */
class PushNotifier(private val context: Context, private val intentSecret: String) {
    private val manager = context.getSystemService(NotificationManager::class.java)

    fun post(post: PushPost) {
        MonitorChannels.ensure(context)
        val channel = if (post.needsInput) MonitorChannels.INPUT_NEEDED else MonitorChannels.FINISHED
        val id = if (post.needsInput) NotificationInputNeededSink.NOTIFICATION_ID else NotificationFinishedSink.NOTIFICATION_ID
        val intent = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        post.hostId?.let { intent.putExtra(EXTRA_PUSH_HOST_ID, it).putExtra(EXTRA_PUSH_SECRET, intentSecret) }
        post.uri?.let { intent.putExtra(EXTRA_SESSION_URI, it) }
        val open = PendingIntent.getActivity(
            context,
            (post.hostId + post.tag).hashCode(),
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val lockScreen = Notification.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(if (post.needsInput) PUBLIC_NEEDS_INPUT else PUBLIC_FINISHED)
            .build()
        val builder = Notification.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(post.title.take(PushNotice.MAX_TITLE))
            .setContentIntent(open)
            .setAutoCancel(true)
            .setCategory(if (post.needsInput) Notification.CATEGORY_MESSAGE else Notification.CATEGORY_STATUS)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(lockScreen)
        post.body?.let { builder.setContentText(it.take(PushNotice.MAX_BODY)) }
        manager.notify(post.tag, id, builder.build())
    }

    private companion object {
        const val PUBLIC_NEEDS_INPUT = "A session needs your input"
        const val PUBLIC_FINISHED = "A session finished"
    }
}
