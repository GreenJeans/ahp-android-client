package dev.ahpclient.push

import dev.ahpclient.ahp.PushProtocol
import dev.ahpclient.http.awaitRead
import java.io.IOException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * The shipped relay's `POST /subscribe {platform, token, hostVapidPublicKey}` → `{endpoint}`. The endpoint must be at the relay's own origin
 * (what [dev.ahpclient.ahp.CapabilityPolicy.checkParams] admits) or it is refused here already. The relay has no update-token call (checked
 * 2026-12-03: only `/subscribe` answers), so a rotated push token is registered afresh at the host's next connection.
 */
class OkHttpPushRelay(
    private val http: OkHttpClient,
    private val origin: String = PushProtocol.RELAY_ORIGIN,
) : PushRelay {
    override suspend fun subscribe(platform: String, token: String, hostVapidPublicKey: String): String {
        val body = buildJsonObject {
            put("platform", platform)
            put("token", token)
            put("hostVapidPublicKey", hostVapidPublicKey)
        }.toString().toRequestBody(JSON)
        val request = okhttp3.Request.Builder().url("$origin/subscribe".toHttpUrl()).post(body).build()
        val text = try {
            http.newCall(request).awaitRead { response ->
                if (!response.isSuccessful) throw PushRelayException("The push relay refused the registration (${response.code}).")
                response.body.string().take(MAX_REPLY)
            }
        } catch (e: IOException) {
            throw PushRelayException("The push relay could not be reached.", e)
        }
        val endpoint = try {
            ((Json.parseToJsonElement(text) as? JsonObject)?.get("endpoint") as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        } catch (_: Exception) {
            null
        }
        if (endpoint == null || !endpoint.startsWith("$origin/") || endpoint.length > 2048 || endpoint.any { it.isWhitespace() || it.isISOControl() || it == '@' || it == '\\' }) {
            throw PushRelayException("The push relay answered without a usable address.")
        }
        return endpoint
    }

    private companion object {
        val JSON = "application/json".toMediaType()
        const val MAX_REPLY = 16_384
    }
}
