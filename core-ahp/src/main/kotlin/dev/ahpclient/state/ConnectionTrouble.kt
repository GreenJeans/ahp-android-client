package dev.ahpclient.state

import dev.ahpclient.ahp.AhpException
import dev.ahpclient.app.HostRef
import dev.ahpclient.direct.HostAddress
import dev.ahpclient.direct.HostAddressCheck
import dev.ahpclient.tunnel.ClientOverloadedException
import dev.ahpclient.tunnel.DevTunnelsException
import dev.ahpclient.tunnel.SocketClosedException
import dev.ahpclient.tunnel.UpgradeRejectedException

/**
 * What a connection that keeps failing says beyond "Reconnecting": after [AFTER_ATTEMPTS] failed attempts in a row, the address being tried
 * and the last error in plain words, so a wrong port or an unreachable host is not just an attempt count going up. The retrying itself is
 * [HostSession]'s and is not changed by any of this.
 *
 * The error is put in fixed words chosen by its type, never the raw text of an exception from outside this app, so nothing a platform puts
 * in a message (or a token, were one ever there) reaches the screen.
 */
object ConnectionTrouble {
    /** How many failed attempts in a row before the address and the cause are shown. The first ones are often a blip that resolves. */
    const val AFTER_ATTEMPTS = 3

    /** The line to show under the connection state, or null while there is nothing more to say (not reconnecting, or not yet [AFTER_ATTEMPTS]). */
    fun of(connection: ConnState?, address: String?): String? {
        val reconnecting = connection as? ConnState.Reconnecting ?: return null
        if (reconnecting.attempt < AFTER_ATTEMPTS) return null
        val where = address?.let { "Can't reach $it. " }.orEmpty()
        return "${where}Last error: ${plain(reconnecting.cause)}"
    }

    /** Where [host] is being reached: a direct host's address as it is connected to (with its port), or a tunnel host's name. */
    fun addressOf(host: HostRef): String = when (host) {
        is HostRef.Direct -> (HostAddress.check(host.host.url) as? HostAddressCheck.Ok)?.url ?: host.host.url
        is HostRef.Tunnel -> "the tunnel “${host.info.name}”"
    }

    /** [cause] in plain words. The most specific thing anywhere in its chain wins: a socket library wraps "refused" in a vaguer failure. */
    fun plain(cause: Throwable?): String {
        if (cause == null) return "none was reported."
        val chain = generateSequence(cause) { it.cause }.take(MAX_CHAIN).toList()
        return chain.firstNotNullOfOrNull(::specific) ?: general(chain.first())
    }

    private fun specific(e: Throwable): String? {
        val name = e::class.simpleName.orEmpty()
        val message = e.message.orEmpty().lowercase()
        return when {
            e is UpgradeRejectedException -> "the host refused the connection (HTTP ${e.httpCode})."
            e is ClientOverloadedException -> "the host sent more than this phone can hold at once."
            e is AhpException.Timeout -> "the host accepted the connection but didn't answer in time."
            e is AhpException.Protocol -> "the reply wasn't the Agent Host Protocol."
            e is AhpException.Rpc -> "the host returned an error (code ${e.code})."
            e is DevTunnelsException.Http -> "the Dev Tunnels service answered HTTP ${e.code}."
            e is DevTunnelsException.Malformed -> "the Dev Tunnels service answered in an unexpected way."
            name == "UnknownHostException" -> "that host name couldn't be found."
            name == "NoRouteToHostException" -> "no route to that address from this network."
            name.startsWith("SSL") || name == "CertPathValidatorException" || name == "CertificateException" ->
                "the secure (wss://) connection couldn't be set up: a certificate or TLS problem."
            "refused" in message -> "connection refused: nothing is accepting connections at that address and port."
            name == "SocketTimeoutException" || name == "TimeoutCancellationException" || "timed out" in message || message == "timeout" ->
                "timed out: nothing answered at that address."
            "network is unreachable" in message || "host is unreachable" in message -> "that address isn't reachable from this network."
            else -> null
        }
    }

    private fun general(e: Throwable): String = when {
        e is SocketClosedException -> "the connection was closed${e.code?.let { " (code $it)" }.orEmpty()}."
        e is AhpException.ConnectionClosed -> "the connection closed before the host answered."
        e::class.simpleName == "ConnectException" -> "couldn't connect to that address."
        e::class.simpleName == "EOFException" -> "the connection ended before the host answered."
        else -> "couldn't connect (${e::class.simpleName ?: "unknown error"})."
    }

    private const val MAX_CHAIN = 8
}
