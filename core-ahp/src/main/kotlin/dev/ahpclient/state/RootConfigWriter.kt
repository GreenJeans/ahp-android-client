package dev.ahpclient.state

import com.microsoft.agenthostprotocol.generated.RootConfigState
import com.microsoft.agenthostprotocol.generated.StateAction
import dev.ahpclient.ahp.CapabilityDeniedException
import kotlin.concurrent.Volatile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonPrimitive

/**
 * Writes one host's root config (`ahp-root://`), one write at a time, without ever showing a value the host has not confirmed.
 *
 * Nothing is applied locally: the store changes only when the host's accepted echo arrives. On a rejection, no answer in time, a dropped
 * connection, or a send that failed part-way, the root channel is subscribed again (on the live connection, or the next one if it is being
 * remade) and the store re-seeded from the host's fresh snapshot: another client may have flipped it, so the cached value is never
 * restored. That re-read is bounded by [rereadTimeoutMs]; if it fails or runs out, the connection is dropped and the session's normal
 * backoff reconnects it.
 *
 * The write and its recovery run in the session's own [scope], not the caller's: a caller that goes away (a sheet dismissed mid-write)
 * stops waiting for the answer, but cannot cancel the write or the re-read. Only [cancel] (the session being closed) does that, at once.
 * [pending] is true for the whole write and recovery, including a re-read that runs out, so a second tap or a late echo cannot race.
 */
class RootConfigWriter internal constructor(
    private val scope: CoroutineScope,
    private val config: () -> RootConfigState?,
    private val dispatchRoot: suspend (StateAction) -> DispatchOutcome,
    private val resubscribeRoot: suspend () -> Unit,
    private val dropConnection: () -> Unit,
    private val rereadTimeoutMs: Long = REREAD_TIMEOUT_MS,
) {
    private val _pending = MutableStateFlow(false)

    /** True while a write, or the re-read after one, waits on the host. */
    val pending: StateFlow<Boolean> = _pending.asStateFlow()

    // Set only by the caller that took pending; read by cancel, possibly from another thread.
    @Volatile
    private var inFlight: Deferred<RootWriteResult>? = null

    /**
     * Sets the boolean [key] to [value], merged into what the host holds, after [RootConfig.patch] has checked it against fresh state.
     * Cancelling the caller only stops it waiting: the write and its recovery carry on, and [pending] stays true until they settle.
     */
    suspend fun setBoolean(key: String, value: Boolean): RootWriteResult {
        if (!_pending.compareAndSet(expect = false, update = true)) return RootWriteResult.Busy
        val write = scope.async { write(key, value) }
        inFlight = write
        // Registered before anyone awaits, so pending is clear by the time an answer is handed back; also runs for a write cancelled
        // before it started, which never reaches its own finally.
        write.invokeOnCompletion { _pending.value = false }
        return try {
            write.await()
        } catch (e: CancellationException) {
            // Either this caller went away (rethrown: nobody is waiting) or the session was closed under a caller still waiting.
            currentCoroutineContext().ensureActive()
            RootWriteResult.Cancelled
        }
    }

    /** Cancels a write or recovery under way, for the session being closed. Pending clears as it ends. */
    internal fun cancel() {
        inFlight?.cancel()
    }

    private suspend fun write(key: String, value: Boolean): RootWriteResult {
        try {
            val fresh = config()
            val property = RootConfig.property(fresh, key)
            if (property != null && property.readOnly != true && fresh?.values?.containsKey(key) == true && RootConfig.booleanValue(fresh, key) == value) {
                return RootWriteResult.Unchanged
            }
            val action = when (val patch = RootConfig.patch(fresh, key, JsonPrimitive(value))) {
                is RootConfig.Patch.Refused -> return RootWriteResult.Refused(patch.reason)
                is RootConfig.Patch.Ready -> patch.action
            }
            val outcome = try {
                dispatchRoot(action)
            } catch (e: CancellationException) {
                throw e
            } catch (_: CapabilityDeniedException) {
                // Refused by the policy before anything was written to the socket: nothing to recover from.
                return RootWriteResult.NotAllowed
            } catch (e: Exception) {
                // A send that failed (an IOException, the connection closing under it, anything else) may or may not have reached the
                // host, so what the host holds is read again, as after a timeout.
                recover()
                return RootWriteResult.NotSent(e)
            }
            if (outcome == DispatchOutcome.Accepted) return RootWriteResult.Done
            recover()
            return RootWriteResult.Unconfirmed(outcome)
        } finally {
            _pending.value = false
        }
    }

    /**
     * Re-reads root state from the host, within [rereadTimeoutMs]. Not shielded from cancellation: it runs in the session's scope, which
     * no screen can cancel, and closing the session must end it at once.
     */
    private suspend fun recover() {
        val reread = try {
            withTimeoutOrNull(rereadTimeoutMs) { resubscribeRoot() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        // Reconnect only when the re-read itself failed or ran out; the session's backoff owns the reconnect, so this never loops tightly.
        if (reread == null) dropConnection()
    }

    companion object {
        /** How long the re-read after an unconfirmed write may take, waiting for a connection being remade included. Under the 30 s request timeout. */
        const val REREAD_TIMEOUT_MS = 20_000L
    }
}
