package dev.ahpclient.app

import dev.ahpclient.direct.DirectHostCodec
import dev.ahpclient.direct.HostExportEntry

/** What [AppController.importHosts] came to. */
sealed interface ImportSummary {
    /** The file was read. Some of its hosts may still have been left out, each counted here. */
    data class Done(
        val added: Int,
        /** Entries whose address is already saved, or came earlier in the same file. */
        val alreadyPresent: Int,
        val invalid: List<HostExportEntry.Invalid>,
        /** Usable entries there was no room for ([DirectHostCodec.MAX_HOSTS]). */
        val overLimit: Int,
        /** Usable entries this phone could not save. Nothing of them was kept. */
        val notSaved: Int,
    ) : ImportSummary

    /** The file as a whole was not used, and nothing changed. [reason] is written for the person who picked it. */
    data class Refused(val reason: String) : ImportSummary

    /** The words shown for it, one line for each thing that happened. */
    fun describe(): String = when (this) {
        is Refused -> reason
        is Done -> buildList {
            add(if (added == 0) "No hosts were added." else "Added ${hosts(added)}. The app may not act on ${if (added == 1) "it" else "them"} until you allow it, per host.")
            if (alreadyPresent > 0) add("Skipped ${hosts(alreadyPresent)} already present.")
            if (overLimit > 0) add("Left out ${hosts(overLimit)} over the limit of ${DirectHostCodec.MAX_HOSTS}.")
            if (notSaved > 0) add("Could not save ${hosts(notSaved)} on this device.")
            if (invalid.isNotEmpty()) {
                add("Skipped ${invalid.size} invalid:")
                invalid.take(MAX_REASONS).forEach { add("• ${it.label}: ${it.reason}") }
                if (invalid.size > MAX_REASONS) add("• and ${invalid.size - MAX_REASONS} more")
            }
        }.joinToString("\n")
    }

    private fun hosts(count: Int) = if (count == 1) "1 host" else "$count hosts"

    private companion object {
        const val MAX_REASONS = 20
    }
}
