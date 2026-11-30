package dev.ahpclient.ahp

/**
 * The host-wide settings (`RootState.config`, on `ahp-root://`) this app reads, and the per-key allowlist of the ones it may write.
 * The one list that both the patch builder (`RootConfig.patch`) and [CapabilityPolicy] use, so a key the policy would refuse is never
 * offered, and nothing outside it can be sent. A key is added here only by its own decision: a boolean type is not a reason to write it.
 */
object RootConfigKeys {
    /** The host's automations master switch. Off stops every schedule and refuses manual runs; runs already going finish. */
    const val AUTOMATIONS_ENABLED = "automationsEnabled"

    /** Read-only display on the phone: never writable from here, whatever the host's schema says. */
    const val GLOBAL_AUTO_APPROVE_ENABLED = "globalAutoApproveEnabled"

    /** Read-only display on the phone: never writable from here, whatever the host's schema says. */
    const val TERMINAL_AUTO_APPROVE_ENABLED = "terminalAutoApproveEnabled"

    /** The JSON Schema type a writable boolean key must have; the only type [CapabilityPolicy] lets through in v1. */
    const val BOOLEAN = "boolean"

    /** What may be written, with the schema type it must have. v1 is exactly `["automationsEnabled"]`. */
    val WRITABLE: Map<String, String> = mapOf(AUTOMATIONS_ENABLED to BOOLEAN)
}
