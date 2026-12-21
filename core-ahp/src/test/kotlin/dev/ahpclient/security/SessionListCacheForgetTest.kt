package dev.ahpclient.security

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.coroutines.test.runTest

/** One account signed out wipes the saved session list only if it was that account's host's. */
class SessionListCacheForgetTest {
    @Test
    fun `a list saved for another host stays, and one saved for a host named goes`() = runTest {
        val blobs = FakeStore()
        val cache = SessionListCache(FakeBox(), blobs)
        cache.save("bobs-host", emptyList())

        cache.clearIfFor(setOf("alices-host"))
        assertEquals(emptyList(), cache.load("bobs-host"))

        cache.clearIfFor(setOf("alices-host", "bobs-host"))
        assertNull(blobs.blob)
        assertNull(cache.load("bobs-host"))
    }

    @Test
    fun `a list that cannot be opened is removed, and nothing saved is left alone`() = runTest {
        val box = FakeBox()
        val blobs = FakeStore()
        val cache = SessionListCache(box, blobs)
        cache.clearIfFor(setOf("x"))
        assertEquals(0, blobs.deletes)
        cache.save("y", emptyList())
        box.keyExists = false
        cache.clearIfFor(setOf("x"))
        assertNull(blobs.blob)
    }
}
