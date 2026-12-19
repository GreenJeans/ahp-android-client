package dev.ahpclient.app

/**
 * The one line a chat shows in place of a control it leaves out because the connection is read-only: which gate holds it back and where that
 * gate opens. It is built from [InteractionConsent.withheldBy], the decision that made the connection READ, never from a guess, and it is
 * shown only while the live connection really cannot act ([shown]).
 */
object WriteGatePointer {
    /** The controls a READ connection leaves out of a chat. */
    enum class Control { SEND, APPROVE, ANSWER }

    /**
     * The gate to point at, or null when nothing is to be said: the connection can act ([canInteract]), or nothing in the consent withholds
     * acting (a connection still being remade under a permission just given, say), so there is no gate to name.
     */
    fun shown(gate: WriteGate?, canInteract: Boolean): WriteGate? = if (canInteract) null else gate

    /** The words for [control] held back by [gate]: what is off, then where to turn it on. */
    fun text(gate: WriteGate, control: Control): String {
        val what = when (control) {
            Control.SEND -> "Sending"
            Control.APPROVE -> "Approve and deny"
            Control.ANSWER -> "Answering"
        }
        val plural = control == Control.APPROVE
        return when (gate) {
            WriteGate.CONSENT_OFF -> "$what ${if (plural) "are" else "is"} off for this host. Turn on Act for me in Settings › Permissions."
            WriteGate.PRO_LOCKED -> "$what ${if (plural) "need" else "needs"} Pro. Unlock it in Settings."
            WriteGate.UNSUPPORTED -> "$what ${if (plural) "aren't" else "isn't"} available on this phone: it can't run the device check that acting needs."
        }
    }
}
