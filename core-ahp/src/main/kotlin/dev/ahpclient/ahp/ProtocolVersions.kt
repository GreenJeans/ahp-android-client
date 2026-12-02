package dev.ahpclient.ahp

import com.microsoft.agenthostprotocol.generated.SUPPORTED_PROTOCOL_VERSIONS

/**
 * The protocol versions this app offers in `initialize`, and the features it uses only once the host has chosen a version that has them.
 *
 * Upstream `clients/kotlin` v1.1.0 ships `SUPPORTED_PROTOCOL_VERSIONS` as `["1.0.0", "0.9.0"]`, without 1.1.0, while its own
 * `PROTOCOL_VERSION` is 1.1.0 (the generated file's docstring sanctions passing "a derived `List<String>`" instead). Offering only that
 * list would settle every connection on 1.0.0, and upstream `versioning.md` says "Both peers MUST use the selected version for the rest
 * of the connection", so the 1.1.0 features this app uses would be off-spec. Hostline therefore offers its own list, 1.1.0 first. The
 * vendored file is generated and is not edited.
 *
 * Which features are 1.1.0 comes from the upstream v1.1.0 version registry: `[ActionType.ChatConfigChanged]: '1.1.0'` and the windowed
 * delivery messages `channel/credit`, `channel/frame`, `channel/snapshot` at '1.1.0'. `root/configChanged` is '0.1.0' there, so it is not
 * gated. Only what this app *sends* is gated: a 1.1.0 action or windowed message a lenient host sends on a 1.0.0 connection is still read.
 */
object ProtocolVersions {
    const val V1_1_0 = "1.1.0"

    /** Offered in `initialize`, most preferred first: 1.1.0, then the vendored library's own list. */
    val OFFERED: List<String> = (listOf(V1_1_0) + SUPPORTED_PROTOCOL_VERSIONS).distinct()

    /** Action types this app may send only on a connection that negotiated at least the version given (upstream v1.1.0 registry). */
    private val ACTION_INTRODUCED_IN: Map<String, String> = mapOf(
        CapabilityPolicy.CHAT_CONFIG_CHANGED to V1_1_0,
    )

    /** True when [negotiated] is at least [minimum]. An unknown (null) or malformed version is treated as too old: the gate fails closed. */
    fun atLeast(negotiated: String?, minimum: String): Boolean {
        val have = parse(negotiated) ?: return false
        val need = parse(minimum) ?: return false
        for (i in 0..2) {
            if (have[i] != need[i]) return have[i] > need[i]
        }
        return true
    }

    /** Whether an action of [actionType] may be sent on a connection that negotiated [negotiated]. Types not in the registry map are not version-gated. */
    fun allowsAction(negotiated: String?, actionType: String?): Boolean {
        val minimum = ACTION_INTRODUCED_IN[actionType] ?: return true
        return atLeast(negotiated, minimum)
    }

    /** Whether this app may offer windowed delivery (`flowControl` on `subscribe`, then `channel/credit`) on a connection that negotiated [negotiated]. */
    fun allowsWindowedDelivery(negotiated: String?): Boolean = atLeast(negotiated, V1_1_0)

    private fun parse(version: String?): List<Long>? {
        val parts = version?.split('.')?.takeIf { it.size == 3 } ?: return null
        return parts.map { part -> part.takeIf { p -> p.isNotEmpty() && p.all { it in '0'..'9' } }?.toLongOrNull() ?: return null }
    }
}
