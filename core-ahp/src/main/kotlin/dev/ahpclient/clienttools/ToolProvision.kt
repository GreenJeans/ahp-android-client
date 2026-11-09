package dev.ahpclient.clienttools

import com.microsoft.agenthostprotocol.generated.ChatState
import com.microsoft.agenthostprotocol.generated.StateAction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/*
 * Keeping the phone's tools on offer to one session (nexus docs/proposals/2026-11-08-hostline-nexus-integration-spec.md, 5.2 and 5.3).
 *
 * The host forgets a client about 30 seconds after its connection drops (Phase 0, docs/verification/active-client.md), so offering the
 * tools once is not enough: they are offered again every time the connection comes back, and withdrawn when the person turns Provide
 * tools off. While they are on offer, every chat of the session is watched for calls to them.
 */

/**
 * One session's tool offer. Make one per (host, session) while Provide tools is on for it, run [offer] and one [serve] per open chat in
 * coroutines of a scope the switch cancels, and nothing is on offer after the scope ends.
 */
class ToolProvision(
    private val host: ClientToolHost,
    /** Sends an action to the session's channel. Throws when it cannot be sent. */
    private val toSession: suspend (StateAction) -> Unit,
    private val retryDelayMillis: Long = RETRY_DELAY_MS,
) {
    /**
     * Offers the tools each time [online] turns true (the connection is up and the session's state is current), and withdraws them when
     * this is cancelled. A publish that fails is tried again a few times, then left until the next time [online] turns true. Runs until cancelled.
     */
    suspend fun offer(online: Flow<Boolean>) {
        try {
            online.distinctUntilChanged().collect { up -> if (up) publish() }
        } finally {
            // Best effort and quick: if the connection is already gone the host drops the client itself, about 30 seconds later.
            withContext(NonCancellable) {
                withTimeoutOrNull(WITHDRAW_TIMEOUT_MS) {
                    try {
                        toSession(host.withdrawAction())
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // Nothing to do: see above.
                    }
                }
            }
        }
    }

    private suspend fun publish() {
        repeat(PUBLISH_ATTEMPTS) { attempt ->
            try {
                toSession(host.publishAction())
                return
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (attempt < PUBLISH_ATTEMPTS - 1) delay(retryDelayMillis)
            }
        }
    }

    /**
     * Answers the calls to the phone's tools in one chat, through [toChat], for as long as this runs. Only a state the host has just
     * confirmed is acted on: [fresh] is false while [chat] is a copy kept from an earlier visit, and a call in that copy may already have
     * been failed by the host.
     */
    suspend fun serve(chat: Flow<ChatState?>, fresh: Flow<Boolean>, toChat: suspend (StateAction) -> Unit) {
        combine(chat, fresh) { state, isFresh -> state.takeIf { isFresh } }.collect { state ->
            if (state != null) host.react(state, toChat)
        }
    }

    private companion object {
        const val RETRY_DELAY_MS = 1_000L
        const val PUBLISH_ATTEMPTS = 3
        const val WITHDRAW_TIMEOUT_MS = 2_000L
    }
}
