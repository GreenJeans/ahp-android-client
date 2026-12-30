package dev.ahpclient.state

import dev.ahpclient.app.AppName
import com.microsoft.agenthostprotocol.generated.ChatInputQuestionText
import com.microsoft.agenthostprotocol.generated.ConfirmationOptionKind
import com.microsoft.agenthostprotocol.generated.SessionInputRequestChatInput
import com.microsoft.agenthostprotocol.generated.SessionInputRequest
import com.microsoft.agenthostprotocol.generated.SessionInputRequestToolConfirmation
import com.microsoft.agenthostprotocol.generated.SessionState
import com.microsoft.agenthostprotocol.generated.SessionSummary
import com.microsoft.agenthostprotocol.generated.ToolCallConfirmationStatePendingConfirmation
import dev.ahpclient.platform.ConcurrentHashMap
import dev.ahpclient.platform.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * One of the host's own options on the waiting tool call, as a notification button. [label] is the host's text, so it is
 * untrusted: plain, one line and short. [approves] says which way it goes; it is checked again against the live chat when
 * the button is pressed, and an option that now means the opposite, or is gone, is never sent. [labelCut] is set when [label] is not all
 * of the host's text; such an option is not offered as a button (see [NotificationDecisions]).
 */
data class DecisionOption(val id: String, val label: String, val approves: Boolean, val labelCut: Boolean = false)

/**
 * The one tool call that can be decided from outside its chat: which chat it is in, and which call. With no [options] the choices are
 * a plain Approve and Deny. When the host offered options of its own, they are the choices, in the host's words, with the
 * refusal first. Which of them a notification offers is up to [NotificationDecisions], and what the inbox offers to [AskCard]. It is only ever made by [from], and acting on it still goes through everything an approval on screen goes through.
 */
data class ApprovalTarget(val chat: String, val toolCallId: String, val options: List<DecisionOption> = emptyList()) {
    companion object {
        /** No chat address is longer than this; a longer one is never subscribed to. */
        const val MAX_CHAT_URI = 512

        /** A notification has room for three buttons. */
        const val MAX_BUTTONS = 3

        /** The longest button text; a longer label is cut. */
        const val MAX_LABEL = 28

        /** The longest option id accepted; a longer one is not offered and not decided. */
        const val MAX_OPTION_ID = 200

        /**
         * The call a notification may offer to decide, or null when it may not. That is when the session is waiting on exactly
         * one thing, the thing is a tool call itself (not its output), and the chat it is in is one the session lists. When the
         * host offered options, the buttons are its first refusal and then its approvals, at most [MAX_BUTTONS]; the rest are
         * decided in the app, where the person can see them all. Anything else is decided in the app too.
         */
        fun from(state: SessionState): ApprovalTarget? {
            val only = state.inputNeeded.orEmpty().singleOrNull() as? SessionInputRequestToolConfirmation ?: return null
            val call = only.value.toolCall as? ToolCallConfirmationStatePendingConfirmation ?: return null
            val chat = only.value.chat
            if (chat.isBlank() || chat.length > MAX_CHAT_URI || state.chats.none { it.resource == chat }) return null
            val offered = call.value.options.orEmpty()
            if (offered.isEmpty()) return ApprovalTarget(chat, call.value.toolCallId)
            val usable = offered
                .filter { it.id.isNotBlank() && it.id.length <= MAX_OPTION_ID }
                .distinctBy { it.id }
                .map { option ->
                    val approves = option.kind == ConfirmationOptionKind.APPROVE
                    DecisionOption(option.id, label(option.label, approves), approves, labelCut = oneLine(option.label).length > MAX_LABEL)
                }
            val refusal = usable.firstOrNull { !it.approves }
            val approvals = usable.filter { it.approves }.take(MAX_BUTTONS - if (refusal != null) 1 else 0)
            val buttons = listOfNotNull(refusal) + approvals
            return if (buttons.isEmpty()) null else ApprovalTarget(chat, call.value.toolCallId, buttons)
        }

        private fun oneLine(raw: String): String = raw.replace(Regex("\\s+"), " ").trim()

        private fun label(raw: String, approves: Boolean): String {
            val oneLine = oneLine(raw).ifEmpty { if (approves) "Approve" else "Deny" }
            return if (oneLine.length <= MAX_LABEL) oneLine else oneLine.take(MAX_LABEL - 1).trimEnd() + "…"
        }
    }
}

/**
 * A session that has just started waiting on the user. [detail] is what it is waiting for (the question, or the tool to
 * approve) when that could be read in time; null means only the session [title] is known. [approval] is set when what it is
 * waiting for is one plain tool call that the notification may offer to decide.
 */
/**
 * The one free-text question a notification may offer to answer in place: which chat it is in, and which request. It is only
 * ever made by [from], and answering it still checks the live chat's form rules and capability tier before anything is sent.
 */
data class QuestionTarget(val chat: String, val requestId: String) {
    companion object {
        /** The longest request or question id accepted; a longer one is not offered and not answered from a notification. */
        const val MAX_REQUEST_ID = 200

        /** The longest answer accepted from a notification's text field. */
        const val MAX_ANSWER_CHARS = 4_000

        /**
         * The question a notification may offer to answer, or null when it may not. That is when the session is waiting on
         * exactly one thing, the thing is a chat input request with a single free-text question, and the chat it is in is
         * one the session lists. A choice, number, yes/no or multi-question form is answered in the app instead.
         */
        fun from(state: SessionState): QuestionTarget? {
            val only = state.inputNeeded.orEmpty().singleOrNull() as? SessionInputRequestChatInput ?: return null
            val chat = only.value.chat
            if (chat.isBlank() || chat.length > ApprovalTarget.MAX_CHAT_URI || state.chats.none { it.resource == chat }) return null
            val request = only.value.request
            if (request.id.isBlank() || request.id.length > MAX_REQUEST_ID) return null
            val question = request.questions.orEmpty().singleOrNull() as? ChatInputQuestionText ?: return null
            if (question.value.id.isBlank() || question.value.id.length > MAX_REQUEST_ID) return null
            return QuestionTarget(chat, request.id)
        }
    }
}

data class InputNeeded(
    val resource: String,
    val title: String,
    val detail: String? = null,
    val approval: ApprovalTarget? = null,
    val question: QuestionTarget? = null,
    /** Whether [detail] is not all of what was read: nothing is decided beside words that were cut. */
    val detailCut: Boolean = false,
    /** What kind of ask it is, in a word or two ([WaitingText.shape]); null when it could not be read. */
    val shape: String? = null,
    /** The name of the host the session is on. */
    val place: String? = null,
)

/** What a notification says a session is waiting for: the one thing, or, with several, how many and what the first is. */
object WaitingText {
    fun of(requests: List<SessionInputRequest>): String? {
        val views = requests.map { SessionDetail.describe(it) }
        val first = views.firstOrNull()?.text ?: return null
        if (views.size == 1) return first
        // More than one is decided in the app, where each can be seen: the words say so, since there are no buttons to act on.
        val what = if (views.all { it.kind == "Approval" }) "approvals" else "requests"
        return "${views.size} $what waiting. First: $first. Open the app to decide."
    }

    /** What kind of ask it is: "approval", "question", "sign-in", or how many when there are several. */
    fun shape(requests: List<SessionInputRequest>): String? {
        val kinds = requests.map { SessionDetail.describe(it).kind }
        return when {
            kinds.isEmpty() -> null
            kinds.size == 1 -> kinds.single().lowercase()
            kinds.all { it == "Approval" } -> "${kinds.size} approvals"
            else -> "${kinds.size} requests"
        }
    }
}

/**
 * What reading a waiting session gave: its words, and the tool call to offer buttons for, if there is exactly one. [ask] is the same request
 * for its card in the inbox, and [readAt] when it was read.
 */
data class RequestRead(
    val text: String?,
    val approval: ApprovalTarget? = null,
    val question: QuestionTarget? = null,
    val ask: AskCard? = null,
    val readAt: Instant? = null,
    val shape: String? = null,
)

/**
 * Finds the sessions that have begun waiting on the user between one list and the next. The first list only records
 * who is already waiting, so connecting to a host that has open questions does not notify for all of them; after
 * that, a session is reported once when it enters the state and again only after it has left and re-entered.
 */
class InputNeededDetector {
    private val waiting = HashSet<String>()
    private var seeded = false

    fun onSessions(sessions: List<SessionSummary>): List<InputNeeded> {
        val nowWaiting = sessions.filter(NeedsYou::isWaiting)
        val started = if (seeded) nowWaiting.filter { it.resource !in waiting } else emptyList()
        waiting.clear()
        nowWaiting.forEach { waiting += it.resource }
        seeded = true
        return started.map { InputNeeded(it.resource, it.title.ifBlank { SessionListModel.UNTITLED }) }
    }
}

/**
 * Turns session lists into notifications. A session must still be waiting [debounceMs] after it started, so a question
 * that is answered or withdrawn straight away does not buzz the phone. The session list does not say what the session is
 * waiting for, so after the debounce [readDetail] is asked for it; it gets [readTimeoutMs], and if it is slow, fails or
 * has nothing, the alert goes out with the session title alone rather than not at all. [resolved] is called when a
 * session that was notified stops waiting, so a stale notification can be removed.
 */
class InputNeededNotifier(
    private val sessions: Flow<List<SessionSummary>>,
    private val notify: (InputNeeded) -> Unit,
    private val resolved: (String) -> Unit = {},
    private val debounceMs: Long = DEFAULT_DEBOUNCE_MS,
    private val readDetail: suspend (String) -> RequestRead? = { null },
    private val readTimeoutMs: Long = DEFAULT_READ_TIMEOUT_MS,
) {
    private val detector = InputNeededDetector()
    private val pending = ConcurrentHashMap<String, Job>()
    private val notified = ConcurrentHashMap.newKeySet<String>()

    /** Runs until cancelled. */
    suspend fun run() = coroutineScope {
        sessions.collect { list ->
            val waiting = NeedsYou.waiting(list)
            pending.keys.filter { it !in waiting }.forEach { pending.remove(it)?.cancel() }
            notified.filter { it !in waiting }.forEach { uri ->
                notified.remove(uri)
                resolved(uri)
            }
            detector.onSessions(list).forEach { started ->
                pending[started.resource] = launch {
                    delay(debounceMs)
                    // The job stays registered while the question is read, so a session that stops waiting meanwhile cancels it.
                    val read = read(started.resource)
                    pending.remove(started.resource)
                    notified += started.resource
                    notify(
                        started.copy(
                            detail = read?.text?.let(::tidy),
                            approval = read?.approval,
                            question = read?.question,
                            detailCut = read?.text?.let(::isCut) == true,
                            shape = read?.shape,
                        ),
                    )
                }
            }
        }
    }

    private suspend fun read(resource: String): RequestRead? = try {
        withTimeoutOrNull(readTimeoutMs) { readDetail(resource) }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    companion object {
        const val DEFAULT_DEBOUNCE_MS = 3_000L
        const val DEFAULT_READ_TIMEOUT_MS = 4_000L
        const val MAX_DETAIL_CHARS = 240

        private fun oneLine(text: String): String = text.replace(Regex("\\s+"), " ").trim()

        /** Whether [tidy] leaves some of [text] out. */
        fun isCut(text: String): Boolean = oneLine(text).length > MAX_DETAIL_CHARS

        /** One line of plain text, short enough for a notification. Null when nothing readable is left. */
        fun tidy(text: String): String? {
            val oneLine = oneLine(text)
            if (oneLine.isEmpty()) return null
            return if (oneLine.length <= MAX_DETAIL_CHARS) oneLine else oneLine.take(MAX_DETAIL_CHARS - 1).trimEnd() + "…"
        }
    }
}

/** The persistent notification's words while monitoring is on. */
data class MonitorStatus(val title: String, val text: String) {
    companion object {
        fun from(host: String, sessions: List<SessionSummary>, connection: ConnState): MonitorStatus {
            val title = "Monitoring $host"
            val text = when (connection) {
                ConnState.Online -> {
                    val active = sessions.filter { !it.status.isArchived }
                    val working = if (active.isEmpty()) "No active sessions" else "${active.size} active ${plural(active.size)}"
                    // Every gate, an archived session's too: it raises an alert and has a card in the inbox, so leaving it out would disagree with both.
                    val gates = NeedsYou.count(sessions)
                    if (gates > 0) "$working · ${NeedsYouCopy.gates(gates)}" else working
                }
                ConnState.Connecting -> "Connecting…"
                is ConnState.Reconnecting -> "Connection lost. Reconnecting…"
                ConnState.WaitingForNetwork -> "Waiting for network"
                is ConnState.Failed -> "Disconnected. Open the app for details."
                ConnState.Stopped -> "Stopped"
            }
            return MonitorStatus(title, text)
        }

        private fun plural(count: Int) = if (count == 1) "session" else "sessions"
    }
}

/** What the Quick Settings tile shows: active while monitoring runs, with the same session gates line as the sessions header when there is one. */
data class MonitorTileState(val active: Boolean, val label: String, val subtitle: String) {
    companion object {
        const val LABEL = AppName.MONITOR
        const val OFF_SUBTITLE = "Monitoring off"

        /** [gates] is [NeedsYou.line]: null while the host is not online or has not sent its list, and then the tile says how the connection is. */
        fun from(status: MonitorStatus?, gates: NeedsYouLine?): MonitorTileState {
            if (status == null) return MonitorTileState(active = false, label = LABEL, subtitle = OFF_SUBTITLE)
            return MonitorTileState(active = true, label = LABEL, subtitle = gates?.text ?: status.text)
        }
    }
}
