package dev.ahpclient.app

import dev.ahpclient.tunnel.TunnelInfo

/** A tunnel host as discovery found it, tagged with the login of the account it belongs to (null: slot #1, login not looked up yet). */
data class OwnedTunnel(val tunnel: TunnelInfo, val owner: String?)

/**
 * Merges what each signed-in account's tunnel listing found into one list, each tunnel tagged with the account it came from. A tunnel
 * that more than one account can see is listed once, by tunnel id. Which account's copy wins: the one already recorded as the tunnel's
 * owner ([knownOwners], from an earlier listing), so a host never changes hands between two refreshes; otherwise the first account in
 * slot order. The Dev Tunnels list reply does not name a tunnel's owner, and an account's own listing only returns the tunnels that
 * account owns, so a tunnel seen by two accounts is rare: this rule only has to be stable, and never mix the two copies.
 *
 * [perAccount] is in slot order (slot #1 first). Accounts whose listing failed are simply absent.
 */
object TunnelMerge {
    fun merge(perAccount: List<Pair<String?, List<TunnelInfo>>>, knownOwners: Map<String, String?> = emptyMap()): List<OwnedTunnel> {
        val byId = LinkedHashMap<String, OwnedTunnel>()
        perAccount.forEach { (owner, tunnels) ->
            tunnels.forEach { tunnel ->
                val held = byId[tunnel.tunnelId]
                if (held == null) {
                    byId[tunnel.tunnelId] = OwnedTunnel(tunnel, owner)
                } else if (tunnel.tunnelId in knownOwners && sameLogin(knownOwners[tunnel.tunnelId], owner) && !sameLogin(held.owner, owner)) {
                    // The recorded owner's own copy replaces the one an earlier account happened to list first.
                    byId[tunnel.tunnelId] = OwnedTunnel(tunnel, owner)
                }
            }
        }
        return byId.values.toList()
    }

    private fun sameLogin(a: String?, b: String?): Boolean = if (a == null || b == null) a == b else a.equals(b, ignoreCase = true)
}
