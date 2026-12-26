package dev.ahpclient.state

import com.microsoft.agenthostprotocol.generated.ConfirmationOptionKind
import com.microsoft.agenthostprotocol.generated.SessionInputRequest
import com.microsoft.agenthostprotocol.generated.SessionInputRequestChatInput
import com.microsoft.agenthostprotocol.generated.SessionInputRequestToolAuthentication
import com.microsoft.agenthostprotocol.generated.SessionInputRequestToolClientExecution
import com.microsoft.agenthostprotocol.generated.SessionInputRequestToolConfirmation
import com.microsoft.agenthostprotocol.generated.SessionState
import com.microsoft.agenthostprotocol.generated.StringOrMarkdown
import com.microsoft.agenthostprotocol.generated.ToolCallConfirmationStatePendingConfirmation
import com.microsoft.agenthostprotocol.generated.ToolCallConfirmationStatePendingResultConfirmation
import com.microsoft.agenthostprotocol.generated.ToolCallPendingConfirmationState
import com.microsoft.agenthostprotocol.generated.ToolCallStatePendingConfirmation
import com.microsoft.agenthostprotocol.generated.ToolInput
import dev.ahpclient.platform.Instant
import dev.ahpclient.platform.Locale
import dev.ahpclient.platform.ZoneId
import dev.ahpclient.platform.defaultLocale
import dev.ahpclient.platform.formatShortTime
import dev.ahpclient.platform.systemDefaultZone

/** One labelled part of a request, whole. A part too long for that is left out, never cut, and the request is then not decided on the card. */
data class AskLine(val label: String, val text: String)

/** One button on the card. [label] says what pressing it does, and is never cut. [optionId] is the host's own option, or null for a plain approve or deny. */
data class AskChoice(val label: String, val approves: Boolean, val optionId: String?)

/**
 * The tool call as the person read it, compared with the live one before anything is sent. The session's copy of a call and the chat's copy
 * are written separately by the host, so wording that only one of them carries is not a change; the input and the options must be the same,
 * since those are what is being allowed.
 */
data class SeenCall(
    val toolName: String,
    val input: ToolInput?,
    val options: List<Option>,
    val intention: String?,
    val message: String?,
) {
    data class Option(val id: String, val label: String, val approves: Boolean)

    fun matches(live: SeenCall): Boolean =
        toolName == live.toolName && input == live.input && options == live.options &&
            sameWords(intention, live.intention) && sameWords(message, live.message)

    private fun sameWords(a: String?, b: String?) = a == null || b == null || a == b

    companion object {
        fun of(call: ToolCallPendingConfirmationState) = SeenCall(
            toolName = call.toolName,
            input = call.toolInput,
            options = call.options.orEmpty().map { Option(it.id, it.label, it.kind == ConfirmationOptionKind.APPROVE) },
            intention = call.intention?.takeIf { it.isNotBlank() },
            message = SessionDetail.plain(call.invocationMessage)?.takeIf { it.isNotBlank() },
        )
    }
}

/** What a button on the card asks for: which call, which way, and the request as it was when the person read it. */
data class GateDecision(val chat: String, val toolCallId: String, val approve: Boolean, val optionId: String?, val seen: SeenCall)

/** Where a request can be decided. */
sealed interface AskWay {
    /** On the card, once all of the request has been shown. */
    data class Here(val chat: String, val toolCallId: String, val choices: List<AskChoice>, val seen: SeenCall) : AskWay

    /** In the session, for [reason]; [button] is the way there. */
    data class InSession(val reason: String, val button: String) : AskWay

    /** Not in this app at all, for [reason]. */
    data class Desk(val reason: String) : AskWay
}

/**
 * What one waiting session asks, for its card in the inbox: [ask] in one line, [details] with everything the line leaves out, and [way],
 * where it can be decided. [chatTitle] names the chat that asks when it is not the session's main one.
 */
data class AskCard(val ask: String, val chatTitle: String?, val details: List<AskLine>, val way: AskWay) {
    /** Whether the whole request fits on the card. When it does not, the card says [AskText.READ_TO_DECIDE] in place of the buttons. */
    val fits: Boolean
        get() = details.sumOf { it.text.length } <= MAX_CARD_CHARS && details.sumOf { line -> line.text.count { it == '\n' } + 1 } <= MAX_CARD_LINES

    companion object {
        /** The longest ask line. A longer request is named by its tool, with the words among the [details]. */
        const val MAX_ASK = 90
        const val MAX_CARD_CHARS = 280
        const val MAX_CARD_LINES = 6

        /** The most text one part may have to be read, and decided on, in the inbox. */
        const val MAX_PART = 4_000
        const val MAX_CHOICES = 4
        const val MAX_CHOICE_LABEL = 60
        private const val MAX_NAME_IN_BUTTON = 32
        private const val MAX_LISTED = 10
        private val LIMITS = ToolDetail.Limits(text = MAX_PART, inputFields = 40, inputValue = MAX_PART)
        private const val OPEN_TO_DECIDE = "Open to decide"

        /** Null when nothing is asked of the person. Work handed to a client is not (see [WaitingEpisodes]). */
        fun from(state: SessionState): AskCard? {
            val asked = state.inputNeeded.orEmpty().filter { it !is SessionInputRequestToolClientExecution }
            val only = asked.singleOrNull() ?: return several(asked)
            return when (only) {
                is SessionInputRequestToolConfirmation -> when (val call = only.value.toolCall) {
                    is ToolCallConfirmationStatePendingConfirmation -> toolCall(state, only.value.chat, call.value)
                    is ToolCallConfirmationStatePendingResultConfirmation -> {
                        val name = oneLine(call.value.displayName.ifBlank { call.value.toolName })
                        AskCard(
                            ask = "Let the agent see a tool's result",
                            chatTitle = chatTitle(state, only.value.chat),
                            details = listOf(AskLine("Tool", name)),
                            way = AskWay.InSession("The result is shown in the session.", OPEN_TO_DECIDE),
                        )
                    }
                    else -> unknown()
                }
                is SessionInputRequestChatInput -> question(state, only)
                is SessionInputRequestToolAuthentication -> AskCard(
                    ask = "Sign in to a tool",
                    chatTitle = chatTitle(state, only.value.chat),
                    details = listOf(AskLine("Tool", SessionDetail.describe(only).text)),
                    way = AskWay.Desk("This app cannot sign in to a tool."),
                )
                else -> unknown()
            }
        }

        private fun unknown() = AskCard("The agent is waiting for input", null, emptyList(), AskWay.Desk("This app does not know this kind of request."))

        /** Several at once are only listed, a line for each: every one is read whole, and decided, in the session. */
        private fun several(asked: List<SessionInputRequest>): AskCard? {
            if (asked.isEmpty()) return null
            val listed = asked.take(MAX_LISTED).mapIndexed { index, request -> AskLine("${index + 1}", InputNeededNotifier.tidy(SessionDetail.describe(request).text).orEmpty()) }
            val rest = asked.size - listed.size
            return AskCard(
                ask = "${asked.size} requests are waiting",
                chatTitle = null,
                details = if (rest > 0) listed + AskLine("More", "$rest more in the session") else listed,
                way = AskWay.InSession("Each one is decided on its own, in the session.", OPEN_TO_DECIDE),
            )
        }

        private fun question(state: SessionState, request: SessionInputRequestChatInput): AskCard {
            val view = SessionDetail.describeChatInput(request.value.request)
            val short = isAskLine(view.text)
            val details = buildList {
                if (!short) add(AskLine("Question", view.text))
                view.questions.forEach { question ->
                    val words = listOfNotNull(question.heading, question.prompt).joinToString(": ")
                    if (words.isNotEmpty()) add(AskLine("Question", words))
                    if (question.options.isNotEmpty()) add(AskLine(question.answerKind, question.options.joinToString("\n")))
                }
            }
            val unknown = view.questions.any { it.answerKind == "Unknown" }
            return AskCard(
                ask = if (short) view.text else "The agent has a question",
                chatTitle = chatTitle(state, request.value.chat),
                details = details.filter { it.text.length <= MAX_PART },
                way = if (unknown) AskWay.Desk("It has a question this app cannot show.") else AskWay.InSession("Questions are answered in the session.", "Open to answer"),
            )
        }

        private fun toolCall(state: SessionState, chat: String, call: ToolCallPendingConfirmationState): AskCard {
            val name = oneLine(call.displayName.ifBlank { call.toolName })
            val message = SessionDetail.plain(call.invocationMessage)?.trim()?.ifEmpty { null }
            val words = call.intention?.trim()?.ifEmpty { null } ?: message
            val line = if (words == null) name else "$name: $words"
            val detail = ToolDetail.from(ToolCallStatePendingConfirmation(call), LIMITS)
            val details = buildList {
                if (!isAskLine(line)) {
                    if (!isAskLine(name)) add(AskLine("Tool", name))
                    if (words != null) add(AskLine("Request", words))
                }
                if (message != null && message != words) add(AskLine("What it does", message))
                // Plain text drops where a link goes, and that can be the whole point of the request: then the host's own text is shown too.
                (call.invocationMessage as? StringOrMarkdown.Markdown)?.value?.takeIf { "](" in it }?.let { add(AskLine("As sent", it)) }
                SessionDetail.plain(call.confirmationTitle)?.trim()?.takeIf { it.isNotEmpty() && it != name && it != words }?.let { add(AskLine("Prompt", it)) }
                if (call.toolInput !is ToolInput.ContentReference) detail.input.filter { !it.value.isClipped }.forEach { add(AskLine(it.name, it.value.text)) }
                detail.riskAssessment?.reason?.let { add(AskLine("The host's risk check", it)) }
            }
            return AskCard(
                ask = if (isAskLine(line)) line else if (isAskLine(name)) name else "Run a tool",
                chatTitle = chatTitle(state, chat),
                details = details.filter { it.text.length <= MAX_PART },
                way = wayOf(state, call, name, detail, details),
            )
        }

        private fun wayOf(state: SessionState, call: ToolCallPendingConfirmationState, name: String, detail: ToolDetail, details: List<AskLine>): AskWay {
            val files = call.edits?.items.orEmpty().size
            val choices = choicesOf(call, name)
            // The one test of which call may be decided from outside its chat, shared with the notification.
            val target = ApprovalTarget.from(state)
            return when {
                call.toolInput is ToolInput.ContentReference -> AskWay.Desk("The tool's input is kept on the host and this app cannot show it.")
                files > 0 -> AskWay.InSession("It changes $files ${if (files == 1) "file" else "files"}. The changes are shown in the session.", OPEN_TO_DECIDE)
                detail.hasMore || details.any { it.text.length > MAX_PART } -> AskWay.InSession("The request is too long to show here.", OPEN_TO_DECIDE)
                target == null || choices == null -> AskWay.InSession("Its choices are shown in the session.", OPEN_TO_DECIDE)
                else -> AskWay.Here(target.chat, target.toolCallId, choices, SeenCall.of(call))
            }
        }

        /** Every choice the host offers, a refusal first, or null when one of them cannot be shown whole: a card never hides a choice. */
        private fun choicesOf(call: ToolCallPendingConfirmationState, name: String): List<AskChoice>? {
            val short = name.length <= MAX_NAME_IN_BUTTON
            val approve = if (short) "Approve $name" else "Approve this tool call"
            val deny = if (short) "Deny $name" else "Deny this tool call"
            val offered = call.options.orEmpty()
            if (offered.isEmpty()) return listOf(AskChoice(deny, false, null), AskChoice(approve, true, null))
            val choices = offered.map { option ->
                val approves = option.kind == ConfirmationOptionKind.APPROVE
                AskChoice(oneLine(option.label).ifEmpty { if (approves) approve else deny }, approves, option.id)
            }
            val showable = choices.size <= MAX_CHOICES && choices.all { it.label.length <= MAX_CHOICE_LABEL } &&
                offered.all { it.id.isNotBlank() && it.id.length <= ApprovalTarget.MAX_OPTION_ID } && offered.distinctBy { it.id }.size == offered.size
            return if (showable) choices.sortedBy { it.approves } else null
        }

        private fun chatTitle(state: SessionState, chat: String): String? =
            if (state.chats.size < 2 || chat == state.defaultChat) null else state.chats.firstOrNull { it.resource == chat }?.title?.takeIf { it.isNotBlank() }

        private fun oneLine(text: String) = text.replace(Regex("\\s+"), " ").trim()

        private fun isAskLine(text: String) = text.length <= MAX_ASK && '\n' !in text
    }
}

/** The words of the card that do not come from the host, kept together so review can change them in one place. */
object AskText {
    /** The protocol says nothing about what a request holds up, and leaving the line out would read as "blocks nothing". */
    const val BLOCKS_NOT_RECORDED = "Blocks: not recorded"
    const val AGE_NOT_RECORDED = "Waiting time: not recorded"
    const val READ_TO_DECIDE = "Read to decide"
    const val NOT_READ_YET = "Reading what it asks…"
    const val COULD_NOT_READ = "What it asks could not be read. Open the session to see it."
    const val ACTING_IS_OFF = "This app is not allowed to act for you here."

    fun blocks(known: String?): String = known?.trim()?.takeIf { it.isNotEmpty() }?.let { "Blocks: $it" } ?: BLOCKS_NOT_RECORDED

    /** How long the request has waited, as this app has seen it ([WaitingEpisodes]); never the session's last change, which is something else. */
    fun age(since: Instant?, now: Instant): String {
        val age = since?.let { RelativeTime.format(it, now) } ?: return AGE_NOT_RECORDED
        return when {
            age == "now" -> "Waiting less than a minute"
            age.last() in "mhd" && age.first().isDigit() && ' ' !in age -> "Waiting $age"
            else -> "Waiting since $age"
        }
    }

    fun readAt(at: Instant, zone: ZoneId = systemDefaultZone(), locale: Locale = defaultLocale()): String = "Read from the host at ${formatShortTime(at, zone, locale)}"

    fun desk(reason: String): String = "Needs the desk. $reason It stays waiting until it is answered there."

    /** Why nothing can be decided on a host right now, or null when it can. A decision is never kept to be sent later. */
    fun offline(connection: ConnState?, stale: Boolean): String? {
        val why = when (connection) {
            ConnState.Online -> if (stale) "Waiting for the host's own list." else return null
            ConnState.WaitingForNetwork -> "No network."
            ConnState.Connecting -> "Connecting to the host."
            is ConnState.Reconnecting -> "The connection was lost. Reconnecting."
            else -> "Not connected to the host."
        }
        return "$why Nothing can be decided until it is back."
    }
}

/** How far a decision made on the card has got. Nothing here takes the card away: it goes when the host's list no longer has it. */
sealed interface AskProgress {
    val text: String

    /** Whether this request is over, so that its buttons go. */
    val settled: Boolean get() = false

    /** Whether the card should read the request again, because what it shows is no longer what is asked. */
    val reread: Boolean get() = false

    /** The live request is being read and, for an approval, the device check is up. Nothing has been sent. */
    data object Checking : AskProgress {
        override val text = "Checking the request…"
    }

    data object Sending : AskProgress {
        override val text = "Sending…"
    }

    data class Accepted(val approved: Boolean) : AskProgress {
        override val text = if (approved) "Approved. The host accepted it." else "Denied. The host accepted it."
        override val settled = true
    }

    /** It was not this tap that decided it: answered, changed or withdrawn elsewhere. Nothing was sent. */
    data class Elsewhere(override val text: String, override val settled: Boolean) : AskProgress {
        override val reread = true
    }

    data class Failed(override val text: String) : AskProgress

    companion object {
        fun of(approve: Boolean, result: InteractResult): AskProgress {
            val words = InteractMessages.describeDecision(approve, result)
            return when {
                InteractMessages.succeeded(result) -> Accepted(approve)
                result is InteractResult.AlreadyDecided || result == InteractResult.NoSuchRequest -> Elsewhere(words, settled = true)
                result == InteractResult.Changed -> Elsewhere(words, settled = false)
                else -> Failed(words)
            }
        }
    }
}

/**
 * What a notification may offer to do about a request. An approval is never one of them: the protocol does not say whether what a tool call
 * does can be undone, so it is taken as something that cannot, and that is decided in the app. A refusal runs nothing. Neither a refusal nor
 * an answer is offered beside words that were cut, or that could not be read.
 */
object NotificationDecisions {
    const val APPROVE_IN_APP = "Open the app to approve."

    private fun wholeRequest(request: InputNeeded) = request.detail != null && !request.detailCut

    fun refusal(request: InputNeeded): AskChoice? {
        val target = request.approval?.takeIf { wholeRequest(request) } ?: return null
        if (target.options.isEmpty()) return AskChoice("Deny", approves = false, optionId = null)
        val refusal = target.options.firstOrNull { !it.approves && !it.labelCut } ?: return null
        return AskChoice(refusal.label, approves = false, optionId = refusal.id)
    }

    fun answer(request: InputNeeded): QuestionTarget? = request.question?.takeIf { wholeRequest(request) }

    /** The notification's expanded text: what is asked and, for a tool call, where it can be approved. */
    fun body(request: InputNeeded): String? = request.detail?.let { if (request.approval != null) "$it\n$APPROVE_IN_APP" else it }
}
