package dev.ahpclient.ahp

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/** Thrown before any bytes leave the device when a call is outside the active tier. */
open class CapabilityDeniedException(val method: String, val actionType: String?, message: String? = null) :
    Exception(message ?: "Capability denied: '$method'${actionType?.let { " (action '$it')" }.orEmpty()} is not allowed by this client's tier")

/**
 * Thrown before any bytes leave the device when an action is allowed by the tier but newer than the protocol version the connection
 * negotiated (see [ProtocolVersions]). A [CapabilityDeniedException], so every caller that treats a refusal as "not allowed" does here too.
 */
class ProtocolVersionDeniedException(actionType: String?, val negotiated: String?) :
    CapabilityDeniedException(
        CapabilityPolicy.DISPATCH_ACTION,
        actionType,
        "Action '$actionType' is not part of the protocol version this connection negotiated (${negotiated ?: "unknown"})",
    )

/**
 * The single gate every outbound AHP frame passes through. [READ] is the default and allows exactly the calls that
 * observe state. [INTERACT] adds `dispatchAction` for the few action types a person acts with, and [checkContent] holds the ones whose content must match too. A tier is chosen by the
 * caller when the connection is made, never inferred, and a method or action type that is not listed is refused before
 * any bytes leave the device.
 *
 * What each tier allows, as built:
 * - [READ]: `initialize`, `reconnect`, `ping`, `subscribe`, `unsubscribe`, `channel/credit`, `listSessions`, `fetchTurns`
 *   and `resourceRead`. No `dispatchAction` at all.
 * - [INTERACT]: READ plus the `completions` query and `dispatchAction` for the chat actions a person acts with (turns,
 *   pending messages, input answers, tool confirmations, cancel/resume/truncate, `chat/configChanged` held to one
 *   writable property by [checkContent], and annotation entries). `chat/configChanged` is also a protocol 1.1.0 action: the connection
 *   refuses it, after these checks, when the negotiated version is older ([ProtocolVersions], [ProtocolVersionDeniedException]).
 * - [MANAGE]: INTERACT plus the commands in [MANAGE_COMMANDS], the queries in [MANAGE_QUERIES] and the actions in
 *   [MANAGE_ACTIONS]: read/archive/title flags, MCP server start/stop/background, `session/customizationToggled`,
 *   `session/workingDirectorySet` and `session/workingDirectoryRemoved`, `changeset/filesReviewChanged`, the two
 *   automation actions (`automation/updateRequested`, held to `changes.enabled` alone by [checkContent], and
 *   `automationRun/cancelRequested`), and `root/configChanged` (held by [checkContent] to a merge of exactly one
 *   [RootConfigKeys.WRITABLE] key; `replace` is refused outright).
 *
 * Admitted to MANAGE by decision, not by default: the MCP server controls (PR #30, `f56aef3`), the customization toggles
 * (`docs/protocol-completion-spec.md`, Slice 2, AC-P2.1), the working-directory actions (same spec, Slice 5, AC-P5.2), the
 * automation actions (P7, PR #56, `286ac98`; same spec, Slice 7) and the root-config write (automations master switch;
 * design record pinned `32ab770`, PR #83). Each is reversible and scoped to a session or automation, except the
 * root-config write, which is host-wide by design and gated behind a host-wide confirmation in the UI. See
 * `docs/spec.md` for the table that mirrors this one.
 *
 * Never allowed in any tier without a new decision: `authenticate`, `resource*` methods other than `resourceRead`,
 * `terminal/input` (and the other terminal actions and commands), `session/activeClientSet`, creating or removing an
 * automation, and any action type or method not listed above (including `session/workingDirectoryReplaced`): an unlisted
 * name is refused before any bytes leave the device.
 */
class CapabilityPolicy private constructor(
    val name: String,
    private val methods: Set<String>,
    private val actionTypes: Set<String>,
) {
    /** @throws CapabilityDeniedException when [method] (or, for `dispatchAction`, [actionType]) is not allowed. */
    fun check(method: String, actionType: String? = null) {
        if (method !in methods) throw CapabilityDeniedException(method, actionType)
        if (method == DISPATCH_ACTION && (actionType == null || actionType !in actionTypes)) {
            throw CapabilityDeniedException(method, actionType)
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
        if (actionType == ROOT_CONFIG_CHANGED) {
            // A host-wide setting: exactly one allowlisted key, merged. `replace` is refused outright, even false: a replace drops every
            // key the host does not hold from a provider, so no value of it is ever this app's to send.
            val denied = CapabilityDeniedException(DISPATCH_ACTION, actionType)
            if (action.keys.any { it != "type" && it != "config" }) throw denied
            val config = action["config"] as? JsonObject ?: throw denied
            val (key, value) = config.entries.singleOrNull() ?: throw denied
            when (RootConfigKeys.WRITABLE[key]) {
                RootConfigKeys.BOOLEAN -> {
                    val flag = value as? JsonPrimitive ?: throw denied
                    if (flag.isString || flag.booleanOrNull == null) throw denied
                }
                else -> throw denied
            }
            return
        }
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

    companion object {
        const val DISPATCH_ACTION = "dispatchAction"

        /** Sets one of a chat's own settings (protocol 1.1.0). Allowed only with the content [checkContent] accepts. */
        const val CHAT_CONFIG_CHANGED = "chat/configChanged"

        /** Changes an automation's definition (P7). Allowed only to turn its triggers on or off, which [checkContent] holds it to. */
        const val AUTOMATION_UPDATE_REQUESTED = "automation/updateRequested"

        /** Changes a host-wide setting on `ahp-root://`. Allowed only as a merge of one [RootConfigKeys.WRITABLE] key, which [checkContent] holds it to. */
        const val ROOT_CONFIG_CHANGED = "root/configChanged"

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
            // The host's automations master switch, behind a host-wide confirm; [checkContent] allows nothing else of root config.
            ROOT_CONFIG_CHANGED,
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
    }
}
