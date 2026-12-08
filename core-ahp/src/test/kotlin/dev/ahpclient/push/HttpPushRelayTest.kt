package dev.ahpclient.push

import dev.ahpclient.http.HttpResponseData
import dev.ahpclient.http.HttpTransport
import dev.ahpclient.platform.IOException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class HttpPushRelayTest {
    private val origin = "https://relay.example"

    private class FakeHttp(var answer: () -> HttpResponseData) : HttpTransport {
        val posts = mutableListOf<Pair<String, String>>()
        override suspend fun get(url: String, headers: Map<String, String>) = error("no GET")
        override suspend fun postForm(url: String, headers: Map<String, String>, fields: Map<String, String>) = error("no form")
        override suspend fun postJson(url: String, headers: Map<String, String>, jsonBody: String): HttpResponseData {
            posts += url to jsonBody
            return answer()
        }
    }

    @Test
    fun `posts platform, token and host key to subscribe, and answers the endpoint`() = runTest {
        val http = FakeHttp { HttpResponseData(200, """{"endpoint":"$origin/e/abc"}""") }
        assertEquals("$origin/e/abc", HttpPushRelay(http, origin).subscribe("ios", "a1b2", "BKey"))
        val (url, body) = http.posts.single()
        assertEquals("$origin/subscribe", url)
        val json = Json.parseToJsonElement(body).jsonObject
        assertEquals(mapOf("platform" to "ios", "token" to "a1b2", "hostVapidPublicKey" to "BKey"), json.mapValues { it.value.jsonPrimitive.content })
    }

    @Test
    fun `a refusal, an endpoint elsewhere, no endpoint or no network are relay failures`() = runTest {
        listOf(
            HttpResponseData(400, """{"error":"platform, token, hostVapidPublicKey required"}"""),
            HttpResponseData(200, """{"endpoint":"https://evil.example/e/abc"}"""),
            HttpResponseData(200, """{"endpoint":"$origin.evil/e"}"""),
            HttpResponseData(200, """{"endpoint":"$origin/e/a b"}"""),
            HttpResponseData(200, """{"endpoint":"$origin/e/@x"}"""),
            HttpResponseData(200, """{"endpoint":7}"""),
            HttpResponseData(200, "{}"),
            HttpResponseData(200, "not json"),
        ).forEach { response ->
            assertFailsWith<PushRelayException>(response.body) { HttpPushRelay(FakeHttp { response }, origin).subscribe("ios", "t", "k") }
        }
        assertFailsWith<PushRelayException> { HttpPushRelay(FakeHttp { throw IOException("offline") }, origin).subscribe("ios", "t", "k") }
    }

    @Test
    fun `an endpoint far too long is refused`() {
        assertNull(HttpPushRelay.endpointOf("""{"endpoint":"$origin/${"e".repeat(3000)}"}""", origin))
    }
}
