package dev.ahpclient.push

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class OkHttpPushRelayTest {
    private val server = MockWebServer()

    @BeforeTest
    fun setUp() = server.start()

    @AfterTest
    fun tearDown() = server.close()

    private fun relay(): Pair<OkHttpPushRelay, String> {
        val origin = server.url("/").toString().removeSuffix("/")
        return OkHttpPushRelay(OkHttpClient(), origin) to origin
    }

    @Test
    fun `posts platform, token and host key, and answers the endpoint`() = runTest {
        val (relay, origin) = relay()
        server.enqueue(MockResponse.Builder().body("""{"endpoint":"$origin/e/abc"}""").build())
        assertEquals("$origin/e/abc", relay.subscribe("android", "tok", "BKey"))
        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/subscribe", request.url.encodedPath)
        val body = Json.parseToJsonElement(request.body!!.utf8()).jsonObject
        assertEquals(mapOf("platform" to "android", "token" to "tok", "hostVapidPublicKey" to "BKey"), body.mapValues { it.value.jsonPrimitive.content })
    }

    @Test
    fun `a refusal, an endpoint elsewhere or no endpoint are relay failures`() = runTest {
        val (relay, origin) = relay()
        listOf(
            MockResponse.Builder().code(400).body("""{"error":"platform, token, hostVapidPublicKey required"}""").build(),
            MockResponse.Builder().body("""{"endpoint":"https://evil.example/e/abc"}""").build(),
            MockResponse.Builder().body("""{"endpoint":"$origin.evil/e"}""").build(),
            MockResponse.Builder().body("""{}""").build(),
            MockResponse.Builder().body("""not json""").build(),
        ).forEach { response ->
            server.enqueue(response)
            assertFailsWith<PushRelayException> { relay.subscribe("android", "tok", "BKey") }
        }
    }
}
