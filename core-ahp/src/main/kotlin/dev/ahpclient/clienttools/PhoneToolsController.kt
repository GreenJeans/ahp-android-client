package dev.ahpclient.clienttools

import dev.ahpclient.phone.DeviceKeyException
import dev.ahpclient.phone.DeviceKeyStatus
import dev.ahpclient.phone.PairingInfo
import dev.ahpclient.phone.PhonePairing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/*
 * The phone's own pieces of the Nexus integration, in one object the screens take (nexus docs/proposals/2026-11-08-hostline-nexus-integration-spec.md, 6.2):
 * where the person says they are, the inbox the decision card reads, and the decision key they pair. A screen given none of this offers none of it.
 */
class PhoneToolsController(
    val presence: PhonePresence,
    val inbox: DecisionInbox,
    private val pairing: PhonePairing,
    /** Where the key store is asked: making a key can take seconds on a phone with a secure element. */
    private val keyWork: CoroutineDispatcher = Dispatchers.Default,
) {
    /** What the settings screen shows of the decision key. [error] says why the last attempt to make one failed. */
    data class PairingView(val status: DeviceKeyStatus, val info: PairingInfo?, val error: String? = null)

    private val _pairingView = MutableStateFlow<PairingView?>(null)

    /** Null until the key store has been read once ([refreshPairing]). */
    val pairingView: StateFlow<PairingView?> = _pairingView.asStateFlow()

    /** Reads the key's state again, for example when the settings are opened. */
    suspend fun refreshPairing() {
        _pairingView.value = withContext(keyWork) { read(error = null) }
    }

    /** Makes a new key, replacing any there was: the computer has to be told the new one (`tools/phone-pair.mjs`). A failure is left in [pairingView]. */
    suspend fun createKey() {
        _pairingView.value = withContext(keyWork) {
            val error = try {
                pairing.createKey()
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: DeviceKeyException) {
                e.message ?: COULD_NOT_MAKE
            } catch (_: IllegalStateException) {
                NEEDS_ANDROID_11
            } catch (_: Exception) {
                COULD_NOT_MAKE
            }
            read(error)
        }
    }

    /** @return true when the statement was saved (it takes effect either way). */
    suspend fun setPresence(state: Presence): Boolean = presence.set(state)

    private fun read(error: String?): PairingView {
        val status = pairing.status()
        return PairingView(status, if (status == DeviceKeyStatus.READY) pairing.pairingInfo() else null, error)
    }

    companion object {
        const val COULD_NOT_MAKE = "The phone could not make a decision key."
        const val NEEDS_ANDROID_11 = "Signing decisions needs Android 11 or later."
    }
}
