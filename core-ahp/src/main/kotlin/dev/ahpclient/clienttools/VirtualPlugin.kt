package dev.ahpclient.clienttools

import dev.ahpclient.phone.PhoneDecision
import dev.ahpclient.platform.sha256
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * An Open Plugins package this client makes up and serves to the host itself (nexus docs/proposals/2026-11-08-hostline-nexus-integration-spec.md,
 * 6.2, the presence plugin). It is published in `session/activeClientSet` under a `virtual://` address, and the host copies it by asking this
 * client to resolve, list and read it ([ClientPlugins]). The files are text held in memory: nothing here reads the phone's storage, and
 * what the host can reach is exactly [files] and the folders between them.
 */
class VirtualPlugin(
    /** The id the host's customization actions use for this plugin. */
    val id: String,
    /** What the person sees in the session's customizations. */
    val name: String,
    /** `virtual://<authority>/<path>`: where the host reads the plugin from. */
    val uri: String,
    files: Map<String, String>,
) {
    /** Path inside the plugin (`a/b.md`, no leading slash) to its UTF-8 text. */
    val files: Map<String, String> = files.toMap()

    /** Changes whenever any file does, so a host that already holds this version does not read it again after a reconnect. */
    val nonce: String

    init {
        require(URI.matches(uri) && uri.split('/').none { it == "." || it == ".." }) { "a plugin address must be virtual://<authority>/<path>" }
        require(this.files.isNotEmpty()) { "a plugin needs at least one file" }
        require(this.files.keys.all(::isPath)) { "a plugin path is letters, digits, dots, dashes and underscores between slashes" }
        require(this.files.keys.none { path -> this.files.keys.any { it.startsWith("$path/") } }) { "a path cannot be both a file and a folder" }
        val canonical = this.files.entries.sortedBy { it.key }.joinToString("\u0000") { (path, text) -> "$path\u0000$text" }
        nonce = "sha256:" + PhoneDecision.hex(sha256(canonical.encodeToByteArray()))
    }

    /** What the entry at [relative] is, or null when the plugin has none there. The plugin's own folder is the empty path. */
    fun kindOf(relative: String): Kind? = when {
        relative in files -> Kind.FILE
        relative.isEmpty() || files.keys.any { it.startsWith("$relative/") } -> Kind.DIRECTORY
        else -> null
    }

    /** The names directly inside the folder at [relative], folders first, each with whether it is a folder; null when that is not a folder. */
    fun listing(relative: String): List<Pair<String, Boolean>>? {
        if (kindOf(relative) != Kind.DIRECTORY) return null
        val prefix = if (relative.isEmpty()) "" else "$relative/"
        val inside = files.keys.filter { it.startsWith(prefix) }.map { it.removePrefix(prefix) }
        val folders = inside.filter { '/' in it }.map { it.substringBefore('/') }.distinct().sorted().map { it to true }
        val direct = inside.filter { '/' !in it }.sorted().map { it to false }
        return folders + direct
    }

    /** The entry that publishes this plugin in `session/activeClientSet`, a `ClientPluginCustomization`. */
    fun customizationJson(): JsonObject = buildJsonObject {
        put("type", "plugin")
        put("id", id)
        put("uri", uri)
        put("name", name)
        put("nonce", nonce)
        put("enablement", JsonArray(listOf(buildJsonObject { put("kind", "global"); put("enabled", true) })))
    }

    enum class Kind { FILE, DIRECTORY }

    private companion object {
        val URI = Regex("^virtual://[a-z0-9][a-z0-9.-]*(/[A-Za-z0-9._-]+)+$")

        fun isPath(path: String): Boolean {
            val parts = path.split('/')
            return parts.all { it.isNotEmpty() && it != "." && it != ".." && it.all { c -> c.isLetterOrDigit() && c.code < 128 || c == '.' || c == '-' || c == '_' } }
        }
    }
}
