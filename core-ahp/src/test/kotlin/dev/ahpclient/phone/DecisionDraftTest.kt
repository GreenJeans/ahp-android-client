package dev.ahpclient.phone

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class DecisionDraftTest {
    private val rows = listOf(GateRow("1", "Guard null user"), GateRow("2", "Rename helper"), GateRow("3", "Drop flag"))

    @Test
    fun `a new draft has nothing decided and offers nothing to submit`() {
        val draft = DecisionDraft.of(rows)

        assertEquals(3, draft.remaining)
        assertFalse(draft.isComplete)
        assertNull(draft.decisions())
        assertNull(draft.action("1"))
        assertTrue(draft.needsAnswer("1"))
    }

    @Test
    fun `it is complete only once every row has a choice`() {
        var draft = DecisionDraft.of(rows).choose("1", GateAction.APPLY).choose("2", GateAction.SKIP)

        assertEquals(1, draft.remaining)
        assertFalse(draft.isComplete)
        assertNull(draft.decisions())

        draft = draft.choose("3", GateAction.APPLY)
        assertEquals(0, draft.remaining)
        assertTrue(draft.isComplete)
    }

    @Test
    fun `an edit needs a note that says something, and until it has one the row is not answered`() {
        val draft = DecisionDraft.of(listOf(GateRow("1", "Guard null user"))).choose("1", GateAction.EDIT)

        assertTrue(draft.needsAnswer("1"))
        assertNull(draft.decisions())
        assertTrue(draft.withNote("1", "  \n\t ").needsAnswer("1"), "spaces and line breaks say nothing")
        assertNull(draft.withNote("1", "  ").decisions())

        val answered = draft.withNote("1", "use optional chaining")
        assertFalse(answered.needsAnswer("1"))
        assertEquals(listOf(RowDecision("1", GateAction.EDIT, "use optional chaining")), answered.decisions())
    }

    @Test
    fun `decisions come in the gate's row order whatever order they were chosen in, and only an edit carries a note`() {
        val draft = DecisionDraft.of(rows)
            .choose("3", GateAction.EDIT).withNote("3", "keep it")
            .choose("1", GateAction.APPLY).withNote("1", "a note on an apply is not sent")
            .choose("2", GateAction.SKIP)

        assertEquals(
            listOf(
                RowDecision("1", GateAction.APPLY, null),
                RowDecision("2", GateAction.SKIP, null),
                RowDecision("3", GateAction.EDIT, "keep it"),
            ),
            draft.decisions(),
        )
    }

    @Test
    fun `a note typed for a row is kept when the row is set to something else and back`() {
        val draft = DecisionDraft.of(listOf(GateRow("1", "x")))
            .choose("1", GateAction.EDIT).withNote("1", "change the name")
            .choose("1", GateAction.SKIP)

        assertEquals(listOf(RowDecision("1", GateAction.SKIP, null)), draft.decisions())
        assertEquals("change the name", draft.note("1"))
        assertEquals("change the name", draft.choose("1", GateAction.EDIT).decisions()!!.single().note)
    }

    @Test
    fun `the last choice for a row wins`() {
        val draft = DecisionDraft.of(listOf(GateRow("1", "x"))).choose("1", GateAction.APPLY).choose("1", GateAction.SKIP)

        assertEquals(GateAction.SKIP, draft.action("1"))
    }

    @Test
    fun `a row the gate does not have changes nothing`() {
        val draft = DecisionDraft.of(rows)

        assertSame(draft, draft.choose("9", GateAction.APPLY))
        assertSame(draft, draft.withNote("9", "x"))
    }

    @Test
    fun `a note is cut to what the store accepts, and never in the middle of a surrogate pair`() {
        val long = "a".repeat(DecisionDraft.MAX_NOTE + 50)
        assertEquals(DecisionDraft.MAX_NOTE, DecisionDraft.of(rows).withNote("1", long).note("1").length)
        assertEquals("a".repeat(DecisionDraft.MAX_NOTE), DecisionDraft.of(rows).withNote("1", "a".repeat(DecisionDraft.MAX_NOTE)).note("1"))

        val pairAtTheEdge = "a".repeat(DecisionDraft.MAX_NOTE - 1) + "\uD83D\uDE00"
        val cut = DecisionDraft.of(rows).withNote("1", pairAtTheEdge).note("1")
        assertEquals("a".repeat(DecisionDraft.MAX_NOTE - 1), cut)

        val pairInside = "a".repeat(DecisionDraft.MAX_NOTE - 2) + "\uD83D\uDE00"
        assertEquals(pairInside, DecisionDraft.of(rows).withNote("1", pairInside).note("1"))
    }

    @Test
    fun `a draft survives being saved and restored, and a saved list of another shape gives an empty one`() {
        val draft = DecisionDraft.of(rows).choose("1", GateAction.EDIT).withNote("1", "line one\nline two").choose("2", GateAction.SKIP)

        val restored = DecisionDraft.restore(rows, draft.toSaved())

        assertEquals(GateAction.EDIT, restored.action("1"))
        assertEquals("line one\nline two", restored.note("1"))
        assertEquals(GateAction.SKIP, restored.action("2"))
        assertNull(restored.action("3"))
        assertEquals(draft.remaining, restored.remaining)

        assertEquals(3, DecisionDraft.restore(rows, listOf("apply")).remaining)
        assertEquals(3, DecisionDraft.restore(rows, emptyList()).remaining)
    }

    @Test
    fun `a saved word that is no action leaves the row undecided, and a saved note is cut`() {
        val saved = listOf("approve", "", "skip", "", "edit", "z".repeat(DecisionDraft.MAX_NOTE + 5))

        val restored = DecisionDraft.restore(rows, saved)

        assertNull(restored.action("1"))
        assertEquals(GateAction.SKIP, restored.action("2"))
        assertEquals(DecisionDraft.MAX_NOTE, restored.note("3").length)
    }

    @Test
    fun `a gate of fifty rows is complete when all fifty are chosen`() {
        val many = (1..PhoneDecision.MAX_ROWS).map { GateRow("r$it", "row $it") }
        val draft = many.fold(DecisionDraft.of(many)) { d, r -> d.choose(r.id, GateAction.APPLY) }

        assertEquals(PhoneDecision.MAX_ROWS, draft.decisions()!!.size)
    }
}
