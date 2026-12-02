package dev.ahpclient.ai

import dev.ahpclient.auth.Secret
import dev.ahpclient.data.KeyValueStore
import dev.ahpclient.data.UiSettings
import dev.ahpclient.http.HttpResponseData
import dev.ahpclient.http.HttpTransport
import dev.ahpclient.security.DirectHostVault
import dev.ahpclient.security.FakeBox
import dev.ahpclient.security.FakeStore
import dev.ahpclient.state.AiProviderKind
import dev.ahpclient.state.GoogleAiConfig
import dev.ahpclient.state.QuickReplies
import dev.ahpclient.state.QuickReplyContext
import dev.ahpclient.state.TurnOutcome
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The AI endpoint for quick replies gets the person's API key and the agent's text. Over `http://` that is only allowed to this phone
 * or a private network address (the same rule as `ws://` direct hosts, [dev.ahpclient.direct.HostAddress.isPrivate]); anything else
 * needs `https://`, and a refused endpoint is never sent a request.
 */
class QuickReplyEndpointGuardTest {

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

    private class RecordingTransport : HttpTransport {
        val requests = mutableListOf<Pair<String, Map<String, String>>>()
        override suspend fun get(url: String, headers: Map<String, String>): HttpResponseData {
            requests += url to headers
            return HttpResponseData(200, """{"data":[{"id":"m1"}]}""")
        }
        override suspend fun postForm(url: String, headers: Map<String, String>, fields: Map<String, String>): HttpResponseData =
            error("not used")
        override suspend fun postJson(url: String, headers: Map<String, String>, jsonBody: String): HttpResponseData {
            requests += url to headers
            return HttpResponseData(200, """{"choices":[{"message":{"content":"[{\"label\":\"Yes\",\"prompt\":\"Yes please\"}]"}}]}""")
        }
    }

    private val context = QuickReplyContext(turnKey = "t1", userText = "hi", agentText = "Shall I continue?", outcome = TurnOutcome.DONE)

    private suspend fun rig(
        kind: AiProviderKind,
        baseUrl: String,
        apiKey: String? = "sk-secret",
        scope: kotlinx.coroutines.CoroutineScope,
    ): Triple<CloudQuickReplyController, RecordingTransport, UiSettings> {
        val ui = UiSettings(MemoryStore())
        val vault = DirectHostVault(FakeBox(), FakeStore())
        if (apiKey != null) vault.put(CloudQuickReplyController.GOOGLE_AI_VAULT_KEY, Secret(apiKey))
        ui.setGoogleAiConfig(
            GoogleAiConfig(enabled = true, providerKind = kind, baseUrl = baseUrl, modelName = "m1", hasApiKey = apiKey != null),
        )
        val transport = RecordingTransport()
        return Triple(CloudQuickReplyController(scope, transport, ui, vault), transport, ui)
    }

    // --- the rule itself ---

    @Test
    fun `http to a public host is refused`() {
        assertNotNull(QuickReplies.endpointRefusal("http://example.com/v1"))
        assertNotNull(QuickReplies.endpointRefusal("http://api.openai.com/v1"))
        assertNotNull(QuickReplies.endpointRefusal("http://8.8.8.8:11434/v1"))
        assertNotNull(QuickReplies.endpointRefusal("HTTP://EXAMPLE.COM/v1"))
        assertNotNull(QuickReplies.endpointRefusal("http://[2001:db8::1]:11434/v1"))
    }

    @Test
    fun `http to this phone or a private address is allowed`() {
        assertNull(QuickReplies.endpointRefusal(AiProviderKind.OPENAI_COMPATIBLE.defaultBaseUrl))
        assertNull(QuickReplies.endpointRefusal("http://localhost:11434/v1"))
        assertNull(QuickReplies.endpointRefusal("http://127.0.0.1:1234/v1"))
        assertNull(QuickReplies.endpointRefusal("http://192.168.1.50:11434/v1"))
        assertNull(QuickReplies.endpointRefusal("http://10.0.2.2:11434"))
        assertNull(QuickReplies.endpointRefusal("http://172.20.0.5:8080/v1"))
        assertNull(QuickReplies.endpointRefusal("http://100.100.1.2:11434/v1"))
        assertNull(QuickReplies.endpointRefusal("http://[::1]:11434/v1"))
        assertNull(QuickReplies.endpointRefusal("http://[fd00::5]:11434/v1"))
    }

    @Test
    fun `https to any host is allowed`() {
        assertNull(QuickReplies.endpointRefusal("https://api.openai.com/v1"))
        assertNull(QuickReplies.endpointRefusal("https://example.com/v1"))
        assertNull(QuickReplies.endpointRefusal("https://192.168.1.50/v1"))
        AiProviderKind.entries.forEach { assertNull(QuickReplies.endpointRefusal(it.defaultBaseUrl), it.name) }
    }

    @Test
    fun `other schemes and unreadable addresses are refused`() {
        assertNotNull(QuickReplies.endpointRefusal("ftp://example.com/v1"))
        assertNotNull(QuickReplies.endpointRefusal("example.com/v1"))
        assertNotNull(QuickReplies.endpointRefusal("http://"))
        assertNotNull(QuickReplies.endpointRefusal("http://exa mple.com/v1"))
    }

    // --- no request ever reaches a refused endpoint ---

    @Test
    fun `suggest to an http public host sends nothing and surfaces the reason`() = runTest {
        val (controller, transport, _) = rig(AiProviderKind.OPENAI_COMPATIBLE, "http://example.com/v1", scope = backgroundScope)
        val result = controller.suggest(context)
        assertNotNull(result)
        assertTrue(transport.requests.isEmpty(), "no request may be sent: ${transport.requests}")
        val error = assertNotNull(result.error)
        assertTrue("https://" in error, error)
    }

    @Test
    fun `suggest to an http public host is refused for every provider kind`() = runTest {
        AiProviderKind.entries.forEach { kind ->
            val (controller, transport, _) = rig(kind, "http://example.com", scope = backgroundScope)
            val result = controller.suggest(context)
            assertNotNull(result?.error, kind.name)
            assertTrue(transport.requests.isEmpty(), "${kind.name} sent ${transport.requests}")
        }
    }

    @Test
    fun `suggest to localhost private and https endpoints sends the key`() = runTest {
        listOf("http://localhost:11434/v1", "http://192.168.1.50:11434/v1", "https://api.openai.com/v1", "").forEach { base ->
            val (controller, transport, _) = rig(AiProviderKind.OPENAI_COMPATIBLE, base, scope = backgroundScope)
            val result = controller.suggest(context)
            assertNull(result?.error, "$base: ${result?.error}")
            assertEquals(1, transport.requests.size, base)
            assertEquals("Bearer sk-secret", transport.requests.single().second["Authorization"], base)
        }
    }

    @Test
    fun `loading models from an http public host sends nothing`() = runTest {
        val (controller, transport, _) = rig(AiProviderKind.OPENAI_COMPATIBLE, "", scope = backgroundScope)
        val result = controller.fetchAvailableModels(AiProviderKind.OPENAI_COMPATIBLE, "http://example.com/v1", overrideApiKey = "sk-typed")
        assertTrue(result.isFailure)
        assertTrue("https://" in result.exceptionOrNull()?.message.orEmpty(), result.exceptionOrNull()?.message)
        assertTrue(transport.requests.isEmpty(), "no request may be sent: ${transport.requests}")
    }

    @Test
    fun `loading models from a private http endpoint still works`() = runTest {
        val (controller, transport, _) = rig(AiProviderKind.OPENAI_COMPATIBLE, "", scope = backgroundScope)
        val result = controller.fetchAvailableModels(AiProviderKind.OPENAI_COMPATIBLE, "http://192.168.1.50:11434", overrideApiKey = null)
        assertEquals(listOf("m1"), result.getOrNull())
        assertEquals("http://192.168.1.50:11434/v1/models", transport.requests.single().first)
    }

    @Test
    fun `saving an http public endpoint is refused and keeps the old settings`() = runTest {
        val (controller, _, ui) = rig(AiProviderKind.OPENAI_COMPATIBLE, "http://localhost:11434/v1", scope = backgroundScope)
        val saved = controller.saveGoogleAiConfig(
            enabled = true, modelName = "m2", systemPrompt = "", newApiKey = null,
            providerKind = AiProviderKind.OPENAI_COMPATIBLE, endpointUrl = "http://example.com/v1",
        )
        assertFalse(saved)
        assertEquals("http://localhost:11434/v1", ui.googleAiConfig.value.baseUrl)
        assertEquals("m1", ui.googleAiConfig.value.modelName)
    }

    @Test
    fun `saving the default local endpoint still works`() = runTest {
        val (controller, _, ui) = rig(AiProviderKind.OPENAI_COMPATIBLE, "https://api.openai.com/v1", scope = backgroundScope)
        val saved = controller.saveGoogleAiConfig(
            enabled = true, modelName = "llama3", systemPrompt = "", newApiKey = null,
            providerKind = AiProviderKind.OPENAI_COMPATIBLE, endpointUrl = "",
        )
        assertTrue(saved)
        assertEquals("http://localhost:11434/v1", ui.googleAiConfig.value.baseUrl)
    }
}
