package dev.ahpclient.clienttools

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The presence plugin (nexus docs/proposals/2026-11-08-hostline-nexus-integration-spec.md, 6.2): while the phone is offering its tools to a
 * session, the session also lists one plugin holding one skill, `mobile-context`, which tells the agent it is talking to someone on a phone.
 * The host drops a client's plugins when the client leaves, so the advice goes with the phone.
 *
 * Whether a given agent loads a client's skill into the model's context, or only lists it, is open (spec Q3): nothing here is a rule the
 * app enforces, and the skill never grants anything. A notification is not consent; the skill says so, and the gate store would refuse
 * a decision without the phone's signature whatever the agent read.
 */
object MobileContextPlugin {
    const val URI = "virtual://hostline/mobile-context"
    const val ID = "hostline-mobile-context"
    const val NAME = "Hostline phone"
    const val SKILL = "mobile-context"
    const val VERSION = "1.1.0"

    val plugin: VirtualPlugin by lazy {
        VirtualPlugin(
            id = ID,
            name = NAME,
            uri = URI,
            files = mapOf(
                ".plugin/plugin.json" to manifest(),
                "skills/$SKILL/SKILL.md" to SKILL_TEXT,
            ),
        )
    }

    private fun manifest(): String = buildJsonObject {
        put("name", "hostline-phone")
        put("version", VERSION)
        put("description", "Tells the agent that its user is on a phone, and when to send a decision or a notice there.")
    }.toString()

    /**
     * The description is what an agent matches a skill on, so it says when the skill applies (every reply, at any presence) and not only when to
     * route a gate. It is one plain YAML scalar: no colon followed by a space, no quotes.
     */
    const val DESCRIPTION =
        "Use on every reply in this session at any presence, because the user is reading through Hostline on a phone. " +
            "Always keep replies short and small-screen friendly. Only when phone_presence says away, also route Nexus gates to the phone."

    private val SKILL_TEXT = listOf(
        "---",
        "name: $SKILL",
        "description: $DESCRIPTION",
        "---",
        "",
        "# The user is reading on a phone",
        "",
        "This applies to every reply in this session, at any presence (`at_desk`, `away` or `do_not_disturb`).",
        "",
        "- Always: answer in short paragraphs. Do not use a table wider than 3 columns. Do not paste a diff over 40 lines: summarize the change and offer the file.",
        "- Before you decide where a Nexus gate goes, call `phone_presence` fresh. Never reuse an earlier result: the user changes it at any time, so a reading from earlier in the conversation may be wrong now.",
        "- When that fresh reading says `away`, route the gate through `phone_request_decision` (open it with `gate_open_phone`) instead of asking in the chat and waiting. At any other presence, leave the gate to its usual flow.",
        "- Never treat a phone notification as consent. A notification only says something is waiting; a decision counts only when the user signs it on the phone or types it.",
        "",
    ).joinToString("\n")
}
