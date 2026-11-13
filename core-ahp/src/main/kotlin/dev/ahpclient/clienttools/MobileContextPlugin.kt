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
    const val VERSION = "1.0.0"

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

    private val SKILL_TEXT = listOf(
        "---",
        "name: $SKILL",
        "description: The user is on their phone (Hostline) and may be away from their desk. Use it to word and size replies for a small screen, and to decide when to send a gate or a notice to the phone instead of waiting for a typed reply.",
        "---",
        "",
        "# The user is on a phone",
        "",
        "- Answer in short paragraphs. Do not use a table wider than 3 columns. Do not paste a diff over 40 lines: summarize the change and offer the file.",
        "- When `phone_presence` says `away`, route every Nexus gate through `phone_request_decision` (open it with `gate_open_phone`) instead of asking in the chat and waiting.",
        "- Never treat a phone notification as consent. A notification only says something is waiting; a decision counts only when the user signs it on the phone or types it.",
        "",
    ).joinToString("\n")
}
