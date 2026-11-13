package dev.ahpclient.clienttools

import com.microsoft.agenthostprotocol.generated.AhpErrorCodes
import com.microsoft.agenthostprotocol.generated.JsonRpcErrorCodes
import dev.ahpclient.ahp.ClientResourceReply
import dev.ahpclient.ahp.ClientResources
import dev.ahpclient.platform.platformSynchronized
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The plugins this client is serving to the host right now, and the host's three read requests answered from them.
 *
 * A plugin is served from the moment a session's offer begins until its withdrawal has gone out ([hold], [Lease.release]), however many sessions
 * of the host offer it. With nothing held every request is left unanswered, so the host gets "method not found" as it would from a client that
 * serves nothing. With a plugin held only its own addresses answer; any other address is "not found", and nothing writes, copies, moves or
 * deletes: those methods are not served at all. What is read is the in-memory text of [VirtualPlugin.files], never a file of the phone.
 */
class ClientPlugins : ClientResources {
    private class Held(val plugin: VirtualPlugin, var count: Int)

    private val lock = Any()
    private val held = HashMap<String, Held>()

    /** Serves [plugins] until the lease is released. Holding a plugin that is already held counts one more holder; the same address with other content is refused. */
    fun hold(plugins: List<VirtualPlugin>): Lease {
        platformSynchronized(lock) {
            for (plugin in plugins) {
                val current = held[plugin.uri]
                require(current == null || current.plugin.nonce == plugin.nonce) { "${plugin.uri} is already served with other content" }
            }
            for (plugin in plugins) {
                val current = held[plugin.uri]
                if (current == null) held[plugin.uri] = Held(plugin, 1) else current.count++
            }
        }
        return Lease(plugins)
    }

    /** What stops the serving [hold] began. Releasing twice counts once. */
    inner class Lease internal constructor(private val plugins: List<VirtualPlugin>) {
        private var released = false

        fun release() {
            platformSynchronized(lock) {
                if (released) return
                released = true
                for (plugin in plugins) {
                    val current = held[plugin.uri] ?: continue
                    if (--current.count <= 0) held.remove(plugin.uri)
                }
            }
        }
    }

    /** The addresses served now. */
    fun served(): Set<String> = platformSynchronized(lock) { held.keys.toSet() }

    override fun answer(method: String, params: JsonObject): ClientResourceReply? {
        if (method != RESOLVE && method != LIST && method != READ) return null
        val plugins = platformSynchronized(lock) { held.values.map { it.plugin } }
        if (plugins.isEmpty()) return null
        val uri = (params["uri"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: return ClientResourceReply.Failure(JsonRpcErrorCodes.INVALID_PARAMS, "uri is missing")
        val (plugin, relative) = locate(plugins, uri)
            ?: return ClientResourceReply.Failure(AhpErrorCodes.NOT_FOUND, "Not a resource this client serves")
        val kind = plugin.kindOf(relative) ?: return ClientResourceReply.Failure(AhpErrorCodes.NOT_FOUND, "No such resource")
        return when (method) {
            RESOLVE -> resolve(plugin, relative, kind)
            LIST -> list(plugin, relative)
            else -> read(plugin, relative, kind)
        }
    }

    /** The plugin an address belongs to and the path inside it. Only an exact match of the plugin's own address and `/` below it count. */
    private fun locate(plugins: List<VirtualPlugin>, uri: String): Pair<VirtualPlugin, String>? {
        for (plugin in plugins) {
            if (uri == plugin.uri) return plugin to ""
            if (uri.startsWith(plugin.uri + "/")) return plugin to uri.removePrefix(plugin.uri + "/").removeSuffix("/")
        }
        return null
    }

    private fun resolve(plugin: VirtualPlugin, relative: String, kind: VirtualPlugin.Kind): ClientResourceReply {
        val address = if (relative.isEmpty()) plugin.uri else "${plugin.uri}/$relative"
        return ClientResourceReply.Result(
            buildJsonObject {
                put("uri", address)
                if (kind == VirtualPlugin.Kind.DIRECTORY) {
                    put("type", "directory")
                } else {
                    put("type", "file")
                    put("size", plugin.files.getValue(relative).encodeToByteArray().size)
                    put("contentType", contentTypeOf(relative))
                }
            },
        )
    }

    private fun list(plugin: VirtualPlugin, relative: String): ClientResourceReply {
        val entries = plugin.listing(relative) ?: return ClientResourceReply.Failure(AhpErrorCodes.NOT_FOUND, "Not a folder")
        return ClientResourceReply.Result(
            buildJsonObject {
                put("entries", JsonArray(entries.map { (name, folder) -> buildJsonObject { put("name", name); put("type", if (folder) "directory" else "file") } }))
            },
        )
    }

    private fun read(plugin: VirtualPlugin, relative: String, kind: VirtualPlugin.Kind): ClientResourceReply {
        if (kind != VirtualPlugin.Kind.FILE) return ClientResourceReply.Failure(AhpErrorCodes.NOT_FOUND, "Not a file")
        return ClientResourceReply.Result(
            buildJsonObject {
                put("data", plugin.files.getValue(relative))
                // The host may ask for base64; it accepts either, and the text is already text.
                put("encoding", UTF8)
                put("contentType", contentTypeOf(relative))
            },
        )
    }

    private fun contentTypeOf(path: String) = when {
        path.endsWith(".json") -> "application/json"
        path.endsWith(".md") -> "text/markdown"
        else -> "text/plain"
    }

    private companion object {
        const val RESOLVE = "resourceResolve"
        const val LIST = "resourceList"
        const val READ = "resourceRead"
        const val UTF8 = "utf-8"
    }
}
