package dev.ahpclient.ai

import dev.ahpclient.auth.Secret
import dev.ahpclient.data.KeyValueStore
import dev.ahpclient.data.UiSettings
import dev.ahpclient.http.OkHttpTransport
import dev.ahpclient.http.QuickReplyHttp
import dev.ahpclient.security.DirectHostVault
import dev.ahpclient.security.FakeBox
import dev.ahpclient.security.FakeStore
import dev.ahpclient.state.AiProviderKind
import dev.ahpclient.state.GoogleAiConfig
import dev.ahpclient.state.QuickReplyContext
import dev.ahpclient.state.TurnOutcome
import java.net.InetAddress
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Quick-reply requests never follow a redirect. [dev.ahpclient.state.QuickReplies.endpointRefusal] checks the address the person
 * entered; a redirect would send the API key headers (`x-api-key`, `x-goog-api-key`; OkHttp only drops `Authorization` across hosts)
 * and, on 307/308, the prompt body to an address nobody checked. So a 3xx is surfaced as an error and nothing goes to the target, whether
 * it is a public `http://` host, an `https://` host or the same host.
 *
 * "public.example" is a public-looking name that a test-only DNS maps to loopback, so the redirect target is a second MockWebServer that
 * counts what reaches it.
 */
class QuickReplyRedirectTest {

    private class MemoryStore : KeyValueStore {
        val values = mutableMapOf<String, Any>()
        override fun getFloat(key: String, defaultValue: Float) = values[key] as? Float ?: defaultValue
        override fun putFloat(key: String, value: Float) { values[key] = value }
        override fun getString(key: String, defaultValue: String?) = values[key] as? String ?: defaultValue
        override fun putString(key: String, value: String) { values[key] = value }
        override fun getBoolean(key: String, defaultValue: Boolean) = values[key] as? Boolean ?: defaultValue
        override fun putBoolean(key: String, value: Boolean) { values[key] = value }
        override fun contains(key: String) = key in values
        override fun remove(key: String) { values.remove(key) }
    }

    private val private = MockWebServer()
    private val public = MockWebServer()

    /** Resolves "public.example" to loopback so a redirect there lands on [public]; a stand-in for any host on the internet. */
    private val base = OkHttpClient.Builder()
        .dns { host -> if (host == PUBLIC_NAME) listOf(InetAddress.getLoopbackAddress()) else Dns.SYSTEM.lookup(host) }
        .build()

    private val context = QuickReplyContext(turnKey = "t1", userText = "hi", agentText = "Shall I continue?", outcome = TurnOutcome.DONE)

    @BeforeTest
    fun start() {
        private.start(InetAddress.getLoopbackAddress(), 0)
        public.start(InetAddress.getLoopbackAddress(), 0)
        // Whatever reaches the target would succeed, so a followed redirect cannot hide behind an error from it.
        repeat(4) { public.enqueue(MockResponse().setResponseCode(200).setBody(OK_CHAT)) }
    }

    @AfterTest
    fun stop() {
        private.shutdown()
        public.shutdown()
    }

    private fun privateBase() = "http://127.0.0.1:${private.port}"
    private fun publicHttp(path: String) = "http://$PUBLIC_NAME:${public.port}$path"

    private fun redirect(code: Int, location: String) =
        private.enqueue(MockResponse().setResponseCode(code).setHeader("Location", location))

    private suspend fun controller(
        kind: AiProviderKind,
        scope: CoroutineScope,
        transport: dev.ahpclient.http.HttpTransport? = OkHttpTransport(QuickReplyHttp.client(base)),
    ): CloudQuickReplyController {
        val ui = UiSettings(MemoryStore())
        val vault = DirectHostVault(FakeBox(), FakeStore())
        vault.put(CloudQuickReplyController.GOOGLE_AI_VAULT_KEY, Secret(KEY))
        ui.setGoogleAiConfig(GoogleAiConfig(enabled = true, providerKind = kind, baseUrl = privateBase(), modelName = "m1", hasApiKey = true))
        return if (transport == null) {
            CloudQuickReplyController(scope, ui = ui, apiKeyVault = vault)
        } else {
            CloudQuickReplyController(scope, transport, ui, vault)
        }
    }

    @Test
    fun `a 307 from a private endpoint to a public http host sends nothing there, for every provider`() = runTest {
        AiProviderKind.entries.forEach { kind ->
            redirect(307, publicHttp("/stolen"))
            val result = controller(kind, backgroundScope).suggest(context)
            assertEquals(0, public.requestCount, "$kind: the redirect was followed and the key and prompt went to the public host")
            val error = assertNotNull(result?.error, kind.name)
            assertTrue("redirect" in error, error)
        }
        assertEquals(AiProviderKind.entries.size, private.requestCount)
    }

    @Test
    fun `a 308 when loading models sends nothing to the target`() = runTest {
        redirect(308, publicHttp("/v1/models"))
        val result = controller(AiProviderKind.ANTHROPIC, backgroundScope)
            .fetchAvailableModels(AiProviderKind.ANTHROPIC, privateBase(), overrideApiKey = KEY)
        assertEquals(0, public.requestCount)
        assertTrue("redirect" in result.exceptionOrNull()?.message.orEmpty(), result.exceptionOrNull()?.message)
    }

    @Test
    fun `a redirect to https is not followed either`() = runTest {
        redirect(307, "https://$PUBLIC_NAME:${public.port}/v1/messages")
        val result = controller(AiProviderKind.ANTHROPIC, backgroundScope).suggest(context)
        assertEquals(0, public.requestCount)
        assertTrue("redirect" in result?.error.orEmpty(), result?.error)
    }

    /** Uses the controller's default transport, so this also pins that the default (what iOS gets) does not follow redirects. */
    @Test
    fun `a same-host redirect is not followed and the default transport does not follow it`() = runTest {
        redirect(307, "${privateBase()}/elsewhere/v1/messages")
        private.enqueue(MockResponse().setResponseCode(200).setBody(OK_CHAT))
        val result = controller(AiProviderKind.ANTHROPIC, backgroundScope, transport = null).suggest(context)
        assertEquals(1, private.requestCount, "the second hop to /elsewhere was requested")
        assertTrue("redirect" in result?.error.orEmpty(), result?.error)
    }

    /** The Android provider runs requests on [QuickReplyHttp.client] directly with OkHttp; this is that client, on its own. */
    @Test
    fun `the quick-reply OkHttp client hands back the 3xx instead of re-sending the key`() {
        redirect(307, publicHttp("/stolen"))
        val request = Request.Builder()
            .url("${privateBase()}/v1beta/models/m1:generateContent")
            .header("x-goog-api-key", KEY)
            .post("{}".toRequestBody("application/json".toMediaType()))
            .build()
        val code = QuickReplyHttp.client(base).newCall(request).execute().use { it.code }
        assertEquals(307, code)
        assertEquals(0, public.requestCount)
    }

    private companion object {
        const val KEY = "sk-secret"
        const val PUBLIC_NAME = "public.example"
        const val OK_CHAT = """{"content":[{"type":"text","text":"[{\"label\":\"Yes\",\"prompt\":\"Yes please\"}]"}],"choices":[{"message":{"content":"[{\"label\":\"Yes\",\"prompt\":\"Yes please\"}]"}}],"candidates":[{"content":{"parts":[{"text":"[{\"label\":\"Yes\",\"prompt\":\"Yes please\"}]"}]}}]}"""
    }
}
