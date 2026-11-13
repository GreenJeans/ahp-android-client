package dev.ahpclient.ahp

import kotlinx.serialization.json.JsonObject

/**
 * What this client answers when the host asks it for a resource (`resourceResolve`, `resourceList`, `resourceRead`).
 *
 * The host does this to read a plugin the client published under a `virtual://` address: it copies the plugin by walking it with these
 * three requests (nexus docs/proposals/2026-11-08-hostline-nexus-integration-spec.md, 6.2, the presence plugin). A client serves only
 * what it published and only while it is published; every other request is refused as "method not found", as when there is no server at all.
 */
fun interface ClientResources {
    /**
     * The answer to [method], or null when this client does not serve it, so the host is told "method not found". Called on the
     * connection's reader, so it must not wait for anything.
     */
    fun answer(method: String, params: JsonObject): ClientResourceReply?
}

/** One answer to a request of the host. */
sealed interface ClientResourceReply {
    class Result(val value: JsonObject) : ClientResourceReply

    class Failure(val code: Int, val message: String) : ClientResourceReply
}
