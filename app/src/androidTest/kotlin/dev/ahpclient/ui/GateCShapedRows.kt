package dev.ahpclient.ui

import dev.ahpclient.phone.GateRow

/**
 * HAND-MADE rows shaped like the ones the Nexus Gate C (the /pr-watch merge-conflict gate) builds on the server, for the decision card tests (nexus
 * docs/proposals/2026-11-14-phone-gates-for-server-built-rows.md, 10.2). They are not an export from ado-gap; the JVM side (PhoneToolsTest) tests against that
 * export, `phone-gate-c-rows-v1.json`.
 *
 * One row per conflicted file, id `c<n>`, source `git`. The shape follows the export:
 * - a `mechanical` or `regenerate` file: summary `<kind>: <path>`, a newline and `The agent proposes: <proposal>`; detail `<path> · <n> conflict hunk(s) ·
 *   source branch +a -b, target branch +c -d since the merge base`, a newline and an excerpt of the conflict hunks.
 * - a `regenerate` file is usually a lock file, so its excerpt is long: cut at the 2,000-character row limit, it ends in the fixed marker line
 *   `... N more characters of conflict hunks not shown` on a line of its own.
 * - a `semantic` file's summary ends in the fixed line [SEMANTIC_LINE] and its detail has the header and `The agent's note: ...`, with no excerpt.
 *
 * The text is as awkward as a source file gets: quotes, backslashes, tabs, a carriage return, accents, CJK, emoji, markup. The paths and the agent's proposals are
 * awkward too (a long path, accents, CJK, quotes and an emoji in a proposal).
 *
 * Twenty rows with this many cut excerpts add up to far more than the 12,000 characters the server lets a model relay, so a real gate this big would be refused
 * and fall back to the typed table. The phone takes up to 50 rows, and the card has to cope with the worst a gate can hand it, so the tests use them.
 */
internal object GateCShapedRows {
    /** The fixed line a semantic row's summary ends in (nexus pr-gates.ts). */
    const val SEMANTIC_LINE = "Needs your own resolution: type it in chat. This row cannot be applied on the phone."

    /** The fixed line a cut excerpt ends in, on a line of its own. */
    val MARKER = Regex("""\.\.\. \d+ more characters of conflict hunks not shown""")

    /** The gate store's text limit, which is also where the server cuts an excerpt. */
    const val DETAIL_LIMIT = 2000

    const val TITLE = "PR 4242 \u00B7 merge conflicts \u00B7 20 files"

    private val MECHANICAL_PATHS = listOf(
        "list.txt",
        "src/Services/UserService.cs",
        "src/Services/Caf\u00E9 Menu.cs",
        "docs/\u65E5\u672C\u8A9E/README.md",
        "src/a/very/deep/folder/structure/that/keeps/going/and/going/until/it/has/to/wrap/at/the/largest/text/size/Component.tsx",
    )

    private val REGENERATE_PATHS = listOf("package-lock.json", "yarn.lock", "pnpm-lock.yaml", "Gemfile.lock", "go.sum")

    private val SEMANTIC_PATHS = listOf("src/logic.ts", "app/Services/Retry.kt", "src/Billing/Invoice Rules.cs", "docs/Pricing \u00E9tude.md", "lib/merge.js")

    private val MECHANICAL_PROPOSALS = listOf(
        "Keep both lines",
        "Take the source's version",
        "Take the target's version",
        "Keep both lines and add a \"TODO\" comment (see C:\\notes\\merge.txt) \uD83D\uDE00",
        "Keep the source's lines, then the target's, in that order, and drop the duplicate import that both sides added; the build break the target side had is " +
            "fixed by the source's rename of \"helper\" to \"normalize\", so keep that rename in every caller, and leave the \"caf\u00E9\" spelling in the error text " +
            "as the docs use it (\u65E5\u672C\u8A9E too) \u2014 then rebuild.",
    )

    private val REGENERATE_PROPOSALS = listOf(
        "Take the target's version and rerun npm install",
        "Take the target's version and regenerate it",
        "Regenerate it after the merge (caf\u00E9 registry, \"strict\" mode)",
    )

    private val NOTES = listOf(
        "none",
        "both sides rewrote \"retryLoop\"; merge by hand \uD83D\uDE00",
        "the target side deleted the function the source side changed (C:\\src\\old\\retry.kt)",
        "unclear which of the two caf\u00E9 rules wins",
        "both sides changed the rounding, and the tests cover only one of them",
    )

    private val SOURCE_SIDE = listOf(
        "He said \"ship it\" \\ then\ttabbed caf\u00E9 \u2713 \uD83D\uDE00 (source)",
        "path = C:\\src\\old\\helper.cs  // keep",
        "if (a < b && c > d) { return \"<b>bold</b>\"; }",
        "name = \"\u7530\u4E2D\" # a carriage return follows\r",
        "total = 100% of {0}, #hash, @mention, \u201Csmart quotes\u201D \u2014 dash",
    )

    private val TARGET_SIDE = listOf(
        "She said \"hold on\" \\ then\ttabbed na\u00EFve \u65E5\u672C\u8A9E \uD83D\uDE80 (target)",
        "path = C:\\src\\new\\helper.cs  // keep",
        "if (a > b || c < d) { return \"<i>italic</i>\"; }",
        "name = \"\u5C71\u7530\" # and a tab\there",
        "total = 50% of {1}, [x](https://evil.example), `code`, **md**",
    )

    private fun header(path: String, hunks: Int, sourceChanged: Pair<Int, Int>, targetChanged: Pair<Int, Int>): String =
        "$path \u00B7 $hunks conflict hunk${if (hunks == 1) "" else "s"} \u00B7 source branch +${sourceChanged.first} -${sourceChanged.second}, " +
            "target branch +${targetChanged.first} -${targetChanged.second} since the merge base"

    /** One conflict hunk of source code with the awkward lines, [size] lines a side. */
    private fun hunk(n: Int, size: Int): String = buildString {
        append("<<<<<<< HEAD\n")
        for (i in 0 until size) append(SOURCE_SIDE[(n + i) % SOURCE_SIDE.size]).append('\n')
        append("=======\n")
        for (i in 0 until size) append(TARGET_SIDE[(n + i) % TARGET_SIDE.size]).append('\n')
        append(">>>>>>> main")
    }

    /** A lock file's hunk: many long, plain lines. A lock file is generated, so nothing in it is awkward but its length. */
    private fun lockHunk(lines: Int): String = buildString {
        append("<<<<<<< HEAD\n")
        for (i in 0 until lines) append("source line $i ").append("x".repeat(30)).append('\n')
        append("=======\n")
        for (i in 0 until lines) append("target line $i ").append("y".repeat(30)).append('\n')
        append(">>>>>>> main")
    }

    /**
     * What the server makes of an excerpt: all of it when the whole detail fits [DETAIL_LIMIT], otherwise as much as fits with the marker line, a line of its own,
     * saying how many characters were left out. The cut can fall in the middle of a line, as the export's does.
     */
    private fun detailWithExcerpt(header: String, excerpt: String): String {
        val whole = "$header\n$excerpt"
        if (whole.length <= DETAIL_LIMIT) return whole
        var keep = DETAIL_LIMIT
        while (true) {
            val marker = "\n... ${whole.length - keep} more characters of conflict hunks not shown"
            if (keep + marker.length <= DETAIL_LIMIT) return whole.take(keep) + marker
            keep--
        }
    }

    /**
     * A gate of [count] files (the model relays at most 20): every fourth is a `regenerate` lock file (the last of them with an excerpt short enough to be shown
     * whole, the others cut at the limit), every fourth from the second is a `semantic` file, and the rest are `mechanical` files with awkward hunks.
     */
    fun rows(count: Int = 20): List<GateRow> = (1..count).map { n ->
        val id = "c$n"
        when {
            n % 4 == 0 -> {
                val path = REGENERATE_PATHS[(n / 4 - 1) % REGENERATE_PATHS.size]
                val proposal = REGENERATE_PROPOSALS[n % REGENERATE_PROPOSALS.size]
                val whole = n == 12
                val head = header(path, 1, (if (whole) 3 else 80) to 3, (if (whole) 3 else 80) to 3)
                GateRow(id, "regenerate: $path\nThe agent proposes: $proposal", detailWithExcerpt(head, lockHunk(if (whole) 3 else 40 + n)), "git")
            }
            n % 4 == 2 -> {
                val path = SEMANTIC_PATHS[(n / 4) % SEMANTIC_PATHS.size]
                val head = header(path, 1 + n % 3, 6 to 2, 4 to 4)
                GateRow(id, "semantic: $path\n$SEMANTIC_LINE", "$head\nThe agent's note: ${NOTES[(n / 4) % NOTES.size]}", "git")
            }
            else -> {
                val path = MECHANICAL_PATHS[n % MECHANICAL_PATHS.size]
                val proposal = MECHANICAL_PROPOSALS[n % MECHANICAL_PROPOSALS.size]
                val size = 1 + n % 4
                val head = header(path, 1, size to size, size to size)
                GateRow(id, "mechanical: $path\nThe agent proposes: $proposal", detailWithExcerpt(head, hunk(n, size)), "git")
            }
        }
    }
}
