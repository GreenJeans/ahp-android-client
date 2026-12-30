package dev.ahpclient.http

data class HttpResponseData(val code: Int, val body: String)

/**
 * Platform-neutral HTTP transport used by [dev.ahpclient.auth.GitHubDeviceAuth], [dev.ahpclient.tunnel.DevTunnelsClient],
 * and [dev.ahpclient.ai.CloudQuickReplyController].
 * Throws [dev.ahpclient.platform.IOException] on network failure.
 *
 * Callable from any context, Android's main thread included: an implementation does all of its network I/O, reading the response body
 * included, on threads of its own. Callers (the fleet reads, for one) do not switch dispatchers and rely on this.
 */
interface HttpTransport {
    suspend fun get(url: String, headers: Map<String, String>): HttpResponseData
    suspend fun postForm(url: String, headers: Map<String, String>, fields: Map<String, String>): HttpResponseData
    suspend fun postJson(url: String, headers: Map<String, String>, jsonBody: String): HttpResponseData =
        throw UnsupportedOperationException("postJson not implemented")
}

expect fun defaultHttpTransport(): HttpTransport

/**
 * The transport for quick-reply AI requests: like [defaultHttpTransport] but it never follows a redirect, so the API key only ever goes
 * to the endpoint that [dev.ahpclient.state.QuickReplies.endpointRefusal] checked. A 3xx is returned as the response.
 */
expect fun quickReplyHttpTransport(): HttpTransport
