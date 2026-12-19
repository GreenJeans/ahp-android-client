package dev.ahpclient.app

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class EmptyDiscoveryTest {
    @Test
    fun `the conditions name the account, how the tunnel was made and that the host is running`() {
        val lines = EmptyDiscovery.conditions(login = null)
        assertEquals(3, lines.size)
        assertTrue(lines[0].contains("GitHub account that owns the tunnel"))
        assertTrue(lines[1].contains("Remote Tunnel Access") && lines[1].contains("agent host"))
        assertTrue(lines[2].contains("running"))
    }

    @Test
    fun `the signed in login is said when it is known, and nothing is made up when it is not`() {
        assertTrue(EmptyDiscovery.conditions("octocat")[0].endsWith("You're signed in as octocat."))
        assertFalse(EmptyDiscovery.conditions(null)[0].contains("signed in as"))
    }
}
