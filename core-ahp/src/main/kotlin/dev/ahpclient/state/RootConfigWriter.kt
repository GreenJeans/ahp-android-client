package dev.ahpclient.state

import com.microsoft.agenthostprotocol.generated.RootConfigState
import com.microsoft.agenthostprotocol.generated.StateAction
import dev.ahpclient.ahp.AhpException
import dev.ahpclient.ahp.CapabilityDeniedException
import dev.ahpclient.platform.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.JsonPrimitive

/**
 * Writes one host's root config (`ahp-root://`), one write at a time, without ever showing a value the host has not confirmed.
 *
 * Nothing is applied locally: the store changes only when the host's accepted echo arrives. On a rejection, no answer in time, or a
 * dropped connection, the root channel is subscribed again on the live connection and the store re-seeded from the host's fresh snapshot
 * (another client may have flipped it, so the cached value is never restored). If that re-read fails, the connection is dropped and the
 * session's normal backoff reconnects it. [pending] is true for the whole write and recovery, so a second tap or a late echo cannot race.
 */
class RootConfigWriter internal constructor(
    private val config: () -> RootConfigState?,
    private val dispatchRoot: suspend (StateAction) -> DispatchOutcome,
    private val resubscribeRoot: suspend () -> Unit,
    private val dropConnection: () -> Unit,
) {
    private val _pending = MutableStateFlow(false)

    /** True while a write, or the re-read after one, waits on the host. */
    val pending: StateFlow<Boolean> = _pending.asStateFlow()

    /** Sets the boolean [key] to [value], merged into what the host holds, after [RootConfig.patch] has checked it against fresh state. */
    suspend fun setBoolean(key: String, value: Boolean): RootWriteResult {
        if (!_pending.compareAndSet(expect = false, update = true)) return RootWriteResult.Busy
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
                return RootWriteResult.NotAllowed
            } catch (e: IOException) {
                return RootWriteResult.NotSent(e)
            } catch (e: AhpException.ConnectionClosed) {
                return RootWriteResult.NotSent(e)
            }
            if (outcome == DispatchOutcome.Accepted) return RootWriteResult.Done
            recover()
            return RootWriteResult.Unconfirmed(outcome)
        } finally {
            _pending.value = false
        }
    }

    private suspend fun recover() {
        try {
            resubscribeRoot()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Reconnect only when the re-read itself fails; the session's backoff owns the reconnect, so this never loops tightly.
            dropConnection()
        }
    }
}
