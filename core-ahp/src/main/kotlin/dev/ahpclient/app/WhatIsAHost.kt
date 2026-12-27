package dev.ahpclient.app

/**
 * What a host is and how to get one, for someone who has none yet. Said on the sign-in screen and under an empty tunnel listing
 * ([EmptyDiscovery]), in the same words. It has no link, so nothing in it can stop working.
 */
object WhatIsAHost {
    const val TITLE = "New to this?"

    const val WHAT = "A host is a coding-agent host running on your own computer: VS Code with Remote Tunnel Access turned on, or an agent host (ahpd). " +
        "${AppName.NAME} is the phone client for it."

    const val HOW = "To get one, install VS Code on your computer and turn on Remote Tunnel Access, then sign in here with the same GitHub account."
}
