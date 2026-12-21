package dev.ahpclient.security

import dev.ahpclient.auth.GitHubToken
import dev.ahpclient.auth.Secret
import dev.ahpclient.tunnel.TunnelInfo
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class GitHubAccountStoreTest {
    private val records = AccountRecords(
        primaryLogin = "alice",
        extra = listOf(
            StoredAccount("bob", GitHubToken(Secret("ghu_bob"), Secret("ghr_bob"), Instant.parse("2026-10-22T20:00:00Z"))),
            StoredAccount("carol", null),
        ),
        hosts = listOf(
            SavedTunnelHost("bob", TunnelInfo("t3", "usw2", "work-box", 6, 0, listOf(31546))),
            SavedTunnelHost(null, TunnelInfo("t1", "euw", "desk", 5, 0, emptyList())),
        ),
    )

    @Test
    fun `records round-trip sealed under their own purpose`() = runTest {
        val box = FakeBox()
        val store = SealedGitHubAccountStore(box, FakeStore())
        store.save(records)
        assertEquals(records, store.load())
        assertContentEquals(SealedGitHubAccountStore.AAD, box.lastAad)
        assertTrue(!SealedGitHubAccountStore.AAD.contentEquals(TokenVault.AAD))
    }

    @Test
    fun `nothing saved reads as empty`() = runTest {
        assertEquals(AccountRecords.EMPTY, SealedGitHubAccountStore(FakeBox(), FakeStore()).load())
    }

    @Test
    fun `records that cannot be opened are wiped with their key and read as empty`() = runTest {
        val box = FakeBox()
        val blobs = FakeStore()
        val store = SealedGitHubAccountStore(box, blobs)
        store.save(records)
        box.keyExists = false
        assertEquals(AccountRecords.EMPTY, store.load())
        assertNull(blobs.blob)
        assertEquals(1, box.destroyed)
    }

    @Test
    fun `a token blob is never read as account records`() = runTest {
        val box = FakeBox()
        val blobs = FakeStore()
        TokenVault(box, blobs).save(GitHubToken(Secret("ghu_x"), null, null))
        assertEquals(AccountRecords.EMPTY, SealedGitHubAccountStore(box, blobs).load())
    }

    @Test
    fun `clear removes the blob and the key`() = runTest {
        val box = FakeBox()
        val blobs = FakeStore()
        val store = SealedGitHubAccountStore(box, blobs)
        store.save(records)
        store.clear()
        assertNull(blobs.blob)
        assertEquals(AccountRecords.EMPTY, store.load())
    }

    @Test
    fun `an unknown format version is refused, and duplicate logins and hosts are dropped`() {
        assertFailsWith<TokenCodecException> { AccountRecordsCodec.decode("""{"v":2}""".encodeToByteArray()) }
        assertFailsWith<TokenCodecException> { AccountRecordsCodec.decode("not json".encodeToByteArray()) }
        val decoded = AccountRecordsCodec.decode(
            """{"v":1,"accounts":[{"login":"bob","access":"a"},{"login":"Bob","access":"b"}],
               "hosts":[{"owner":"bob","tunnelId":"t","clusterId":"c"},{"owner":"x","tunnelId":"t","clusterId":"c"}]}""".encodeToByteArray(),
        )
        assertEquals(listOf("a"), decoded.extra.map { it.token?.access?.reveal() })
        assertEquals(listOf("bob"), decoded.hosts.map { it.owner })
        assertEquals("t", decoded.hosts.single().tunnel.name)
        assertNull(decoded.primaryLogin)
    }
}
