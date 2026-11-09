package dev.ahpclient.ahp

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/** Thrown before any bytes leave the device when a call is outside the active tier. */
class CapabilityDeniedException(val method: String, val actionType: String?) :
    Exception("Capability denied: '$method'${actionType?.let { " (action '$it')" }.orEmpty()} is not allowed by this client's tier")

/**
 * The single gate every outbound AHP frame passes through. [READ] is the default and allows exactly the calls that
 * observe state. [INTERACT] adds `dispatchAction` for the few action types a person acts with, and [checkContent] holds the ones whose content must match too. A tier is chosen by the
 * caller when the connection is made, never inferred, and a method or action type that is not listed is refused before
 * any bytes leave the device.
 *
 * Never allowed in any tier without a new decision (see the spec's Design Notes): `authenticate`, `resource*` methods
 * other than `resourceRead`, `terminal/input`, MCP start/stop and customization toggles. The three actions that offer tools to a
 * session (`session/activeClientSet`, `session/activeClientRemoved`, `chat/toolCallComplete`) are allowed only through [withProviding], and then only on the channels it is given.
 */
class CapabilityPolicy private constructor(
    val name: String,
    private val methods: Set<String>,
    private val actionTypes: Set<String>,
    /** Where the three [PROVIDE_ACTIONS] may go, read at every send; null when this tier does not name channels (every tier but a [withProviding] one). */
    private val providingChannels: (() -> Set<String>)? = null,
) {
    /**
     * @param channel where a `dispatchAction` is going. Only a tier made by [withProviding] looks at it, and only for [PROVIDE_ACTIONS].
     * @throws CapabilityDeniedException when [method] (or, for `dispatchAction`, [actionType]) is not allowed.
     */
    fun check(method: String, actionType: String? = null, channel: String? = null) {
        if (method !in methods) throw CapabilityDeniedException(method, actionType)
        if (method == DISPATCH_ACTION && (actionType == null || actionType !in actionTypes)) {
            throw CapabilityDeniedException(method, actionType)
        }
        if (method == DISPATCH_ACTION && actionType in PROVIDE_ACTIONS && providingChannels != null) {
            if (channel == null || channel !in providingChannels.invoke()) throw CapabilityDeniedException(method, actionType)
        }
    }

    /**
     * Looks inside an action whose type is allowed, for the types whose content matters. A chat's setting is the one: its type
     * alone would let a bug or a hostile reply change any per-chat property (the terminal commands a tool may run unasked, the
     * sandbox), so it must name exactly one of the properties in [ChatConfigKeys.WRITABLE], set to one of that property's words,
     * and nothing else. The other allowed types carry only ids and text the host checks itself.
     *
     * @throws CapabilityDeniedException when [action] is not an exact match for what this app may send.
     */
    fun checkContent(actionType: String?, action: JsonObject) {
        if (actionType == AUTOMATION_UPDATE_REQUESTED) {
            // Only on or off: a patch could otherwise rewrite the prompt an automation sends, or the session it starts.
            val denied = CapabilityDeniedException(DISPATCH_ACTION, actionType)
            if (action.keys.any { it != "type" && it != "resource" && it != "changes" }) throw denied
            val changes = action["changes"] as? JsonObject ?: throw denied
            val enabled = changes.entries.singleOrNull()?.takeIf { it.key == "enabled" }?.value as? JsonPrimitive ?: throw denied
            if (enabled.isString || enabled.booleanOrNull == null) throw denied
            return
        }
        if (actionType != CHAT_CONFIG_CHANGED) return
        val denied = CapabilityDeniedException(DISPATCH_ACTION, actionType)
        if (action.keys.any { it != "type" && it != "config" }) throw denied
        val config = action["config"] as? JsonObject ?: throw denied
        val (key, value) = config.entries.singleOrNull() ?: throw denied
        val allowed = ChatConfigKeys.WRITABLE[key] ?: throw denied
        val word = (value as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull ?: throw denied
        if (word !in allowed) throw denied
    }

    /** True when this tier can send any action at all. */
    val canDispatch: Boolean get() = DISPATCH_ACTION in methods

    /** True when this tier can create or remove sessions and chats. */
    val canManage: Boolean get() = MANAGE_COMMANDS.all { it in methods }

    /**
     * This tier plus the three actions a client needs to offer tools to a session (Nexus integration spec, M14): publish them with
     * `session/activeClientSet`, withdraw them with `session/activeClientRemoved`, and answer a call with `chat/toolCallComplete`.
     * Only a tier that can already dispatch gets them, and each of the three is allowed only on a channel in [channels], read at every
     * send, so the permission follows the sessions the person turned it on for (AC2) and ends the moment one is taken out. READ,
     * INTERACT and MANAGE themselves still refuse all three, which [CapabilityPolicyTest] holds.
     */
    fun withProviding(channels: () -> Set<String>): CapabilityPolicy {
        check(canDispatch) { "a tier that cannot dispatch actions cannot provide tools" }
        return CapabilityPolicy(name = "$name+PROVIDE", methods = methods, actionTypes = actionTypes + PROVIDE_ACTIONS, providingChannels = channels)
    }

    companion object {
        const val DISPATCH_ACTION = "dispatchAction"

        /** Sets one of a chat's own settings (protocol 1.1.0). Allowed only with the content [checkContent] accepts. */
        const val CHAT_CONFIG_CHANGED = "chat/configChanged"

        /** Changes an automation's definition (P7). Allowed only to turn its triggers on or off, which [checkContent] holds it to. */
        const val AUTOMATION_UPDATE_REQUESTED = "automation/updateRequested"

        /**
         * Connect, observe, page through history, and read the content a changed file points at. `resourceRead` is the only
         * `resource*` method here: it changes nothing on the host, and the app asks only for content addresses the open
         * changeset itself lists (see `ChangesetDiffs`). `unsubscribe` is a notification in AHP 1.0 but is still a method name on the wire.
         */
        // `channel/credit` releases what a windowed chat sent (P9): without it the host stops sending, so reading needs it.
    private val READ_METHODS = setOf("initialize", "reconnect", "ping", "subscribe", "unsubscribe", "channel/credit", "listSessions", "fetchTurns", "resourceRead")

        val READ = CapabilityPolicy(name = "READ", methods = READ_METHODS, actionTypes = emptySet())

        /**
         * What the host suggests for the message being written (`@` and `/` mentions). It changes nothing on the host and
         * the answer only fills the composer, so anyone who may write in a chat may ask; READ never writes, so never asks.
         */
        val COMPOSER_QUERIES = setOf("completions")

        private val INTERACT_ACTIONS = setOf(
            "chat/turnStarted",
            "chat/pendingMessageSet",
            "chat/pendingMessageRemoved",
            "chat/queuedMessagesReordered",
            "chat/inputAnswerChanged",
            "chat/inputCompleted",
            "chat/toolCallConfirmed",
            "chat/toolCallResultConfirmed",
            "chat/turnCancelled",
            "chat/turnResume",
            "chat/truncated",
            CHAT_CONFIG_CHANGED,
            "annotations/entrySet",
            "annotations/entryRemoved",
        )

        /**
         * READ plus the actions that let a person take part in a chat: send a message, answer the agent's question, approve or
         * deny a tool, and stop a turn. Nothing that changes a session itself, runs a command directly or touches files.
         */
        val INTERACT = CapabilityPolicy(
            name = "INTERACT",
            methods = READ_METHODS + DISPATCH_ACTION + COMPOSER_QUERIES,
            actionTypes = INTERACT_ACTIONS,
        )

        /** The commands that create or remove a session or chat. Nothing else in [MANAGE] changes what exists. */
        val MANAGE_COMMANDS = setOf("createSession", "createChat", "disposeSession", "disposeChat", "invokeChangesetOperation")

        /**
         * A question the host answers about a session that does not exist yet: which settings would it offer for this agent in
         * this folder. It changes nothing, and it is only asked while starting a session, so it sits with [MANAGE].
         */
        val MANAGE_QUERIES = setOf("resolveSessionConfig", "sessionConfigCompletions")

        /**
         * What marking a session read or archived, or a changed file reviewed, dispatches. Each is reversible with the same
         * action, and none of them changes anything the agent runs or any file.
         */
        val MANAGE_ACTIONS = setOf(
        // An automation's triggers on or off, and cancelling one of its runs (P7). Creating or removing one is not offered.
        "automation/updateRequested",
        "automationRun/cancelRequested",
            "session/isReadChanged",
            "session/isArchivedChanged",
            "session/titleChanged",
            "chat/isReadChanged",
            "chat/isArchivedChanged",
            "session/mcpServerStartRequested",
            "session/mcpServerStopRequested",
            "session/mcpServerBackgroundRequested",
            "session/customizationToggled",
            "session/workingDirectorySet",
            "session/workingDirectoryRemoved",
            "changeset/filesReviewChanged",
        )

        /**
         * INTERACT plus looking after sessions: mark one read or archived, mark a changed file reviewed, start a chat or a session, and remove one. A
         * separate permission from INTERACT, because creating a session starts an agent on the user's machine and removing
         * one cannot be undone. Still nothing that runs a command directly, touches files or signs in to anything.
         */
        val MANAGE = CapabilityPolicy(
            name = "MANAGE",
            methods = READ_METHODS + DISPATCH_ACTION + COMPOSER_QUERIES + MANAGE_COMMANDS + MANAGE_QUERIES,
            actionTypes = INTERACT_ACTIONS + MANAGE_ACTIONS,
        )

        /** What offering tools to a session adds to a tier that can dispatch (see [withProviding]). */
        val PROVIDE_ACTIONS = setOf("session/activeClientSet", "session/activeClientRemoved", "chat/toolCallComplete")

        /**
         * Phase 0 spike only (nexus `docs/proposals/2026-11-08-hostline-nexus-integration-spec.md`, section 6.1): lets the JVM probe
         * publish one client tool, start one turn that asks for it, and answer the call. Internal and used by nothing but the probe, so
         * the app and [READ], [INTERACT] and [MANAGE] still refuse `session/activeClientSet`. `chat/toolCallConfirmed` is listed for the
         * one case of the probe's own tool asking for confirmation; the policy cannot tell which tool a confirmation is for, so the
         * probe code limits it to that tool. Replaced by a real tier if Phase A goes ahead.
         */
        internal val SPIKE_ACTIVE_CLIENT = CapabilityPolicy(
            name = "SPIKE_ACTIVE_CLIENT",
            methods = READ_METHODS + DISPATCH_ACTION + setOf("createSession", "disposeSession"),
            actionTypes = setOf(
                "session/activeClientSet",
                "session/activeClientRemoved",
                "chat/turnStarted",
                "chat/turnCancelled",
                "chat/toolCallComplete",
                "chat/toolCallConfirmed",
            ),
        )
    }
}
