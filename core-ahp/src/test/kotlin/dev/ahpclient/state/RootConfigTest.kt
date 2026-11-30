package dev.ahpclient.state

import com.microsoft.agenthostprotocol.Ahp
import com.microsoft.agenthostprotocol.generated.RootConfigState
import com.microsoft.agenthostprotocol.generated.StateAction
import dev.ahpclient.ahp.CapabilityPolicy
import dev.ahpclient.ahp.RootConfigKeys
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/** A host's root `config` as JSON: [AUTOMATIONS] in the schema unless [withKey] is false, with [value] set when given, plus siblings. */
internal fun rootConfigJson(
    withKey: Boolean = true,
    value: Boolean? = null,
    readOnly: Boolean = false,
    extraProperties: String = """"globalAutoApproveEnabled":{"type":"boolean","title":"Global auto-approve"},"terminalAutoApproveEnabled":{"type":"boolean","title":"Terminal auto-approve"},"editTelemetryEnabled":{"type":"boolean","title":"Edit telemetry"}""",
    extraValues: String = """"globalAutoApproveEnabled":false,"editTelemetryEnabled":true""",
): String {
    val key = if (withKey) """"automationsEnabled":{"type":"boolean","title":"Automations","default":false${if (readOnly) ""","readOnly":true""" else ""}},""" else ""
    val values = listOfNotNull(value?.let { """"automationsEnabled":$it""" }, extraValues.takeIf { it.isNotEmpty() }).joinToString(",")
    return """{"schema":{"type":"object","properties":{$key$extraProperties}},"values":{$values}}"""
}

internal fun rootConfig(json: String): RootConfigState = Ahp.json.decodeFromString(RootConfigState.serializer(), json)

/** The merge-only `root/configChanged` builder: allowlist, readOnly, type, object rebuild, and never `replace`. */
class RootConfigTest {
    private val key = RootConfigKeys.AUTOMATIONS_ENABLED

    private fun encoded(action: StateAction): JsonObject = Ahp.json.encodeToJsonElement(StateAction.serializer(), action).jsonObject

    @Test
    fun `the allowlist is exactly automationsEnabled`() {
        assertEquals(mapOf("automationsEnabled" to "boolean"), RootConfigKeys.WRITABLE)
    }

    @Test
    fun `a write of automationsEnabled is one merged key and nothing else`() {
        val patch = RootConfig.patch(rootConfig(rootConfigJson()), key, JsonPrimitive(true))

        val action = encoded(assertIs<RootConfig.Patch.Ready>(patch).action)
        assertEquals(setOf("type", "config"), action.keys)
        assertEquals("root/configChanged", (action["type"] as JsonPrimitive).content)
        assertEquals(buildJsonObject { put("automationsEnabled", true) }, action["config"])
    }

    @Test
    fun `the builder cannot produce replace, for any input it accepts`() {
        // Structural: [RootConfig.patch] has no way to ask for `replace`, and every action it makes leaves it out on the wire. Even a
        // hand-built replace never leaves the device: see CapabilityPolicyTest and HostSessionRootConfigTest.
        val configs = listOf(rootConfigJson(), rootConfigJson(value = true), rootConfigJson(value = false), rootConfigJson(extraValues = ""))
        val values = listOf(JsonPrimitive(true), JsonPrimitive(false))
        var built = 0
        configs.forEach { json ->
            values.forEach { value ->
                val patch = RootConfig.patch(rootConfig(json), key, value)
                val action = encoded(assertIs<RootConfig.Patch.Ready>(patch).action)
                assertFalse("replace" in action.keys, "replace leaked into $action")
                built++
            }
        }
        // An object-typed key, rebuilt from fresh state, is merge-only too.
        val objectConfig = rootConfig("""{"schema":{"type":"object","properties":{"o":{"type":"object","title":"O"}}},"values":{"o":{"a":1}}}""")
        val objectPatch = RootConfig.patch(objectConfig, "o", buildJsonObject { put("b", 2) }, writable = mapOf("o" to "object"))
        assertFalse("replace" in encoded(assertIs<RootConfig.Patch.Ready>(objectPatch).action).keys)
        assertEquals(configs.size * values.size, built)
    }

    @Test
    fun `a key outside the allowlist is refused, even one the host offers as a plain boolean`() {
        val config = rootConfig(rootConfigJson())
        listOf(
            RootConfigKeys.GLOBAL_AUTO_APPROVE_ENABLED,
            RootConfigKeys.TERMINAL_AUTO_APPROVE_ENABLED,
            "editTelemetryEnabled",
            "disableRepoInfoTelemetry",
            "codexAgentEnabled",
            "automationsenabled",
            "",
        ).forEach { other ->
            assertEquals(RootConfig.Patch.Refused(RootConfig.Refusal.NOT_ALLOWLISTED), RootConfig.patch(config, other, JsonPrimitive(true)), other)
        }
    }

    @Test
    fun `a readOnly key is refused client-side`() {
        val config = rootConfig(rootConfigJson(value = false, readOnly = true))

        assertEquals(RootConfig.Patch.Refused(RootConfig.Refusal.READ_ONLY), RootConfig.patch(config, key, JsonPrimitive(true)))
        assertEquals(RootConfig.Patch.Refused(RootConfig.Refusal.READ_ONLY), RootConfig.patch(config, key, JsonPrimitive(false)))
    }

    @Test
    fun `no root config, or a schema without the key, builds nothing`() {
        assertEquals(RootConfig.Patch.Refused(RootConfig.Refusal.NO_CONFIG), RootConfig.patch(null, key, JsonPrimitive(true)))
        assertEquals(
            RootConfig.Patch.Refused(RootConfig.Refusal.NO_SUCH_KEY),
            // The value is there but the schema does not offer the key: the schema decides.
            RootConfig.patch(rootConfig(rootConfigJson(withKey = false, extraValues = """"automationsEnabled":true""")), key, JsonPrimitive(false)),
        )
    }

    @Test
    fun `a value or schema of the wrong type builds nothing`() {
        val config = rootConfig(rootConfigJson())
        listOf<JsonElement>(JsonPrimitive("true"), JsonPrimitive(1), JsonNull, buildJsonObject { put("on", true) }).forEach { value ->
            assertEquals(RootConfig.Patch.Refused(RootConfig.Refusal.WRONG_TYPE), RootConfig.patch(config, key, value), "$value")
        }
        val stringSchema = rootConfig("""{"schema":{"type":"object","properties":{"automationsEnabled":{"type":"string","title":"A"}}},"values":{}}""")
        assertEquals(RootConfig.Patch.Refused(RootConfig.Refusal.WRONG_TYPE), RootConfig.patch(stringSchema, key, JsonPrimitive(true)))
    }

    @Test
    fun `an object value is rebuilt from fresh state, so the shallow merge never drops its siblings`() {
        val config = rootConfig("""{"schema":{"type":"object","properties":{"o":{"type":"object","title":"O"}}},"values":{"o":{"a":1,"b":2},"other":true}}""")

        val patch = RootConfig.patch(config, "o", buildJsonObject { put("b", 3) }, writable = mapOf("o" to "object"))

        val sent = encoded(assertIs<RootConfig.Patch.Ready>(patch).action)["config"]!!.jsonObject
        assertEquals(setOf("o"), sent.keys, "only the one top-level key is sent")
        assertEquals(Json.parseToJsonElement("""{"a":1,"b":3}"""), sent["o"])
    }

    @Test
    fun `every action the builder makes passes the capability policy, and only on MANAGE`() {
        val action = assertIs<RootConfig.Patch.Ready>(RootConfig.patch(rootConfig(rootConfigJson()), key, JsonPrimitive(false))).action
        val json = encoded(action)
        CapabilityPolicy.MANAGE.check(CapabilityPolicy.DISPATCH_ACTION, "root/configChanged")
        CapabilityPolicy.MANAGE.checkContent("root/configChanged", json)
        assertTrue(runCatching { CapabilityPolicy.INTERACT.check(CapabilityPolicy.DISPATCH_ACTION, "root/configChanged") }.isFailure)
    }

    @Test
    fun `a missing or non-boolean value reads as off`() {
        assertFalse(RootConfig.booleanValue(rootConfig(rootConfigJson()), key))
        assertFalse(RootConfig.booleanValue(rootConfig(rootConfigJson(extraValues = """"automationsEnabled":"true"""")), key))
        assertFalse(RootConfig.booleanValue(null, key))
        assertTrue(RootConfig.booleanValue(rootConfig(rootConfigJson(value = true)), key))
    }
}
