package dev.ahpclient.app

/**
 * What the host list says when the account's tunnel listing comes back empty ([HostList.Empty]). The app cannot tell why a tunnel is missing:
 * one signed in with a Microsoft account, one without VS Code's launcher label, one on an older protocol and one owned by another GitHub
 * account all look the same from here, as no tunnel at all. So it diagnoses nothing; it names the conditions a tunnel must meet to be listed,
 * and which account it looked in when that is known ([HostCatalog.signedInAs]).
 */
object EmptyDiscovery {
    const val HEADLINE = "No VS Code hosts found."

    const val LEAD = "A host is listed here only when all of these are true:"

    /** The conditions, one per line, in plain words. With [login] the first one says which account this app is signed in with. */
    fun conditions(login: String?): List<String> = listOf(
        "This app is signed in with the GitHub account that owns the tunnel." + (login?.let { " You're signed in as $it." } ?: ""),
        "The tunnel was made by VS Code's Remote Tunnel Access, or by an agent host.",
        "VS Code or the agent host is running on that machine, with the tunnel on.",
    )
}
