package dev.ahpclient.state

import dev.ahpclient.app.HostRef
import dev.ahpclient.direct.HostAddress
import dev.ahpclient.direct.HostAddressCheck

/**
 * The words a session row uses for the host it is on, when "Show host on sessions" is on. This is the host's name as the app already
 * knows it, so it matches the hosts sheet:
 * - a tunnel host: its display name, which comes from the tunnel's label, its name, or its description, and is its id when none is set;
 * - a direct host: the name it was saved under;
 * - either kind with no name at all: its address. For a direct host that is the host part of its address, the same fallback used when
 *   one is saved without a name. For a tunnel host it is the tunnel id, because a tunnel is reached through a relay and has no address.
 *
 * Display only: nothing is fetched to work it out.
 */
object HostLabel {
    fun of(host: HostRef): String = host.name.trim().ifEmpty { addressOf(host) }

    private fun addressOf(host: HostRef): String = when (host) {
        is HostRef.Direct -> (HostAddress.check(host.host.url) as? HostAddressCheck.Ok)?.host ?: host.host.url
        is HostRef.Tunnel -> host.info.tunnelId
    }
}
