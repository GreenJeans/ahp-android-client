package dev.ahpclient.app

import dev.ahpclient.platform.Synchronized

/**
 * The "Monitor in background" switch. Turning it on starts a foreground service that posts a persistent notification at
 * once. Android drops a foreground-service notification posted while the notification permission is missing, and it does
 * not appear until the app posts it again, which here can be a long wait (observed: about 23 minutes). So the
 * permission is asked for first, and monitoring starts only after the answer. A "no" still turns monitoring on:
 * keeping the connection alive works without alerts, and the screen says that alerts are off.
 *
 * The switch is each host's own. The question is asked once however many hosts are turned on while it shows, and the answer applies to all
 * of them.
 *
 * [askForPermission] must call its argument once the user has answered, whichever way.
 */
class MonitorToggle(
    private val permissionGranted: () -> Boolean,
    private val askForPermission: (onAnswered: () -> Unit) -> Unit,
    private val apply: (hostId: String, on: Boolean) -> Unit,
) {
    /** The hosts waiting for the answer; empty while nothing is being asked. */
    private val asking = LinkedHashSet<String>()

    /** A question is on screen, even if every host it was asked for has been turned off since. */
    private var questionUp = false

    @Synchronized
    fun request(hostId: String, on: Boolean) {
        if (!on) {
            // Switching a host off while the question is showing cancels it for that host, so a late answer cannot turn it back on.
            asking -= hostId
            apply(hostId, false)
            return
        }
        if (permissionGranted()) {
            apply(hostId, true)
            return
        }
        asking += hostId
        if (questionUp) return
        questionUp = true
        askForPermission(::answered)
    }

    @Synchronized
    private fun answered() {
        questionUp = false
        val hosts = asking.toList()
        asking.clear()
        hosts.forEach { apply(it, true) }
    }
}
