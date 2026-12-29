package dev.ahpclient.state

import com.microsoft.agenthostprotocol.generated.SessionSummary

/** An agent and a folder a host's session last used together. [usedAt] is that session's own time, as the host wrote it. */
data class RecentSetup(val provider: String, val folder: String, val usedAt: String)

/** A [setup] and the connected host it was used on; [hostId] is null when the page has only the focused host. */
data class HostRecentSetup(val hostId: String?, val setup: RecentSetup)

/**
 * The agent and folder pairs the new-session page offers as recents. They are read only from the session list the app already holds:
 * nothing is asked of a host for them and nothing is saved. The list does not say which settings (isolation, mode and so on) a session
 * was started with, so a recent setup never claims any.
 *
 * Every pair can be started as it stands: the folder is one [RecentFolders] offers, and the agent is one the host still offers.
 */
object RecentSetups {
    /** How many the page shows. The folder and agent pickers above them have the rest. */
    const val SHOWN = 5

    /** One host's pairs, most recently used first, each once. A session in several folders counts for its first offered one. */
    fun from(sessions: List<SessionSummary>, providers: Set<String>, missing: Set<String> = emptySet()): List<RecentSetup> =
        RecentFolders.bySession(sessions, missing)
            .filter { (session, _) -> session.provider in providers }
            .mapNotNull { (session, folders) -> folders.firstOrNull()?.let { RecentSetup(session.provider, it, session.modifiedAt) } }
            .distinctBy { it.provider to RecentFolders.key(it.folder) }

    /** The most recent pairs of all [hosts] together, at most [limit]. Pairs with the same time keep the order of the hosts. */
    fun across(hosts: List<Pair<String?, List<RecentSetup>>>, limit: Int = SHOWN): List<HostRecentSetup> =
        hosts.flatMap { (hostId, setups) -> setups.map { HostRecentSetup(hostId, it) } }
            .sortedByDescending { RecentFolders.readTime(it.setup.usedAt) }
            .take(limit)
}
