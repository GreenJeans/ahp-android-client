package dev.ahpclient.state

/**
 * A switch that belongs to each host: what was chosen for a host, by host id, and for a host nothing was chosen for, [carriedOver].
 *
 * [carriedOver] is what the switch was when it was one switch for the whole app. It is only ever read: a person who had it on keeps it on
 * for every host until they turn a host off, and on a new install it is false, so every host starts off.
 */
data class HostChoices(val carriedOver: Boolean = false, val byHost: Map<String, Boolean> = emptyMap()) {
    fun isOn(hostId: String): Boolean = byHost[hostId] ?: carriedOver

    /** Whether any host, known here or not yet seen, has it on. */
    val any: Boolean get() = carriedOver || byHost.values.any { it }
}

/** Which sessions to tell the user about when they finish: every one of the hosts in [all], and the [sessions] picked one by one on any host. */
data class FinishedChoices(val all: HostChoices = HostChoices(), val sessions: Set<String> = emptySet()) {
    fun forHost(hostId: String): FinishedWatch = FinishedWatch(all.isOn(hostId), sessions)
}
