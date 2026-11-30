package dev.ahpclient.state

import com.microsoft.agenthostprotocol.generated.ActionType
import com.microsoft.agenthostprotocol.generated.ConfigPropertySchema
import com.microsoft.agenthostprotocol.generated.RootConfigChangedAction
import com.microsoft.agenthostprotocol.generated.RootConfigState
import com.microsoft.agenthostprotocol.generated.StateAction
import com.microsoft.agenthostprotocol.generated.StateActionRootConfigChanged
import dev.ahpclient.ahp.RootConfigKeys
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/**
 * The host's own settings, as the root channel (`ahp-root://`) carries them in `RootState.config`: a schema (with a per-property
 * `readOnly` flag) and the current values. Reading is open to every tier; writing goes only through [patch].
 */
object RootConfig {
    /** The schema entry for [key], or null when the host has no root config or does not offer that key. */
    fun property(config: RootConfigState?, key: String): ConfigPropertySchema? = config?.schema?.properties?.get(key)

    /** The value of a boolean [key]. A missing value (a fresh host before its first flip) or a non-boolean reads as off. */
    fun booleanValue(config: RootConfigState?, key: String): Boolean =
        (config?.values?.get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull ?: false

    /** Why [patch] built nothing. */
    enum class Refusal {
        /** The key is not on the per-key allowlist ([RootConfigKeys.WRITABLE]). */
        NOT_ALLOWLISTED,

        /** The host sent no root config at all. */
        NO_CONFIG,

        /** The host's schema does not offer the key. */
        NO_SUCH_KEY,

        /** The host's schema marks the key `readOnly`. The host enforces that only on relay writes, so it is refused here for every connection. */
        READ_ONLY,

        /** The value, or the schema's type for the key, is not the type the allowlist names for it. */
        WRONG_TYPE,
    }

    sealed interface Patch {
        data class Ready(val action: StateAction) : Patch

        data class Refused(val reason: Refusal) : Patch
    }

    /**
     * The only way this app builds a `root/configChanged`: one key, merged into what the host holds. There is no way to ask for
     * `replace` here, and the action is built with it left out, because a replace drops every key the host does not hold from a provider.
     *
     * [config] must be the freshest root config there is (read it from the store at the moment of writing, never from a copy held by a
     * screen). The host merges per top-level key only, so an object-typed value is rebuilt here from [config]'s current value with
     * [value]'s fields laid over it: a partial object never reaches the host and drops its siblings.
     *
     * [writable] is the allowlist; anything but [RootConfigKeys.WRITABLE] is for tests of the builder alone ([dev.ahpclient.ahp.CapabilityPolicy]
     * still refuses a key it does not list).
     */
    fun patch(
        config: RootConfigState?,
        key: String,
        value: JsonElement,
        writable: Map<String, String> = RootConfigKeys.WRITABLE,
    ): Patch {
        val type = writable[key] ?: return Patch.Refused(Refusal.NOT_ALLOWLISTED)
        if (config == null) return Patch.Refused(Refusal.NO_CONFIG)
        val property = config.schema.properties[key] ?: return Patch.Refused(Refusal.NO_SUCH_KEY)
        if (property.readOnly == true) return Patch.Refused(Refusal.READ_ONLY)
        if (property.type != type) return Patch.Refused(Refusal.WRONG_TYPE)
        val toSend: JsonElement = when (type) {
            RootConfigKeys.BOOLEAN -> (value as? JsonPrimitive)?.takeIf { !it.isString && it.booleanOrNull != null }
                ?: return Patch.Refused(Refusal.WRONG_TYPE)
            OBJECT -> {
                val fields = value as? JsonObject ?: return Patch.Refused(Refusal.WRONG_TYPE)
                val fresh = config.values[key] as? JsonObject ?: JsonObject(emptyMap())
                JsonObject(fresh + fields)
            }
            else -> return Patch.Refused(Refusal.WRONG_TYPE)
        }
        return Patch.Ready(merge(key, toSend))
    }

    /** Merge-only by construction: `replace` is never set, so it is left out on the wire. */
    private fun merge(key: String, value: JsonElement): StateAction =
        StateActionRootConfigChanged(RootConfigChangedAction(type = ActionType.ROOT_CONFIG_CHANGED, config = mapOf(key to value)))

    private const val OBJECT = "object"
}
