package dev.ahpclient.phone

/*
 * What the person has chosen so far on the decision card, before they submit. It decides nothing that the store or PhoneDecider does not
 * check again; it only keeps the card honest: Submit is offered once every row has a choice and every edit has a note.
 */

/**
 * The choices for one gate's rows. Immutable: each change returns a new draft, so a screen can hold it as state and save it across a rotation
 * ([toSaved], [restore]). A note typed for a row is kept when the row is set to something else and back, but only an edit sends one.
 */
class DecisionDraft private constructor(
    val rows: List<GateRow>,
    private val actions: Map<String, GateAction>,
    private val notes: Map<String, String>,
) {
    fun action(rowId: String): GateAction? = actions[rowId]

    fun note(rowId: String): String = notes[rowId].orEmpty()

    /** True while the row has no choice, or is an edit with no note to say what to change. */
    fun needsAnswer(rowId: String): Boolean {
        val action = actions[rowId] ?: return true
        return action == GateAction.EDIT && note(rowId).isBlank()
    }

    /** How many rows still need a choice, or a note. */
    val remaining: Int get() = rows.count { needsAnswer(it.id) }

    val isComplete: Boolean get() = remaining == 0

    fun choose(rowId: String, action: GateAction): DecisionDraft =
        if (rows.none { it.id == rowId }) this else DecisionDraft(rows, actions + (rowId to action), notes)

    /** Sets the note for [rowId], cut to the longest the gate store accepts ([MAX_NOTE]). */
    fun withNote(rowId: String, text: String): DecisionDraft =
        if (rows.none { it.id == rowId }) this else DecisionDraft(rows, actions, notes + (rowId to cutNote(text)))

    /** One decision per row in the gate's row order, or null while [isComplete] is false. Only an edit carries its note. */
    fun decisions(): List<RowDecision>? {
        if (!isComplete) return null
        return rows.map { row ->
            val action = actions.getValue(row.id)
            RowDecision(row.id, action, if (action == GateAction.EDIT) note(row.id) else null)
        }
    }

    /** The draft as plain text, two entries per row (its action's wire name or empty, then its note), for a screen to keep across a rotation. */
    fun toSaved(): List<String> = rows.flatMap { listOf(actions[it.id]?.wire.orEmpty(), notes[it.id].orEmpty()) }

    companion object {
        /** The longest note the gate store accepts. */
        const val MAX_NOTE = PhoneDecision.MAX_TEXT

        fun of(rows: List<GateRow>): DecisionDraft = DecisionDraft(rows, emptyMap(), emptyMap())

        /** Reads what [toSaved] wrote for these rows. A saved list of another shape, or a word that is no action, gives an empty draft, or an empty row. */
        fun restore(rows: List<GateRow>, saved: List<String>): DecisionDraft {
            if (saved.size != rows.size * 2) return of(rows)
            val actions = HashMap<String, GateAction>()
            val notes = HashMap<String, String>()
            rows.forEachIndexed { i, row ->
                GateAction.entries.firstOrNull { it.wire == saved[i * 2] }?.let { actions[row.id] = it }
                saved[i * 2 + 1].takeIf { it.isNotEmpty() }?.let { notes[row.id] = cutNote(it) }
            }
            return DecisionDraft(rows, actions, notes)
        }

        /** [text] cut to [MAX_NOTE] characters, without leaving half of a surrogate pair at the end. */
        fun cutNote(text: String): String {
            if (text.length <= MAX_NOTE) return text
            val cut = text.substring(0, MAX_NOTE)
            return if (cut.last().isHighSurrogate()) cut.dropLast(1) else cut
        }
    }
}
