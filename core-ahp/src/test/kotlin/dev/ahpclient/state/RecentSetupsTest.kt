package dev.ahpclient.state

import com.microsoft.agenthostprotocol.Ahp
import com.microsoft.agenthostprotocol.generated.SessionSummary
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Which agent and folder pairs the new-session page offers as recents: real ones from the session list, startable as they stand. */
class RecentSetupsTest {
    private fun summary(provider: String, modified: String, dirs: List<String>, project: String? = null, metaJson: String? = null) = Ahp.json.decodeFromString(
        SessionSummary.serializer(),
        """{"resource":"ahp-session:/$provider-$modified","provider":"$provider","title":"T","status":1,"createdAt":"2026-10-01T09:00:00.000Z","modifiedAt":"$modified",
            "workingDirectories":[${dirs.joinToString(",") { "\"$it\"" }}]${project?.let { ""","project":{"uri":"$it","displayName":"p"}""" }.orEmpty()}${metaJson?.let { ""","_meta":$it""" }.orEmpty()}}""",
    )

    private fun day(n: Int) = "2026-10-${n.toString().padStart(2, '0')}T10:00:00.000Z"

    private val repoA = "file:///c%3A/src/repos/repo-a"
    private val repoB = "file:///c%3A/src/repos/repo-b"
    private val both = setOf("copilotcli", "claude")

    @Test
    fun `the pair used last comes first, each pair once, with its latest time`() {
        val sessions = listOf(
            summary("claude", day(20), listOf(repoA)),
            summary("copilotcli", day(22), listOf(repoB)),
            summary("claude", day(23), listOf(repoA)),
        )

        assertEquals(listOf(RecentSetup("claude", repoA, day(23)), RecentSetup("copilotcli", repoB, day(22))), RecentSetups.from(sessions, both))
    }

    @Test
    fun `one folder used with two agents is two setups`() {
        val sessions = listOf(summary("claude", day(22), listOf(repoA)), summary("copilotcli", day(21), listOf(repoA)))

        assertEquals(listOf("claude", "copilotcli"), RecentSetups.from(sessions, both).map { it.provider })
    }

    @Test
    fun `trailing slashes and letter case do not make one setup two`() {
        val sessions = listOf(summary("claude", day(22), listOf(repoA)), summary("claude", day(21), listOf("file:///c%3A/src/repos/REPO-A/")))

        assertEquals(listOf(repoA), RecentSetups.from(sessions, both).map { it.folder })
    }

    @Test
    fun `an agent the host no longer offers is left out`() {
        val sessions = listOf(summary("gone", day(22), listOf(repoA)), summary("claude", day(21), listOf(repoB)))

        assertEquals(listOf(RecentSetup("claude", repoB, day(21))), RecentSetups.from(sessions, both))
    }

    @Test
    fun `no sessions, or none with a folder to start in, means no recents`() {
        val sessions = listOf(
            summary("claude", day(22), emptyList()),
            summary("claude", day(21), listOf("file:///tmp/probe")),
            summary("claude", day(20), listOf(repoA), metaJson = """{"workspaceless":true}"""),
        )

        assertEquals(emptyList(), RecentSetups.from(emptyList(), both))
        assertEquals(emptyList(), RecentSetups.from(sessions, both))
    }

    @Test
    fun `every setup's folder is one the folder picker offers`() {
        val sessions = listOf(
            summary("claude", day(23), listOf("$repoA.worktrees/fix"), project = repoA),
            summary("copilotcli", day(22), listOf("file:///tmp/x", "$repoB/")),
            summary("claude", day(21), listOf(repoB)),
        )
        val setups = RecentSetups.from(sessions, both)

        assertEquals(listOf(repoA, "$repoB/", repoB), setups.map { it.folder })
        assertTrue(RecentFolders.from(sessions).containsAll(setups.map { it.folder }))
    }

    @Test
    fun `a folder reported missing gives way to the session's next one`() {
        val sessions = listOf(summary("claude", day(22), listOf(repoA, repoB)), summary("copilotcli", day(21), listOf(repoA)))

        assertEquals(listOf(RecentSetup("claude", repoB, day(22))), RecentSetups.from(sessions, both, missing = setOf("$repoA/")))
    }

    @Test
    fun `several hosts are merged by time, the same pair on two hosts stays two`() {
        val h1 = listOf(RecentSetup("claude", repoA, day(23)), RecentSetup("claude", repoB, day(20)))
        val h2 = listOf(RecentSetup("claude", repoA, day(22)))

        val merged = RecentSetups.across(listOf("h1" to h1, "h2" to h2))

        assertEquals(listOf("h1", "h2", "h1"), merged.map { it.hostId })
        assertEquals(listOf(repoA, repoA, repoB), merged.map { it.setup.folder })
    }

    @Test
    fun `only the most recent few are kept, and an unreadable time sorts last`() {
        val setups = listOf(RecentSetup("claude", "$repoA/broken", "not a time")) + (1..6).map { RecentSetup("claude", "$repoA/$it", day(it)) }

        assertEquals((6 downTo 2).map { "$repoA/$it" }, RecentSetups.across(listOf(null to setups)).map { it.setup.folder })
        assertEquals("$repoA/broken", RecentSetups.across(listOf(null to setups), limit = 10).last().setup.folder)
    }
}
