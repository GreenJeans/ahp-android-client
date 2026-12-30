package dev.ahpclient.app

import dev.ahpclient.platform.Instant
import dev.ahpclient.state.FinishedChoices
import dev.ahpclient.state.HostChoices
import dev.ahpclient.state.RelativeTime

/** The groups of Settings, in the order they are shown: by task, and each setting in one of them only. */
enum class SettingsGroup(val title: String) {
    NOTIFICATIONS("Notifications"),
    ACCOUNTS("Accounts"),
    APPEARANCE("Appearance"),
    INTERACTION("Interaction"),
    ABOUT("About, legal and Pro"),
}

/** The words under a host's own switches, so they are tested without a phone. */
object HostAlertText {
    const val PUSH_NONE = "No push recorded from this host yet."
    const val PUSH_NOT_RECORDED = "This device does not record when a push last arrived."

    /** @param shown whether this is the host the app shows: with several connected, only that one is monitored. */
    fun monitor(on: Boolean, notificationsAllowed: Boolean, proUnlocked: Boolean, shown: Boolean): String = when {
        !proUnlocked -> "Requires Pro."
        !on -> "Off: updates only while open."
        !notificationsAllowed -> "On, but notifications are blocked in Android settings."
        !shown -> "On, but only the host shown is monitored. Show this host to monitor it."
        else -> "On: stays connected and notifies you when a session needs you."
    }

    /** @param heard whether anything tells this phone that a session stopped: monitoring, or the host's push. */
    fun finishedAll(on: Boolean, heard: Boolean, proUnlocked: Boolean): String = when {
        !proUnlocked -> "Requires Pro."
        on && heard -> "On: you are told when a session stops."
        on -> "On, but needs Monitor in background or this host's notifications."
        else -> "Off: per-session alerts only."
    }

    /** When a push last arrived from a host: a switch that says "on" over a path nothing comes through must not look healthy. */
    fun lastPush(arrivals: PushArrivals, hostId: String, now: Instant): String = when (arrivals) {
        PushArrivals.NotRecorded -> PUSH_NOT_RECORDED
        is PushArrivals.Recorded -> arrivals.last[hostId]?.let { "Last push arrived ${ago(it, now)}." } ?: PUSH_NONE
    }

    private val AGE = Regex("\\d+[mhd]")

    internal fun ago(then: Instant, now: Instant): String {
        val age = RelativeTime.format(then, now)
        return when {
            age == "now" -> "just now"
            AGE.matches(age) -> "$age ago"
            else -> "on $age"
        }
    }
}

/** When a push last arrived from each host, by host id, or that this platform cannot tell. */
sealed interface PushArrivals {
    data object NotRecorded : PushArrivals

    data class Recorded(val last: Map<String, Instant> = emptyMap()) : PushArrivals
}

/** One host in Settings › Notifications: a way to its switches, which are on the host itself, and what they are set to now. */
data class HostAlertRow(val hostId: String, val name: String, val summary: String)

/**
 * The hosts Settings › Notifications lists: the connected ones, then the ones added by address, then the account's tunnel hosts, each once.
 * They are links, not switches: every switch has one owner, the host.
 */
object HostAlertRows {
    fun of(
        connected: List<HostRef>,
        catalog: HostCatalog,
        monitoring: HostChoices,
        finished: FinishedChoices,
        pushOn: Set<String>,
        arrivals: PushArrivals,
        proUnlocked: Boolean,
        now: Instant,
    ): List<HostAlertRow> {
        val known = connected.map { it.id to it.name } +
            catalog.direct.map { it.host.id to it.host.name } +
            (catalog.list as? HostList.Loaded)?.hosts.orEmpty().map { it.tunnel.tunnelId to it.tunnel.name }
        return known.distinctBy { it.first }.map { (id, name) ->
            HostAlertRow(id, name, if (proUnlocked) summary(id, monitoring, finished, pushOn, arrivals, now) else "Requires Pro")
        }
    }

    private fun summary(id: String, monitoring: HostChoices, finished: FinishedChoices, pushOn: Set<String>, arrivals: PushArrivals, now: Instant): String {
        val monitored = monitoring.isOn(id)
        val parts = listOfNotNull(
            if (id in pushOn) "Push on" + pushAge(id, arrivals, now) else null,
            if (monitored) "Monitored" else null,
            if (finished.all.isOn(id)) (if (monitored || id in pushOn) "Finished alerts on" else "Finished alerts need monitoring or push") else null,
        )
        return if (parts.isEmpty()) "All off" else parts.joinToString(" · ")
    }

    private fun pushAge(id: String, arrivals: PushArrivals, now: Instant): String = when (arrivals) {
        PushArrivals.NotRecorded -> ""
        is PushArrivals.Recorded -> arrivals.last[id]?.let { ", last arrived ${HostAlertText.ago(it, now)}" } ?: ", none recorded yet"
    }
}
