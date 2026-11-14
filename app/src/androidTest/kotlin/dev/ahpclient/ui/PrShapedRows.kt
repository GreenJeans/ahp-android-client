package dev.ahpclient.ui

import dev.ahpclient.phone.GateRow
import dev.ahpclient.phone.PhoneDecision
import dev.ahpclient.phone.PhoneDecisionRequest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * HAND-MADE rows shaped like the ones the Nexus PR gates build on the server, for the decision card tests (nexus
 * docs/proposals/2026-11-14-phone-gates-for-server-built-rows.md, 6 and 9). They are not an export from ado-gap; the JVM side tests against that export.
 *
 * The shape follows `mcp-servers/ado-gap/src/tools/pr-gates.ts`: a Gate A row is `t<threadId>`, its summary the model's "class: change" and a newline and a
 * reply line, its detail `Thread <id> · <file>:<line> · <status>` and a newline and `<author>: ` and the first comment cut to 600 characters plus
 * `...[truncated]`, its source the author. A build row is `b<buildId>` with source `ci`. A Gate B gate is a `commit` row, one `t<threadId>` row per reply,
 * and a `requeue` row. The text is as awkward as a review comment gets: quotes, backslashes, newlines (also CRLF, which Azure DevOps sends), tabs, accents,
 * emoji (also with a zero width joiner), markup, and one row whose 600-character cut splits an emoji in half, as the server's `slice` can.
 *
 * Limits are the gate store's: a detail of at most 2000 characters, a source of at most 64, and Gate A's 20 rows. One row is made to sit exactly on both.
 */
internal object PrShapedRows {
    const val GATE_ID = "g-0123456789abcdef"
    val CHALLENGE = "ab".repeat(32)

    /** What the store accepts at most (store.ts MAX_TEXT, MAX_SOURCE). */
    const val DETAIL_LIMIT = 2000
    const val SOURCE_LIMIT = 64

    /** The pieces a review comment is made of, each one a thing a row has to survive. Non-ASCII is escaped so the file's encoding cannot change it. */
    private val AWKWARD = listOf(
        "He said \"ship it\" and 'then' left.",
        "Path C:\\temp\\new\\table.txt and the regex \\d+\\s*\\\\. (backslash t and n are text here, not controls)",
        "first line\nsecond line\n\nafter a blank line",
        "tab\tseparated\tcolumns",
        "caf\u00E9 cr\u00E8me br\u00FBl\u00E9e, ni\u00F1o, \u00FCber, fa\u00E7ade, \u00C5ngstr\u00F6m",
        "done \uD83D\uDE00 shipped \uD83D\uDE80 pair-programmed \uD83D\uDC69\u200D\uD83D\uDCBB",
        "a < b && c > d, <b>bold</b>, **md**, [x](https://evil.example), `code`",
        "CRLF line\r\nnext line, as Azure DevOps sends it",
        "50% done, {0}, #hash, @mention, 100/200, \u201Csmart quotes\u201D, \u2014 dash",
    )

    private val AUTHORS = listOf(
        "Zo\u00EB M\u00FCller",
        "Jos\u00E9 N\u00FA\u00F1ez-\u00C5ngstr\u00F6m",
        "Dana O'Brien",
        "Priya \"PK\" Kapoor",
        "\u7530\u4E2D \u592A\u90CE (Tanaka)",
        "build-bot \uD83E\uDD16",
        "A. Backslash\\Domain",
    )

    private val CLASSES = listOf("Fix", "Won't fix", "Question", "Nit", "Fix")

    private val CHANGES = listOf(
        "guard the null owner in \"UserService.Load\" before the lookup",
        "rename \"helper\" to \"normalize\" and keep the old name as an alias (C:\\src\\old\\helper.cs)",
        "no code change",
        "use the caf\u00E9 spelling in the error text, as the docs do \uD83D\uDE42",
        "wrap the call in try { ... } catch and log \"failed: {0}\"",
    )

    private val REPLIES = listOf(
        "Good catch, guarded in the next push.",
        "Thanks! I kept the \"old\" name as an alias.",
        "This is intended, see the docs: https://example.com/a?b=1&c=2",
        "Done \u2713 (\u00E9dge case handled)",
    )

    private val STATUSES = listOf("active", "pending", "fixed", "wontFix", "closed")

    /** The longest source the store accepts, with accents, and exactly [SOURCE_LIMIT] UTF-16 characters. */
    val LONGEST_SOURCE: String = "Source name of exactly sixty-four characters, \u00E9 included ".padEnd(SOURCE_LIMIT, '.')

    init {
        check(LONGEST_SOURCE.length == SOURCE_LIMIT)
    }

    private fun pieces(seed: Int, length: Int, keepLineBreaks: Boolean): String {
        val text = StringBuilder()
        var i = seed
        while (text.length < length + 40) {
            text.append(AWKWARD[i % AWKWARD.size]).append(' ')
            i++
        }
        val all = if (keepLineBreaks) text.toString() else text.toString().replace('\r', ' ').replace('\n', ' ')
        return safeCut(all, length)
    }

    /** [text] cut to exactly [length] UTF-16 characters, without ending on half an emoji or on white space, so the cut adds nothing awkward of its own. */
    private fun safeCut(text: String, length: Int): String {
        var out = text.take(length)
        if (out.last().isHighSurrogate()) out = out.dropLast(1) + "x"
        if (out.last().isWhitespace()) out = out.dropLast(1) + "x"
        return out
    }

    /** What the server's `clipText` makes of a comment: at most 600 characters, then `...[truncated]`. [splitPairs] keeps a cut that lands inside an emoji, as JavaScript's `slice` does. */
    private fun excerpt(comment: String, splitPairs: Boolean): String {
        if (comment.length <= 600) return comment
        var cut = comment.take(600)
        if (!splitPairs && cut.last().isHighSurrogate()) cut = cut.dropLast(1) + "x"
        return "$cut...[truncated]"
    }

    private fun threadDetail(threadId: Int, where: String, status: String, author: String, comment: String): String =
        "Thread $threadId \u00B7 $where \u00B7 $status\n$author: $comment"

    /**
     * A Gate A of [count] rows (the gate's most): mostly threads, two builds, one with a 600-character change, one whose comment cut splits an emoji (row 7), and
     * the last one with a detail of exactly [DETAIL_LIMIT] and a source of exactly [SOURCE_LIMIT].
     */
    fun gateA(count: Int = 20): List<GateRow> = (1..count).map { n ->
        val author = AUTHORS[n % AUTHORS.size]
        val reply = "Reply \u2192 ${if (n % 3 == 0) "wontFix" else "fixed"}: ${REPLIES[n % REPLIES.size]}"
        when {
            n == 5 || n == 13 -> GateRow(
                id = "b${2000 + n}",
                summary = "Build: rerun the flaky UI test job (build ${2000 + n}) \u2014 \"don't merge on red\"",
                detail = "Build ${2000 + n} \u00B7 Hostline CI \u00B7 failed",
                source = "ci",
            )
            else -> {
                val threadId = 4100 + n
                val change = if (n % 4 == 0) pieces(n, 600, keepLineBreaks = false) else CHANGES[n % CHANGES.size]
                val summary = "${CLASSES[n % CLASSES.size]}: $change\n$reply"
                val where = "/src/Services/${if (n % 2 == 0) "UserService.cs" else "Caf\u00E9 Menu.cs"}:${10 + n}"
                val status = STATUSES[n % STATUSES.size]
                val comment = pieces(n, 700, keepLineBreaks = true)
                when (n) {
                    7 -> {
                        // The 600th character is the first half of an emoji: the server's slice keeps it, so the detail holds a lone high surrogate.
                        val split = "x".repeat(599) + "\uD83D\uDE00 and the rest of the comment"
                        GateRow("t$threadId", summary, threadDetail(threadId, where, status, author, excerpt(split, splitPairs = true)), author)
                    }
                    20 -> {
                        val full = threadDetail(threadId, where, status, LONGEST_SOURCE, pieces(n, DETAIL_LIMIT, keepLineBreaks = true))
                        GateRow("t$threadId", summary, safeCut(full, DETAIL_LIMIT), LONGEST_SOURCE)
                    }
                    else -> GateRow("t$threadId", summary, threadDetail(threadId, where, status, author, excerpt(comment, splitPairs = false)), author)
                }
            }
        }
    }

    /** A Gate B: the commit, three replies and a requeue. The commit's detail starts with the fixed line the design adds, and holds what the server holds. */
    fun gateB(): List<GateRow> {
        val commit = GateRow(
            id = "commit",
            summary = "fix(ui): guard the null owner before the lookup",
            detail = listOf(
                "Approving this pushes this commit and posts any replies listed below. The diff itself is not shown here.",
                "Hostline \u00B7 branch users/tyler/fix-null-owner \u00B7 3 files, +41 -7 \u00B7 staged diff sha256 9f2c61d0aa13b7e4 \u00B7 parent 5b1e07c4",
                "src/Services/UserService.cs | 22 ++++++----",
                "src/Services/Caf\u00E9 Menu.cs | 9 +++++----",
                "tests/UserServiceTests.cs | 17 +++++++++++++++++",
                "Files left out: none",
                "Message body:",
                "Guard the null owner so \"Load\" never throws.\n\nCloses #4101; see C:\\notes\\owner.txt \uD83D\uDE00",
            ).joinToString("\n"),
            source = "git",
        )
        val replies = (1..3).map { n ->
            val author = AUTHORS[n]
            GateRow(
                id = "t${4100 + n}",
                summary = "Reply \u2192 fixed: ${REPLIES[n % REPLIES.size]}",
                detail = threadDetail(4100 + n, "/src/Services/UserService.cs:${10 + n}", "active", author, excerpt(pieces(n, 700, keepLineBreaks = true), splitPairs = false)),
                source = author,
            )
        }
        val requeue = GateRow("requeue", "Requeue build 2005 after the push", detail = "Build 2005 \u00B7 Hostline CI \u00B7 failed", source = "ci")
        return listOf(commit) + replies + requeue
    }

    fun request(rows: List<GateRow>, title: String = "PR 1234: ${rows.size} review threads", gateId: String = GATE_ID): PhoneDecisionRequest =
        PhoneDecisionRequest(gateId, title, rows, PhoneDecision.rowsHash(rows), CHALLENGE)

    /** The rows as the model relays them in `phone_request_decision`'s arguments. */
    fun relayed(rows: List<GateRow>, title: String = "PR 1234: ${rows.size} review threads"): JsonObject = buildJsonObject {
        put("gateId", GATE_ID)
        put("title", title)
        put(
            "rows",
            JsonArray(
                rows.map { r ->
                    buildJsonObject {
                        put("id", r.id)
                        put("summary", r.summary)
                        if (r.detail != null) put("detail", r.detail)
                        if (r.source != null) put("source", r.source)
                    }
                },
            ),
        )
        put("rowsHash", PhoneDecision.rowsHash(rows))
        put("challenge", CHALLENGE)
        put("expiresAt", PhoneDecision.timestamp(System.currentTimeMillis() + 300_000))
    }

    // What the card should show, worked out by plain rules here and not by the card's own function, so the two can disagree: a carriage return is dropped, a tab
    // becomes a space, a summary and a source are one line (a newline becomes a space), a detail keeps its newlines, and the ends are trimmed.
    // Nothing else in these rows is touched, so quotes, backslashes, accents and emoji must come through as they are.

    fun shownSummary(row: GateRow): String = row.summary.replace("\r", "").replace('\n', ' ').replace('\t', ' ').trim()

    fun shownDetail(row: GateRow): String = row.detail.orEmpty().replace("\r", "").replace('\t', ' ').trim()

    fun shownSource(row: GateRow): String = "Source: " + row.source.orEmpty().replace("\r", "").replace('\n', ' ').replace('\t', ' ').trim()
}
