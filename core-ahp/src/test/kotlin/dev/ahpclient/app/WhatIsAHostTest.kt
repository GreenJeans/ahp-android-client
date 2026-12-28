package dev.ahpclient.app

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WhatIsAHostTest {
    @Test
    fun `it says what a host is, where it runs and what this app is to it`() {
        assertTrue(WhatIsAHost.WHAT.startsWith("A host is"))
        listOf("VS Code with Remote Tunnel Access turned on", "agent host (ahpd)", "your own computer", "Hostline is the phone client").forEach {
            assertTrue(WhatIsAHost.WHAT.contains(it), it)
        }
    }

    @Test
    fun `it says how to get one, in order, and sends nobody to a link`() {
        val steps = listOf("install VS Code on your computer", "turn on Remote Tunnel Access", "sign in here with the same GitHub account")
        val places = steps.map { WhatIsAHost.HOW.indexOf(it) }
        assertTrue(places.all { it >= 0 } && places == places.sorted(), places.toString())
        assertFalse((WhatIsAHost.WHAT + WhatIsAHost.HOW).contains("http"))
    }
}
