package dev.ahpclient.clienttools

import dev.ahpclient.phone.PhoneDecisionRequest
import dev.ahpclient.phone.RowDecision
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/*
 * Where a gate waiting for the person's decision is shown (nexus docs/proposals/2026-11-08-hostline-nexus-integration-spec.md, 5.1).
 * The decision card of the app reads [DecisionInbox.pending] and answers through [DecisionInbox.submit] or [DecisionInbox.dismiss]; the
 * phone_request_decision tool waits in [DecisionInbox.ask]. The inbox decides nothing and signs nothing: it carries a request to a screen and
 * the person's choices back, and PhoneDecider checks and signs them.
 */
class DecisionInbox(
    /** Called when a request starts waiting for the person, to bring it to their attention when the app is not in front. */
    private val onWaiting: (PhoneDecisionRequest) -> Unit = {},
    /** Called when it stops waiting, whichever way it ended, so that notice can be taken away. */
    private val onDone: (PhoneDecisionRequest) -> Unit = {},
) : DecisionPrompter {
    private class Waiting(val request: PhoneDecisionRequest, val answer: CompletableDeferred<List<RowDecision>?>)

    // One gate at a time: a second waits behind the first, and its own expiry bounds the wait (PhoneTools).
    private val turn = Mutex()
    private val current = MutableStateFlow<Waiting?>(null)
    private val _pending = MutableStateFlow<PhoneDecisionRequest?>(null)

    /** The gate on screen now, or null. */
    val pending: StateFlow<PhoneDecisionRequest?> = _pending.asStateFlow()

    override suspend fun ask(request: PhoneDecisionRequest): List<RowDecision>? = turn.withLock {
        val waiting = Waiting(request, CompletableDeferred())
        current.value = waiting
        _pending.value = request
        onWaiting(request)
        try {
            waiting.answer.await()
        } finally {
            current.value = null
            _pending.value = null
            onDone(request)
        }
    }

    /**
     * The person's choices for the gate on screen. Refused, with nothing changed, when that gate is no longer the one waiting (it expired, or
     * another took its place), so a screen that was slow cannot answer a gate it was not showing.
     *
     * @return true when the choices were taken.
     */
    fun submit(gateId: String, choices: List<RowDecision>): Boolean = finish(gateId, choices)

    /** The person dismissed the gate. Same rule as [submit]. */
    fun dismiss(gateId: String): Boolean = finish(gateId, null)

    private fun finish(gateId: String, choices: List<RowDecision>?): Boolean {
        val waiting = current.value ?: return false
        if (waiting.request.gateId != gateId) return false
        return waiting.answer.complete(choices)
    }
}

/** Turns the link a notification may carry into the address of the session it names, or null when it names nothing the app may open. */
object SessionLinks {
    private const val PREFIX = "agent-host-session://ahp-session/"
    private val ID = Regex("^[A-Za-z0-9._-]{1,128}$")

    fun toSessionUri(link: String): String? {
        if (!link.startsWith(PREFIX)) return null
        val id = link.removePrefix(PREFIX)
        return if (ID.matches(id)) "ahp-session:/$id" else null
    }
}
