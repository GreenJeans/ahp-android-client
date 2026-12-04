package dev.ahpclient.push

import dev.ahpclient.ahp.PushProtocol

/** What the Notifications switch in Settings shows for the connected host. */
data class PushToggleView(
    val checked: Boolean,
    /** Whether the switch can be moved now. Off it can always be turned, so a consent given can always be taken back. */
    val enabled: Boolean,
    /** The words under the switch: what it does, or why it cannot be turned on. */
    val hint: String,
    /** A line about where registration stands, when there is one to say. */
    val status: String? = null,
    /** Something the person can copy and hand to the host's operator, when there is one. */
    val copyable: String? = null,
)

/**
 * The words and state of the Notifications switch. Pure, so every reason is tested: the switch is shown disabled with its reason, never
 * hidden, when the host cannot push ([PushStatus.HostTooOld]), the phone blocks notifications, Pro is locked, or the phone has no push service.
 */
object PushToggle {
    const val HINT_ON = "On: this host tells this phone when one of your sessions needs you, finishes or fails, even with the app closed. It covers " +
        "every session of yours on this host. The alert passes through Hostline's push relay and Google's push service, encrypted so " +
        "neither can read it. If this phone's push address changes, alerts pause until the app next connects to this host."
    const val HINT_OFF = "Off: this host does not push to this phone."
    const val NEEDS_HOST = "Connect to a host to choose."
    const val NEEDS_NEWER_HOST = "Needs ahpd 0.16+ with push (@ahpd/push) on this host."
    const val NEEDS_PERMISSION = "Notifications are blocked for this app. Allow them in Android settings first."
    const val NEEDS_PRO = "Requires Pro."
    const val NO_PUSH_SERVICE = "This phone has no Google Play services, so a host cannot push to it. Turn on \"Monitor in background\" instead."
    const val NOT_ALLOWED = "This host doesn't let you get notifications."
    const val RELAY_NOT_ALLOWED = "This host does not allow Hostline's push relay yet. Ask its operator to add this to @ahpd/push's options:"

    fun view(
        connected: Boolean,
        on: Boolean,
        hostOffers: Boolean,
        notificationsAllowed: Boolean,
        proUnlocked: Boolean,
        pushServiceAvailable: Boolean,
        status: PushStatus?,
    ): PushToggleView {
        val blocked = when {
            !connected -> NEEDS_HOST
            !proUnlocked -> NEEDS_PRO
            !pushServiceAvailable -> NO_PUSH_SERVICE
            !hostOffers && status != PushStatus.Registered -> NEEDS_NEWER_HOST
            !notificationsAllowed -> NEEDS_PERMISSION
            else -> null
        }
        if (!on) return PushToggleView(checked = false, enabled = blocked == null, hint = blocked ?: HINT_OFF)
        // On: it can be turned off whatever else holds (Pro gone, notifications blocked), while the host is connected, so the device is taken
        // back on that host's connection rather than left registered there.
        val line = when (status) {
            null, PushStatus.Off -> null
            PushStatus.Working -> "Registering…"
            PushStatus.Registered -> "Registered on this host."
            PushStatus.HostTooOld -> NEEDS_NEWER_HOST
            PushStatus.NotAllowedByHost -> NOT_ALLOWED
            PushStatus.RelayNotAllowed -> RELAY_NOT_ALLOWED
            PushStatus.NoPushService -> NO_PUSH_SERVICE
            is PushStatus.Failed -> status.message
        }
        return PushToggleView(
            checked = true,
            enabled = connected,
            hint = if (!notificationsAllowed) NEEDS_PERMISSION else HINT_ON,
            status = line,
            copyable = if (status == PushStatus.RelayNotAllowed) PushProtocol.RELAY_HOSTS_SNIPPET else null,
        )
    }
}
