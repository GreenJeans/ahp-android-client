package dev.ahpclient.http

import okhttp3.OkHttpClient

/**
 * The HTTP client for quick-reply AI requests. It follows no redirects at all: [dev.ahpclient.state.QuickReplies.endpointRefusal] checks
 * the address the person entered, and a redirect would re-send the request to an address nobody checked. OkHttp drops only
 * `Authorization` across hosts, so `x-api-key` / `x-goog-api-key` and, on 307/308, the prompt body would go with it, in the clear if
 * the target is `http://`. A 3xx comes back to the caller as the response, which reports it as an error.
 *
 * Other traffic (GitHub sign-in, Dev Tunnels) keeps the shared client and its redirect rules.
 */
object QuickReplyHttp {
    fun client(base: OkHttpClient = OkHttpClient()): OkHttpClient =
        base.newBuilder().followRedirects(false).followSslRedirects(false).build()
}

actual fun quickReplyHttpTransport(): HttpTransport = OkHttpTransport(QuickReplyHttp.client())
