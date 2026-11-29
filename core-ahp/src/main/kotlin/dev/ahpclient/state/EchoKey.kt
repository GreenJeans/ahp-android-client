package dev.ahpclient.state

import com.microsoft.agenthostprotocol.Ahp
import com.microsoft.agenthostprotocol.generated.StateAction
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * What an echo that carries no `origin` must match to answer a sent action. A turn is named by its `turnId`, which this client
 * made up and nobody else uses, and the host may rewrite the rest of it (a message's attachments, the chat it is answered on).
 * Anything else must come back exactly as it was sent, compared as the JSON it encodes to. A [text] of null (an action that
 * could not be encoded) matches nothing.
 *
 * Accepted bound (hostline skills pass record e2a83e1, D2: claim confirmed, disposition re-graded to accept). On an echo with
 * no `origin`, the content fallback in `HostSession.resolveDispatch` completes the *oldest* waiting dispatch whose key matches.
 * So two in-flight sends that encode to identical JSON on the same channel can have their outcomes swapped with each other, and
 * only with each other: a differing payload never matches. Nothing else is affected:
 *  - a turn is named by its unique `turnId`, so turns cannot be crossed;
 *  - state stays correct, because the echo is applied before it is matched; only the *reported outcome* (the toast) can be
 *    attributed to the wrong one of two byte-identical actions.
 *
 * Deliberately no "exactly one candidate" guard: with two identical sends in flight, each echo would see two candidates, so both
 * would stay unanswered and time out as NoReply even though the host accepted both. Oldest-first is the better failure.
 */
internal data class EchoKey(val text: String?, val anyChannel: Boolean) {
    fun matches(other: EchoKey): Boolean = text != null && this == other

    companion object {
        private const val TURN_STARTED = "chat/turnStarted"

        fun of(action: StateAction): EchoKey {
            val json = try {
                Ahp.json.encodeToJsonElement(StateAction.serializer(), action) as? JsonObject
            } catch (_: Exception) {
                null
            } ?: return EchoKey(null, anyChannel = false)
            val type = (json["type"] as? JsonPrimitive)?.contentOrNull
            val turnId = (json["turnId"] as? JsonPrimitive)?.contentOrNull
            return if (type == TURN_STARTED && turnId != null) EchoKey("$type:$turnId", anyChannel = true) else EchoKey(json.toString(), anyChannel = false)
        }
    }
}
