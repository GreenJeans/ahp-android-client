package dev.ahpclient.clienttools

import com.microsoft.agenthostprotocol.generated.SessionSummary
import dev.ahpclient.state.SessionCatalog
import dev.ahpclient.state.isArchived

/** One session the person may offer the phone's tools to: its address, what to call it, and the project it is in when there is one (so two with the same title can be told apart). */
data class PhoneSessionChoice(val uri: String, val title: String, val project: String? = null)

/** Which sessions of the host the settings list offers the phone's tools to. */
object PhoneSessionChoices {
    const val DEFAULT_LIMIT = 30
    const val UNTITLED = "Untitled session"

    /**
     * The sessions to list: those waiting on the person first, then the most recently changed, archived ones left out, at most [limit] of them. A session the person
     * already picked is always listed, wherever it falls, so a choice they made can always be taken back.
     */
    fun from(sessions: Collection<SessionSummary>, picked: Set<String>, limit: Int = DEFAULT_LIMIT): List<PhoneSessionChoice> {
        val sorted = SessionCatalog.sorted(sessions)
        val chosen = LinkedHashSet<String>()
        for (s in sorted) {
            if (chosen.size >= limit) break
            if (!s.status.isArchived) chosen += s.resource
        }
        for (s in sorted) if (s.resource in picked) chosen += s.resource
        return sorted.filter { it.resource in chosen }.map {
            PhoneSessionChoice(it.resource, it.title.ifBlank { UNTITLED }, it.project?.displayName?.takeIf { name -> name.isNotBlank() })
        }
    }
}
