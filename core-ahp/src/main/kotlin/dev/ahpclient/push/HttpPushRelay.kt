package dev.ahpclient.push

import dev.ahpclient.ahp.PushProtocol
import dev.ahpclient.http.HttpTransport
import dev.ahpclient.platform.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * The shipped relay's `POST /subscribe {platform, token, hostVapidPublicKey}` → `{endpoint}`, over any [HttpTransport]: what iOS uses (Android
 * keeps its OkHttp one, `OkHttpPushRelay`, which answers the same way). The endpoint must be at the relay's own origin, which is all
 * [dev.ahpclient.ahp.CapabilityPolicy.checkParams] admits, or it is refused here already.
 */
class HttpPushRelay(
    private val http: HttpTransport,
    private val origin: String = PushProtocol.RELAY_ORIGIN,
) : PushRelay {
    override suspend fun subscribe(platform: String, token: String, hostVapidPublicKey: String): String {
        val body = buildJsonObject {
            put("platform", platform)
            put("token", token)
            put("hostVapidPublicKey", hostVapidPublicKey)
        }.toString()
        val response = try {
            http.postJson("$origin/subscribe", emptyMap(), body)
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            throw PushRelayException("The push relay could not be reached.", e)
        }
        if (response.code !in 200..299) throw PushRelayException("The push relay refused the registration (${response.code}).")
        return endpointOf(response.body.take(MAX_REPLY), origin) ?: throw PushRelayException("The push relay answered without a usable address.")
    }

    companion object {
        private const val MAX_REPLY = 16_384

        /** The `endpoint` of a `/subscribe` reply, if it is a plain URL at [origin]; null for anything else. */
        fun endpointOf(reply: String, origin: String): String? {
            val endpoint = try {
                ((Json.parseToJsonElement(reply) as? JsonObject)?.get("endpoint") as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            } catch (_: Exception) {
                null
            } ?: return null
            if (!endpoint.startsWith("$origin/") || endpoint.length > 2048) return null
            if (endpoint.any { it.isWhitespace() || it.isISOControl() || it == '@' || it == '\\' }) return null
            return endpoint
        }
    }
}
