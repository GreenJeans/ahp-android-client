package dev.ahpclient.state

import com.microsoft.agenthostprotocol.generated.AutomationCapabilities
import com.microsoft.agenthostprotocol.generated.RootState
import dev.ahpclient.ahp.RootConfigKeys

/**
 * How a connection reaches its host, classified by connector, never by address: a tunnel connection (`TunnelHostConnector`) is a
 * relay; a direct one (`DirectHostConnector`, including a LAN or Tailscale address) is local.
 */
enum class HostTransport { DIRECT, RELAY }

/**
 * What a relay would have to prove before a write over it is offered. No source sets these yet (a real one lands after the relay gate
 * passes), so both default to false: closed. They gate only the relay branch; a direct connection never reads them.
 */
data class RelaySignals(val authenticated: Boolean = false, val active: Boolean = false)

/** Why a shown switch cannot be used now. */
enum class MasterSwitchBlock {
    /** The connection is down or being remade (reconnecting, waiting for a network, stopped): nothing can be sent now. */
    CONNECTION_UNAVAILABLE,

    /** A tunnel connection: shown, disabled, with "read-only over relay". */
    RELAY_READ_ONLY,

    /** The host's schema gives the key a type other than boolean, which this app does not write. */
    UNSUPPORTED_TYPE,

    /** The host's schema marks the key read-only. */
    HOST_READ_ONLY,

    /** The connection is not on the manage tier. */
    NEEDS_MANAGE,

    /** A write, or the re-read after one, is still waiting on the host. */
    PENDING,
}

sealed interface MasterSwitchView {
    /** Not offered on this connection: the host has no automations, no root config, or no `automationsEnabled` in its schema. */
    data object Hidden : MasterSwitchView

    /**
     * [on] is only ever what the host holds (its echo or a fresh snapshot), never the value asked for. [writable] is false whenever
     * [block] is set.
     */
    data class Shown(val on: Boolean, val writable: Boolean, val block: MasterSwitchBlock?) : MasterSwitchView
}

/** The host's automations master switch (`automationsEnabled` in root config): whether it is shown, what it shows, and whether it can be flipped. */
object MasterSwitch {
    const val KEY = RootConfigKeys.AUTOMATIONS_ENABLED

    /**
     * Whether writes over a relay have been proven against a live host (the relay gate). Until then a tunnel connection shows the switch
     * read-only. Flipping this alone never enables relay writes: [RelaySignals] must also say authenticated and active.
     */
    const val RELAY_WRITES_PROVEN = false

    /**
     * The three-part hide gate, applied on every connection: shown only when the host's `initialize` reported automations at all
     * ([automations] not null; capability presence, not a count), the root state carries config, and the config's **schema** offers
     * [KEY] (not the values map: the value is absent until first flipped on a fresh host).
     *
     * Writable on a direct connection with the manage tier, the key allowlisted and not read-only (the host-wide confirm is asked by the
     * screen before dispatch). On a relay, only if additionally [relayWritesProven] and [relay] says authenticated and active.
     */
    fun view(
        automations: AutomationCapabilities?,
        root: RootState?,
        transport: HostTransport,
        connection: ConnState,
        canManage: Boolean,
        pending: Boolean = false,
        relay: RelaySignals = RelaySignals(),
        relayWritesProven: Boolean = RELAY_WRITES_PROVEN,
    ): MasterSwitchView {
        if (automations == null) return MasterSwitchView.Hidden
        val config = root?.config ?: return MasterSwitchView.Hidden
        val property = config.schema.properties[KEY] ?: return MasterSwitchView.Hidden
        val on = RootConfig.booleanValue(config, KEY)
        val readOnly = property.readOnly == true
        val relayCleared = relayWritesProven && relay.authenticated && relay.active
        val block = when {
            // Offline first: the tier reads as none while the connection is down, which is not the person's to fix with a setting.
            connection != ConnState.Online -> MasterSwitchBlock.CONNECTION_UNAVAILABLE
            transport == HostTransport.RELAY && !relayCleared -> MasterSwitchBlock.RELAY_READ_ONLY
            property.type != RootConfigKeys.WRITABLE[KEY] -> MasterSwitchBlock.UNSUPPORTED_TYPE
            readOnly -> MasterSwitchBlock.HOST_READ_ONLY
            !canManage -> MasterSwitchBlock.NEEDS_MANAGE
            pending -> MasterSwitchBlock.PENDING
            else -> null
        }
        return MasterSwitchView.Shown(on = on, writable = block == null, block = block)
    }

    /**
     * The host-wide confirm for flipping the switch on [hostId] to [enabled], or null when there is nothing to ask: the switch is hidden,
     * not writable (offline, relay, wrong type, read-only, tier, pending), or already shows [enabled]. The only way to a
     * [HostWideConfirmation], which is the only thing the controller writes from.
     */
    fun prompt(view: MasterSwitchView, hostId: String, hostName: String, enabled: Boolean): MasterSwitchPrompt? {
        val shown = view as? MasterSwitchView.Shown ?: return null
        if (!shown.writable || shown.on == enabled) return null
        return MasterSwitchPrompt(hostId, hostName, enabled)
    }
}

/** What the person was asked before a flip, naming the host; [confirm] is what saying yes hands to the controller. */
class MasterSwitchPrompt internal constructor(val hostId: String, val hostName: String, val enabled: Boolean) {
    val title: String get() = if (enabled) "Turn on automations on $hostName?" else "Turn off automations on $hostName?"

    val body: String
        get() = if (enabled) {
            "This is for the whole host, not one automation. Automations on $hostName that are switched on will run on their schedules again, and can be run by hand."
        } else {
            "This is for the whole host, not one automation. No automation on $hostName will run on its schedule or by hand until this is turned back on. Runs already going will finish; they are not stopped."
        }

    val confirmLabel: String get() = if (enabled) "Turn on" else "Turn off"

    val keepLabel: String get() = if (enabled) "Keep off" else "Keep on"

    fun confirm(): HostWideConfirmation = HostWideConfirmation(hostId, enabled)
}

/** A yes to a [MasterSwitchPrompt]: the host it names and the value agreed to. Made only by [MasterSwitchPrompt.confirm]. */
class HostWideConfirmation internal constructor(val hostId: String, val enabled: Boolean)

/** What a master-switch write came to. */
sealed interface RootWriteResult {
    /** The host echoed it back as ours; the store now shows it. */
    data object Done : RootWriteResult

    /** The host already holds that value; nothing was sent. */
    data object Unchanged : RootWriteResult

    /** Another write, or its recovery, is still waiting on the host; nothing was sent. */
    data object Busy : RootWriteResult

    /** Not offered or not writable on this connection (hidden, relay, read-only, tier); nothing was sent. */
    data object NotAllowed : RootWriteResult

    /** The patch builder refused it; nothing was sent. */
    data class Refused(val reason: RootConfig.Refusal) : RootWriteResult

    /** Sending failed part-way, so the host may or may not have it. Root state was re-read from the host afterwards. */
    data class NotSent(val cause: Throwable) : RootWriteResult

    /** The session was closed while the write or its re-read was under way. */
    data object Cancelled : RootWriteResult

    /** Sent and not confirmed (refused, no answer, or the connection dropped). Root state was re-read from the host afterwards. */
    data class Unconfirmed(val outcome: DispatchOutcome) : RootWriteResult
}

object MasterSwitchMessages {
    private const val MAX_HOST_TEXT = 200

    const val RELAY_READ_ONLY = "Read-only over relay."

    fun reason(block: MasterSwitchBlock?): String? = when (block) {
        null -> null
        MasterSwitchBlock.RELAY_READ_ONLY -> RELAY_READ_ONLY
        MasterSwitchBlock.CONNECTION_UNAVAILABLE -> "Not connected to this host right now."
        MasterSwitchBlock.UNSUPPORTED_TYPE -> "This host's setting is not an on/off switch this app can change."
        MasterSwitchBlock.HOST_READ_ONLY -> "The host does not let this be changed from here."
        MasterSwitchBlock.NEEDS_MANAGE -> "Turn on \"Look after sessions\" to change this."
        MasterSwitchBlock.PENDING -> "Waiting for the host…"
    }

    /** What to say after a write; null when there is nothing to say. Never silent about a rejection or a timeout. */
    fun describe(result: RootWriteResult): String? = when (result) {
        RootWriteResult.Done, RootWriteResult.Unchanged -> null
        RootWriteResult.Busy -> "Still waiting for the host to answer the last change."
        RootWriteResult.NotAllowed -> "This can't be changed from here right now."
        is RootWriteResult.Refused -> "This app does not change that setting."
        is RootWriteResult.NotSent -> "Not confirmed: sending failed, so the host may or may not have it. Showing the host's current setting."
        RootWriteResult.Cancelled -> "Not confirmed: the connection to this host was closed."
        is RootWriteResult.Unconfirmed -> when (val outcome = result.outcome) {
            // The host's own words are untrusted display text: bounded, and shown as plain text.
            is DispatchOutcome.Rejected -> "Not changed: the host rejected it (${outcome.reason.take(MAX_HOST_TEXT)}). Showing the host's current setting."
            DispatchOutcome.NoReply -> "Not confirmed: the host did not answer in time (timeout). Showing the host's current setting."
            DispatchOutcome.Interrupted -> "Not confirmed: the connection dropped before the host answered (timeout). Showing the host's current setting."
            DispatchOutcome.Accepted -> null
        }
    }
}
