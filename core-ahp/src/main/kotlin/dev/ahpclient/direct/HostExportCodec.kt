package dev.ahpclient.direct

import dev.ahpclient.auth.Secret
import dev.ahpclient.platform.Instant
import dev.ahpclient.tunnel.DemoAhpHost
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

/** One host as the hosts file holds it: no id (ids belong to one install) and no permission. [token] is null for a host that takes none. */
data class ExportedHost(val name: String, val url: String, val token: Secret?)

/** What one entry of a hosts file came to. */
sealed interface HostExportEntry {
    /** [host] has a checked, normalised address and a clean name. */
    data class Valid(val host: ExportedHost) : HostExportEntry

    /** [label] names the entry without repeating its address, which may hold a token; [reason] is written for the person who wrote the file. */
    data class Invalid(val label: String, val reason: String) : HostExportEntry
}

sealed interface HostExportRead {
    /** Every entry of the file, in its order. */
    data class Entries(val entries: List<HostExportEntry>) : HostExportRead

    /** The file as a whole cannot be used. [reason] never quotes the file, because it may hold tokens. */
    data class Refused(val reason: String) : HostExportRead
}

/**
 * The hosts file a person keeps to restore the hosts they added: versioned JSON, written to be read and edited by hand. Unlike
 * [DirectHostCodec], which is this install's own saved list, it holds the connection tokens and no ids, and a bad entry is reported
 * instead of dropped. Fields it does not know are ignored, so nothing in a file can say what the app may do on a host.
 */
object HostExportCodec {
    const val FORMAT = "hostline-hosts"
    const val VERSION = 1
    const val FILE_NAME = "hostline-hosts.json"
    const val MIME_TYPE = "application/json"

    /** No hosts file comes near this; a platform stops reading a picked file past it, so a wrong pick cannot fill memory. */
    const val MAX_BYTES = 1_048_576

    private val pretty = Json { prettyPrint = true }

    /** Whether [host] belongs in a file: the built-in demo is part of the app, so it does not. */
    fun isExportable(host: DirectHost): Boolean = host.url != DemoAhpHost.URL

    fun encode(hosts: List<ExportedHost>, exportedAt: Instant): String {
        val root = buildJsonObject {
            put("format", FORMAT)
            put("version", VERSION)
            put("exportedAt", exportedAt.toString())
            put("hosts", JsonArray(hosts.map { host ->
                buildJsonObject {
                    put("name", host.name)
                    put("url", host.url)
                    host.token?.let { put("token", it.reveal()) }
                }
            }))
        }
        return pretty.encodeToString(JsonElement.serializer(), root) + "\n"
    }

    fun decode(text: String): HostExportRead {
        val root = try {
            // Some editors start a saved file with a byte order mark, which JSON does not allow.
            Json.parseToJsonElement(text.removePrefix("\uFEFF"))
        } catch (_: IllegalArgumentException) {
            return HostExportRead.Refused("This file is not valid JSON.")
        }
        if (root !is JsonObject || root.string("format") != FORMAT) return HostExportRead.Refused("This is not a Hostline hosts file.")
        val version = (root["version"] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
        if (version != VERSION) {
            return HostExportRead.Refused("This hosts file has a version this app cannot read. It reads version $VERSION.")
        }
        val hosts = root["hosts"] as? JsonArray ?: return HostExportRead.Refused("This hosts file has no list of hosts.")
        return HostExportRead.Entries(hosts.mapIndexed { index, element -> entry(index + 1, element) })
    }

    private fun entry(number: Int, element: JsonElement): HostExportEntry {
        val o = element as? JsonObject ?: return HostExportEntry.Invalid("Entry $number", "It is not a host.")
        val name = DirectHostCodec.cleanName(o.string("name").orEmpty())
        val label = if (name.isEmpty()) "Entry $number" else "“$name”"
        val url = o.string("url") ?: return HostExportEntry.Invalid(label, "It has no address (url).")
        val ok = when (val checked = HostAddress.check(url)) {
            is HostAddressCheck.Ok -> checked
            is HostAddressCheck.Refused -> return HostExportEntry.Invalid(label, checked.reason)
        }
        val token = o["token"]
        // An unquoted token is reported, not dropped: a host added without its token would only fail later, with no hint why.
        if (token != null && token !is JsonNull && o.string("token") == null) return HostExportEntry.Invalid(label, "Its token must be text in quotes.")
        val secret = o.string("token")?.trim()?.takeIf { it.isNotEmpty() }?.let(::Secret)
        return HostExportEntry.Valid(ExportedHost(name.ifEmpty { ok.host }, ok.url, secret))
    }

    private fun JsonObject.string(name: String): String? = (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
}
