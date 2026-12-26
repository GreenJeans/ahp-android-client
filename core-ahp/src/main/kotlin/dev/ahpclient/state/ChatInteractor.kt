package dev.ahpclient.state

import com.microsoft.agenthostprotocol.generated.ChatInputRequest
import com.microsoft.agenthostprotocol.generated.ChatInteractivity
import com.microsoft.agenthostprotocol.generated.ChatState
import com.microsoft.agenthostprotocol.generated.CompletionsResult
import com.microsoft.agenthostprotocol.generated.ConfirmationOptionKind
import com.microsoft.agenthostprotocol.generated.Message
import com.microsoft.agenthostprotocol.generated.ResponsePartError
import com.microsoft.agenthostprotocol.generated.ResponsePartInputRequest
import com.microsoft.agenthostprotocol.generated.ResponsePartToolCall
import com.microsoft.agenthostprotocol.generated.StateAction
import com.microsoft.agenthostprotocol.generated.ToolCallPendingConfirmationState
import com.microsoft.agenthostprotocol.generated.ToolCallState
import com.microsoft.agenthostprotocol.generated.ToolCallCancellationReason
import com.microsoft.agenthostprotocol.generated.ToolCallStateAuthRequired
import com.microsoft.agenthostprotocol.generated.ToolCallStateCancelled
import com.microsoft.agenthostprotocol.generated.ToolCallStateCompleted
import com.microsoft.agenthostprotocol.generated.ToolCallStatePendingConfirmation
import com.microsoft.agenthostprotocol.generated.ToolCallStateRunning
import com.microsoft.agenthostprotocol.generated.ToolCallStatePendingResultConfirmation
import com.microsoft.agenthostprotocol.generated.TurnState
import dev.ahpclient.platform.INSTANT_EPOCH
import dev.ahpclient.platform.Instant
import dev.ahpclient.platform.instantNow
import dev.ahpclient.platform.parseInstant
import dev.ahpclient.platform.randomUuid
import kotlinx.coroutines.CancellationException

/**
 * What the person is about to allow. Shown by the device check; it is display text and never sent anywhere. [forResult] is
 * set when it is the agent seeing a tool's output rather than running the tool. [title] is the question the prompt asks, for
 * the few things that are not a tool call (starting or removing a session). [choice] is the label of the host's own option the
 * person picked ("Allow in this session"), so the prompt says how much is being allowed, not only which tool.
 */
data class ApprovalRequest(
    val toolName: String,
    val summary: String?,
    val forResult: Boolean = false,
    val title: String = TOOL_TITLE,
    val choice: String? = null,
) {
    /** What the prompt's description says: the picked option first, so a cut never hides it, then the tool's summary. */
    val description: String?
        get() = listOfNotNull(choice?.takeIf { it.isNotBlank() }?.let { "Your choice: ${it.take(MAX_CHOICE)}" }, summary).joinToString("\n").ifBlank { null }

    companion object {
        const val TOOL_TITLE = "Approve this tool call?"
        private const val MAX_CHOICE = 60
    }
}

/**
 * The device check that stands in front of every tool approval: a fingerprint, face or screen-lock prompt on the phone.
 * It answers true only when the person has just proved they are the one holding the phone. Anything else (cancelled, no
 * screen lock set, an error) is false, and a false answer means nothing is sent.
 */
fun interface ApprovalGate {
    suspend fun confirm(request: ApprovalRequest): Boolean
}

/** One button on a tool call that is waiting for the person. [optionId] is the host's own id for it, or null for a plain approve or deny. */
data class ApprovalChoice(val optionId: String?, val label: String, val approves: Boolean)

/** A tool call waiting for the person, as a screen needs it: which call, and the buttons to offer. [forResult] means it is the tool's output that is waiting to be approved, not the call. */
data class WaitingCall(val toolCallId: String, val choices: List<ApprovalChoice>, val forResult: Boolean = false)

/** A tool call (or, with [forResult], its output) the host is holding until the person decides. */
data class PendingApproval(
    val turnId: String,
    val toolCallId: String,
    val toolName: String,
    val summary: String?,
    val choices: List<ApprovalChoice>,
    val forResult: Boolean = false,
) {
    companion object {
        private val PLAIN_CHOICES = listOf(ApprovalChoice(null, "Approve", approves = true), ApprovalChoice(null, "Deny", approves = false))

        /** The id and the buttons for a call (or its result) that is waiting to be decided, or null for a call in any other state. */
        fun waitingFor(call: ToolCallState?): WaitingCall? = when (call) {
            is ToolCallStatePendingConfirmation -> WaitingCall(call.value.toolCallId, from("", call.value).choices)
            is ToolCallStatePendingResultConfirmation -> WaitingCall(call.value.toolCallId, PLAIN_CHOICES, forResult = true)
            else -> null
        }

        /** Finds the call in the running turn: only the running turn can hold one, and a stale id finds nothing. */
        fun find(chat: ChatState, toolCallId: String): PendingApproval? {
            val turn = chat.activeTurn ?: return null
            return waitingCall(chat, toolCallId)?.let { from(turn.id, it) }
        }

        /** The call itself, while it waits to be decided in the running turn. */
        internal fun waitingCall(chat: ChatState, toolCallId: String): ToolCallPendingConfirmationState? =
            chat.activeTurn?.responseParts.orEmpty()
                .filterIsInstance<ResponsePartToolCall>()
                .map { it.value.toolCall }
                .filterIsInstance<ToolCallStatePendingConfirmation>()
                .map { it.value }
                .firstOrNull { it.toolCallId == toolCallId }

        /** What became of a call that was decided already, in the running turn or the last one, or null when the chat does not say. */
        internal fun decided(chat: ChatState, toolCallId: String): InteractResult.AlreadyDecided? {
            val parts = chat.activeTurn?.responseParts.orEmpty() + chat.turns.lastOrNull()?.responseParts.orEmpty()
            return parts.filterIsInstance<ResponsePartToolCall>().firstNotNullOfOrNull { part ->
                val (id, approved) = when (val call = part.value.toolCall) {
                    is ToolCallStateRunning -> call.value.toolCallId to true
                    is ToolCallStateAuthRequired -> call.value.toolCallId to true
                    is ToolCallStatePendingResultConfirmation -> call.value.toolCallId to true
                    is ToolCallStateCompleted -> call.value.toolCallId to true
                    is ToolCallStateCancelled -> call.value.toolCallId to (if (call.value.reason == ToolCallCancellationReason.DENIED) false else null)
                    else -> return@firstNotNullOfOrNull null
                }
                InteractResult.AlreadyDecided(approved).takeIf { id == toolCallId }
            }
        }

        /** Finds a call whose output is waiting to be approved, in the running turn. */
        fun findResult(chat: ChatState, toolCallId: String): PendingApproval? {
            val turn = chat.activeTurn ?: return null
            val call = turn.responseParts
                .filterIsInstance<ResponsePartToolCall>()
                .map { it.value.toolCall }
                .filterIsInstance<ToolCallStatePendingResultConfirmation>()
                .map { it.value }
                .firstOrNull { it.toolCallId == toolCallId } ?: return null
            return PendingApproval(
                turnId = turn.id,
                toolCallId = call.toolCallId,
                toolName = call.displayName.ifBlank { call.toolName },
                summary = call.intention?.takeIf { it.isNotBlank() } ?: SessionDetail.plain(call.invocationMessage)?.takeIf { it.isNotBlank() },
                choices = PLAIN_CHOICES,
                forResult = true,
            )
        }

        fun from(turnId: String, call: ToolCallPendingConfirmationState): PendingApproval {
            val offered = call.options.orEmpty().map { ApprovalChoice(it.id, it.label, approves = it.kind == ConfirmationOptionKind.APPROVE) }
            val choices = offered.ifEmpty { PLAIN_CHOICES }
            return PendingApproval(
                turnId = turnId,
                toolCallId = call.toolCallId,
                toolName = call.displayName.ifBlank { call.toolName },
                summary = call.intention?.takeIf { it.isNotBlank() } ?: SessionDetail.plain(call.invocationMessage)?.takeIf { it.isNotBlank() },
                choices = choices,
            )
        }
    }
}

/** What happened to one thing the person tried to do. Everything but [Sent] means nothing reached the host. */
sealed interface InteractResult {
    /** The host answered, or did not: see [DispatchOutcome] for what that means. */
    data class Sent(val outcome: DispatchOutcome) : InteractResult

    /** This connection cannot act, or the host shows this chat as read only or hidden. */
    data object NotAllowed : InteractResult

    /** There was nothing to send. */
    data object Blank : InteractResult

    /** There is no running turn to stop. */
    data object NoActiveTurn : InteractResult

    /** The tool call or option is not (or no longer) waiting for a decision. */
    data object NoSuchRequest : InteractResult

    /** The tool call was decided before this could be sent, by someone or something else. [approved] is null when it ended without a yes or no. */
    data class AlreadyDecided(val approved: Boolean?) : InteractResult

    /** The tool call is still waiting, but it is no longer the request the person read, so nothing was sent. */
    data object Changed : InteractResult

    /** The person did not pass the device check, so the approval was not sent. */
    data object NotConfirmed : InteractResult

    /** The model the person picked is not one the host offers (any more), so nothing was sent. */
    data object InvalidModel : InteractResult

    /** The custom agent the person picked is not one the host offers (any more), so nothing was sent. */
    data object InvalidAgent : InteractResult

    /** The mode or approvals the person picked is not one the host offers or lets this chat change (any more), so nothing was sent. */
    data object InvalidConfig : InteractResult

    /** The files the person attached cannot go (too many, too big, not a type the agent can read, or an image for a model that cannot see), so nothing was sent. */
    data class InvalidAttachments(val problem: AttachmentProblem) : InteractResult

    /** Sending failed before anything left the phone (offline, or the connection was just lost). Safe to try again. */
    data class NotSent(val cause: Throwable) : InteractResult

    /** A notification button was pressed with no live connection, and none could be made in time. Nothing was sent; the person has to open the app. */
    data object NotConnected : InteractResult
}

/**
 * What the person can do in one open chat: send a message, stop the running turn, answer the agent's question, and
 * approve or deny a tool call. It chooses the action, checks the preconditions, and hands the action to [dispatch].
 * The screen shows nothing as done until the host has echoed it, so there is no local state to undo.
 *
 * Approving is the only thing that lets the agent do something on the user's machine, so it is the only one behind the
 * [gate]. Denying never needs it: refusing is always safe.
 */
class ChatInteractor(
    private val chatUri: String,
    private val chat: () -> ChatState?,
    private val canInteract: () -> Boolean,
    private val dispatch: suspend (channel: String, action: StateAction) -> DispatchOutcome,
    private val gate: ApprovalGate,
    private val newId: () -> String = { randomUuid() },
    private val now: () -> Instant = ::instantNow,
    /** The models the host offers for this chat's agent. A message names a model only if it is one of these. */
    private val models: () -> List<ModelOption> = { emptyList() },
    /** The custom agents the host offers for this chat's session. A message names an agent only if it is one of these, or the one the chat is already on. */
    private val agents: () -> List<AgentChoice> = { emptyList() },
    /** This chat's mode and approvals as the host reports them now, and which of them this app may change. */
    private val config: () -> ChatConfigView = { ChatConfigView.NONE },
    /** The model id the host reports for this chat's session (E6), used when the chat itself has not named a model yet. */
    private val sessionModel: () -> String? = { null },
    /** The characters the host wants completions for (`@`, `/`), as it said in `initialize`. None means the composer never asks. */
    private val completionTriggers: () -> List<String> = { emptyList() },
    /** Asks the host what it suggests for [text] with the cursor at [offset] in this chat's message box. */
    private val completions: suspend (chatUri: String, text: String, offset: Int) -> CompletionsResult? = { _, _, _ -> null },
) {
    /**
     * What the host suggests for the word at the end of [text], or nothing. Asked only when the chat can be written to and [text]
     * ends in a word that starts with one of the host's trigger characters. Typing never waits on this and never fails because of
     * it: a host that does not answer, refuses, or sends something that does not fit the text gives an empty list.
     */
    suspend fun suggest(text: String): List<Suggestion> {
        usable() ?: return emptyList()
        Completions.wordStart(text, completionTriggers()) ?: return emptyList()
        val answer = try {
            completions(chatUri, text, text.length)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } ?: return emptyList()
        return Completions.suggestions(answer.items, text)
    }

    /** [model] as it goes on the wire: with the host's own defaults for the settings the person left alone (see [ModelOptions.prepare]). */
    private fun wire(model: ModelChoice?): ModelChoice? = model?.let { ModelOptions.prepare(models(), it) }

    /** The models a message in this chat may be sent with, as the host offers them now. */
    fun modelOptions(): List<ModelOption> = models()

    /** The model in use in this chat now: from the running or latest turn, the chat's draft, or the session's model (E6). */
    fun modelInUse(): ModelChoice? = ModelOptions.inUse(chat(), models(), sessionModel())

    /** This chat's mode and approvals now. */
    fun configView(): ChatConfigView = config()

    /**
     * Sets this chat's mode or approvals. Only a setting the host shows for this chat, lets the chat change for itself and offers that value
     * for (and allows now) is sent, and only when it differs from what is in force. Giving the agent more freedom (Allow all, Assisted,
     * Autopilot) goes through the device check first, in this app's own words, and is looked up again after it; taking freedom away never
     * does, like denying a tool call. Nothing counts as done until the host echoes it, so what the screen shows afterwards is what the host holds.
     */
    suspend fun setConfig(key: String, value: String): InteractResult {
        usable() ?: return InteractResult.NotAllowed
        val control = config().control(key) ?: return InteractResult.InvalidConfig
        if (!control.writable || !control.offers(value)) return InteractResult.InvalidConfig
        if (control.current == value) return InteractResult.Blank
        if (control.loosens(value)) {
            if (!confirmed(ApprovalRequest(toolName = ChatConfigPrompt.name(control, value), summary = ChatConfigPrompt.SUMMARY, title = ChatConfigPrompt.TITLE))) {
                return InteractResult.NotConfirmed
            }
            // The person took their time: look again, so a setting the host withdrew meanwhile is not sent blind.
            if (usable() == null) return InteractResult.NotAllowed
            val now = config().control(key) ?: return InteractResult.InvalidConfig
            if (!now.writable || !now.offers(value)) return InteractResult.InvalidConfig
        }
        return deliver(ChatConfigActions.set(key, value))
    }

    /** Why [files] cannot go with a message on [model] (or on the model in use, when none is named), or null when they can. Checked as the host describes the model now. */
    private fun attachmentProblem(files: List<ComposerAttachment>, model: ModelChoice?): AttachmentProblem? {
        if (files.isEmpty()) return null
        val id = (model ?: modelInUse())?.id
        return Attachments.problem(files, models().firstOrNull { it.id == id }?.supportsVision)
    }

    /** [attachments] are files the person picked for this message; they go as embedded resources and are checked first (see [Attachments.problem]). */
    suspend fun send(text: String, model: ModelChoice? = null, agent: AgentPick = AgentPick.Keep, attachments: List<ComposerAttachment> = emptyList()): InteractResult {
        val state = usable() ?: return InteractResult.NotAllowed
        if (text.isBlank()) return InteractResult.Blank
        if (model != null && !ModelOptions.isOffered(models(), model)) return InteractResult.InvalidModel
        val resolved = resolveAgent(agent, state) ?: return InteractResult.InvalidAgent
        attachmentProblem(attachments, model)?.let { return InteractResult.InvalidAttachments(it) }
        val files = Completions.wires(text, attachments)
        // A turn already running cannot take a second one: the message waits in the queue and starts when it ends.
        val action = if (state.activeTurn == null) {
            ChatActions.startTurn(newId(), now(), text, model = wire(model), agent = resolved.uri, attachments = files)
        } else {
            ChatActions.queueMessage(newId(), text, wire(model), resolved.uri, files)
        }
        return deliver(action)
    }

    /** The agent address a message carries; [uri] is null for none. */
    private class ResolvedAgent(val uri: String?)

    /** [AgentPick.Keep] is the chat's own agent, so sending never changes it by accident; a pick must be one the host offers, else null. */
    private fun resolveAgent(pick: AgentPick, state: ChatState): ResolvedAgent? = when (pick) {
        AgentPick.Keep -> ResolvedAgent(CustomAgents.inUse(state))
        AgentPick.None -> ResolvedAgent(null)
        is AgentPick.Use -> if (agents().any { it.uri == pick.uri }) ResolvedAgent(pick.uri) else null
    }

    suspend fun cancel(): InteractResult {
        val state = usable() ?: return InteractResult.NotAllowed
        val turn = state.activeTurn ?: return InteractResult.NoActiveTurn
        return deliver(ChatActions.cancelTurn(turn.id))
    }

    suspend fun answer(requestId: String, answers: Map<String, AnswerValue>): InteractResult =
        usable()?.let { deliver(ChatActions.completeInput(requestId, InputResponse.ACCEPT, answers)) } ?: InteractResult.NotAllowed

    /**
     * Answers a single free-text question by [requestId], checking that it is still waiting in the running turn and still a
     * single free-text question whose bounds [text] meets. Used when answering from a notification, where the chat was not
     * already open on screen.
     */
    suspend fun answerText(requestId: String, text: String): InteractResult {
        val state = usable() ?: return InteractResult.NotAllowed
        if (text.isBlank()) return InteractResult.Blank
        val request = InputRequests.find(state, requestId) ?: return InteractResult.NoSuchRequest
        val form = InputForm.from(request) ?: return InteractResult.NoSuchRequest
        val question = form.questions.singleOrNull()?.takeIf { it.kind == QuestionKind.TEXT } ?: return InteractResult.NoSuchRequest
        val checked = form.check(mapOf(question.id to FormValue.Text(text))) as? FormCheck.Ready ?: return InteractResult.Blank
        return deliver(ChatActions.completeInput(requestId, InputResponse.ACCEPT, checked.answers))
    }

    suspend fun declineInput(requestId: String): InteractResult =
        usable()?.let { deliver(ChatActions.completeInput(requestId, InputResponse.DECLINE)) } ?: InteractResult.NotAllowed

    suspend fun dismissInput(requestId: String): InteractResult =
        usable()?.let { deliver(ChatActions.completeInput(requestId, InputResponse.CANCEL)) } ?: InteractResult.NotAllowed

    /** A message that steers the turn running now. Needs a running turn: with none, a new message is [send], not a steer. */
    suspend fun steer(text: String, model: ModelChoice? = null, agent: AgentPick = AgentPick.Keep, attachments: List<ComposerAttachment> = emptyList()): InteractResult {
        val state = usable() ?: return InteractResult.NotAllowed
        if (text.isBlank()) return InteractResult.Blank
        if (state.activeTurn == null) return InteractResult.NoActiveTurn
        if (model != null && !ModelOptions.isOffered(models(), model)) return InteractResult.InvalidModel
        val resolved = resolveAgent(agent, state) ?: return InteractResult.InvalidAgent
        attachmentProblem(attachments, model)?.let { return InteractResult.InvalidAttachments(it) }
        return deliver(ChatActions.steerTurn(newId(), text, wire(model), resolved.uri, Completions.wires(text, attachments)))
    }

    /** Explicitly queues a user message to run after the active turn (or starts a turn if the chat is already idle). */
    suspend fun queue(text: String, model: ModelChoice? = null, agent: AgentPick = AgentPick.Keep, attachments: List<ComposerAttachment> = emptyList()): InteractResult =
        send(text, model, agent, attachments)

    /** Stops the currently running turn (if any) and immediately starts a new turn with [text]. */
    suspend fun stopAndSend(text: String, model: ModelChoice? = null, agent: AgentPick = AgentPick.Keep, attachments: List<ComposerAttachment> = emptyList()): InteractResult {
        val state = usable() ?: return InteractResult.NotAllowed
        if (text.isBlank()) return InteractResult.Blank
        if (model != null && !ModelOptions.isOffered(models(), model)) return InteractResult.InvalidModel
        val resolved = resolveAgent(agent, state) ?: return InteractResult.InvalidAgent
        // Checked before the running turn is stopped, so a refusal leaves it running.
        attachmentProblem(attachments, model)?.let { return InteractResult.InvalidAttachments(it) }
        val active = state.activeTurn
        if (active != null) {
            val stopped = deliver(ChatActions.cancelTurn(active.id))
            if (!InteractMessages.succeeded(stopped)) return stopped
        }
        return deliver(ChatActions.startTurn(newId(), now(), text, model = wire(model), agent = resolved.uri, attachments = Completions.wires(text, attachments)))
    }

    /**
     * Restores the conversation to the checkpoint immediately before [beforeTurnId], removing [beforeTurnId] and any later turns.
     * When [beforeTurnId] is the first turn in the chat, this clears all turns ("Start Over").
     */
    suspend fun restoreCheckpoint(beforeTurnId: String): InteractResult {
        val state = usable() ?: return InteractResult.NotAllowed
        val previousTurnId = previousTurnOf(state, beforeTurnId) ?: return InteractResult.NoSuchRequest
        return deliver(ChatActions.truncate(previousTurnId.id))
    }

    /** Clears all turns in the chat ("Start Over"). */
    suspend fun startOver(): InteractResult {
        val state = usable() ?: return InteractResult.NotAllowed
        if (state.turns.isEmpty() && state.activeTurn == null) return InteractResult.NoSuchRequest
        return deliver(ChatActions.truncate(null))
    }

    /**
     * Truncates the conversation to the point immediately before [turnId] and starts a new turn with [newText].
     * If truncation is not accepted by the host, the new turn is never sent.
     */
    suspend fun editAndResend(turnId: String, newText: String, model: ModelChoice? = null, agent: AgentPick = AgentPick.Keep): InteractResult {
        val state = usable() ?: return InteractResult.NotAllowed
        if (newText.isBlank()) return InteractResult.Blank
        if (model != null && !ModelOptions.isOffered(models(), model)) return InteractResult.InvalidModel
        val resolved = resolveAgent(agent, state) ?: return InteractResult.InvalidAgent
        val previousTurnId = previousTurnOf(state, turnId) ?: return InteractResult.NoSuchRequest
        // The message keeps the files it went with: editing its words, or sending it again, must not silently drop them.
        val kept = (state.turns.firstOrNull { it.id == turnId }?.message ?: state.activeTurn?.takeIf { it.id == turnId }?.message)?.attachments.orEmpty()
        val truncated = deliver(ChatActions.truncate(previousTurnId.id))
        if (!InteractMessages.succeeded(truncated)) return truncated
        return deliver(ChatActions.startTurn(newId(), now(), newText, model = wire(model), agent = resolved.uri, attachments = kept))
    }

    /**
     * Retries or regenerates [turnId]. When [turnId] is the latest turn, no turn is active, and the turn ended with a resumable error
     * (and no model/agent override is requested), dispatches `chat/turnResume`. Otherwise truncates to the point before [turnId] and
     * re-sends that turn's user message.
     */
    suspend fun retryTurn(turnId: String, model: ModelChoice? = null, agent: AgentPick = AgentPick.Keep): InteractResult {
        val state = usable() ?: return InteractResult.NotAllowed
        val idx = state.turns.indexOfFirst { it.id == turnId }
        if (idx < 0) return InteractResult.NoSuchRequest
        val turn = state.turns[idx]
        val isLast = idx == state.turns.lastIndex && state.activeTurn == null
        val resumable = turn.state == TurnState.ERROR && (turn.responseParts.lastOrNull() as? ResponsePartError)?.value?.resumable == true
        if (isLast && resumable && model == null && agent == AgentPick.Keep) {
            return deliver(ChatActions.resumeTurn(turnId))
        }
        val effectiveModel = model ?: modelInUse()?.takeIf { ModelOptions.isOffered(models(), it) }
        return editAndResend(turnId, turn.message.text, effectiveModel, agent)
    }

    /** Removes a pending (steering or queued) message by its [id]. */
    suspend fun removePending(id: String): InteractResult {
        val state = usable() ?: return InteractResult.NotAllowed
        return when {
            state.steeringMessage?.id == id -> deliver(ChatActions.removeSteeringMessage(id))
            state.queuedMessages.orEmpty().any { it.id == id } -> deliver(ChatActions.removeQueuedMessage(id))
            else -> InteractResult.NoSuchRequest
        }
    }

    /** Reorders the queued messages to [order], which must be a permutation of the current queued message ids. */
    suspend fun reorderQueue(order: List<String>): InteractResult {
        val state = usable() ?: return InteractResult.NotAllowed
        val currentIds = state.queuedMessages.orEmpty().map { it.id }
        if (currentIds.size < 2 || order.size != currentIds.size || order.toSet() != currentIds.toSet()) {
            return InteractResult.NoSuchRequest
        }
        if (order == currentIds) return InteractResult.Blank
        return deliver(ChatActions.reorderQueuedMessages(order))
    }

    /**
     * Validates [text], [model], and [agent] against this chat's current offerings and builds a protocol [Message] for
     * `createChat(..., initialMessage = ...)` (used by Fork & Send and Ask in Side Chat). Returns null when not allowed or invalid.
     */
    fun buildInitialMessage(text: String, model: ModelChoice? = null, agent: AgentPick = AgentPick.Keep): Message? {
        val state = usable() ?: return null
        if (text.isBlank()) return null
        if (model != null && !ModelOptions.isOffered(models(), model)) return null
        val resolved = resolveAgent(agent, state) ?: return null
        return ChatActions.message(text, wire(model), resolved.uri)
    }

    /** Wrapper for the turn id before a target turn (`id == null` means before the very first turn). */
    private class PreviousTurn(val id: String?)

    private fun previousTurnOf(state: ChatState, turnId: String): PreviousTurn? {
        if (state.activeTurn?.id == turnId) return PreviousTurn(state.turns.lastOrNull()?.id)
        val idx = state.turns.indexOfFirst { it.id == turnId }
        if (idx < 0) return null
        return PreviousTurn(if (idx == 0) null else state.turns[idx - 1].id)
    }

    /**
     * Tells the host (and so any other screen showing the same question) what has been entered so far for one question.
     * A null [answer] clears it. Nothing is sent for a question that is not waiting any more.
     */
    suspend fun saveDraft(requestId: String, questionId: String, answer: AnswerValue?): InteractResult {
        val state = usable() ?: return InteractResult.NotAllowed
        if (!InputRequests.isWaiting(state, requestId)) return InteractResult.NoSuchRequest
        return deliver(ChatActions.draftAnswer(requestId, questionId, answer))
    }

    /** Lets the agent see the output of a tool call that asked to be reviewed first, after the device check. */
    suspend fun approveResult(toolCallId: String): InteractResult {
        val pending = lookupResult(toolCallId) ?: return refusal()
        if (!confirmed(ApprovalRequest(pending.toolName, pending.summary, forResult = true))) return InteractResult.NotConfirmed
        val current = lookupResult(toolCallId) ?: return refusal()
        return deliver(ChatActions.confirmToolResult(current.turnId, toolCallId, approved = true))
    }

    /** Keeps the output of a tool call from the agent. No device check: saying no is always safe. */
    suspend fun denyResult(toolCallId: String): InteractResult {
        val pending = lookupResult(toolCallId) ?: return refusal()
        return deliver(ChatActions.confirmToolResult(pending.turnId, toolCallId, approved = false))
    }

    /**
     * Allows a waiting tool call, after the device check. [optionId] is one of the host's own options, if it offered any. With [seen], the
     * request as the person read it, a call that is not that one any more is refused, before the check and again after it. [onSending] is
     * called once nothing more stands in the way, just before it is sent.
     */
    suspend fun approve(toolCallId: String, optionId: String? = null, seen: SeenCall? = null, onSending: () -> Unit = {}): InteractResult {
        moved(toolCallId, seen)?.let { return it }
        val pending = lookup(toolCallId, optionId, approves = true) ?: return refusal()
        val picked = optionId?.let { id -> pending.choices.firstOrNull { it.optionId == id }?.label }
        if (!confirmed(ApprovalRequest(pending.toolName, pending.summary, choice = picked))) return InteractResult.NotConfirmed
        // The person took their time: look again, so a call that finished or was answered elsewhere is not approved blind.
        moved(toolCallId, seen)?.let { return it }
        val current = lookup(toolCallId, optionId, approves = true) ?: return refusal()
        onSending()
        return deliver(ChatActions.approveTool(current.turnId, toolCallId, optionId))
    }

    /** Refuses a waiting tool call. No device check: saying no is always safe. [seen] and [onSending] are as for [approve]. */
    suspend fun deny(toolCallId: String, optionId: String? = null, seen: SeenCall? = null, onSending: () -> Unit = {}): InteractResult {
        moved(toolCallId, seen)?.let { return it }
        val pending = lookup(toolCallId, optionId, approves = false) ?: return refusal()
        onSending()
        return deliver(ChatActions.denyTool(pending.turnId, toolCallId, optionId))
    }

    private fun usable(): ChatState? = chat()?.takeIf { available(it, canInteract()) }

    /** Why the call with [toolCallId] is not there to be decided as the person read it; null when it is, or when the chat knows nothing of it. */
    private fun moved(toolCallId: String, seen: SeenCall?): InteractResult? {
        val state = usable() ?: return null
        val waiting = PendingApproval.waitingCall(state, toolCallId) ?: return PendingApproval.decided(state, toolCallId)
        return if (seen != null && !seen.matches(SeenCall.of(waiting))) InteractResult.Changed else null
    }

    private fun lookup(toolCallId: String, optionId: String?, approves: Boolean): PendingApproval? {
        val pending = usable()?.let { PendingApproval.find(it, toolCallId) } ?: return null
        if (optionId == null) return pending
        // An option the host did not offer, or one that means the opposite, is never sent.
        return pending.takeIf { p -> p.choices.any { it.optionId == optionId && it.approves == approves } }
    }

    private fun lookupResult(toolCallId: String): PendingApproval? = usable()?.let { PendingApproval.findResult(it, toolCallId) }

    private fun refusal(): InteractResult = if (usable() == null) InteractResult.NotAllowed else InteractResult.NoSuchRequest

    private suspend fun confirmed(request: ApprovalRequest): Boolean =
        try {
            gate.confirm(request)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }

    private suspend fun deliver(action: StateAction): InteractResult =
        try {
            InteractResult.Sent(dispatch(chatUri, action))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            InteractResult.NotSent(e)
        }

    companion object {
        /** True when the person may act in [chat] right now: the connection allows it and the host shows the chat as interactive (absent means full). */
        fun available(chat: ChatState?, canInteract: Boolean): Boolean =
            canInteract && chat != null && (chat.interactivity ?: ChatInteractivity.FULL) == ChatInteractivity.FULL
    }
}

/** Questions the agent has asked in the running turn. */
internal object InputRequests {
    /** True when [requestId] is a question still waiting for an answer. */
    fun isWaiting(chat: ChatState, requestId: String): Boolean =
        find(chat, requestId) != null

    /** The unanswered request with [requestId] in the running turn, or null if it has been answered or the turn has ended. */
    fun find(chat: ChatState, requestId: String): ChatInputRequest? =
        chat.activeTurn?.responseParts.orEmpty()
            .filterIsInstance<ResponsePartInputRequest>()
            .firstOrNull { it.value.request.id == requestId && it.value.response == null }
            ?.value?.request
}
