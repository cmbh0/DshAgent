package com.simplechat.app.net

import com.simplechat.app.data.ModelProfile
import com.simplechat.app.data.ProfileHeaders
import com.simplechat.app.data.StoredSettings
import com.simplechat.app.net.anthropic.AnthropicApi
import com.simplechat.app.net.anthropic.AnthropicVersion
import com.simplechat.app.net.responses.ResponsesApi
import com.simplechat.app.ui.chat.MessageRole
import com.simplechat.app.ui.chat.UiMessage
import com.simplechat.app.ui.chat.buildAnthropicRequest
import com.simplechat.app.ui.settings.apiRequestPreview
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderHeadersTest {
    private val base = "https://relay.example/v1"
    private val key = "synthetic-key"
    private val extra = linkedMapOf("X-Title" to "Demo", "X-Relay" to "synthetic-secret", "user-agent" to "Demo/2")
    private val model = ModelInfo("example")
    private val messages = listOf(OutMessageDto("user", MessageContent.text("Hello")))
    private val json = ChatApi.defaultJson()

    private fun settings(style: ApiStyle): StoredSettings {
        val headers = requireNotNull(ProfileHeaders.seal(extra, "https://relay.example/") { "fake-cipher" })
        val profile = ModelProfile("a", "A", "CUSTOM", base, key, headers = headers)
        return StoredSettings(
            providerId = profile.providerId, baseUrl = base, apiKey = key, modelId = model.id,
            profiles = listOf(profile), activeProfileId = profile.id, apiStyleId = style.name,
            maxOutputTokens = 8192, reasoningLevelId = "HIGH", fast = true,
            userPersona = "must-not-include-persona",
        )
    }

    private fun api(client: OkHttpClient) = ChatApi(
        client, SseClient(client, json), AnthropicApi(client, json), ResponsesApi(client, json), json,
    )

    @Test
    fun namesAndValuesAreValidatedWithoutPrintingTheirContents() {
        fun check(name: String, value: String) = ProviderHeaders.validate(listOf(name to value))?.problem
        assertNull(check("X-Trace_1", "route:abc=1"))
        listOf("", "X Foo", "X:Foo", "Bad\r\nName", "中文", "n".repeat(129)).forEach {
            assertEquals(ProviderHeaders.Problem.NAME, check(it, "ok"))
        }
        listOf("", " ", "evil\r\nInjected: value", "bad\u0000", "bad\t", "字", "v".repeat(4097)).forEach {
            assertEquals(ProviderHeaders.Problem.VALUE, check("X-ID", it))
        }
        assertEquals(
            ProviderHeaders.Problem.DUPLICATE,
            ProviderHeaders.validate(listOf("X-ID" to "1", "x-id" to "2"))?.problem,
        )
        assertEquals(
            ProviderHeaders.Problem.SIZE, ProviderHeaders.validate((0..32).map { "X-$it" to "v" })?.problem,
        )
        val error = assertThrows(IllegalArgumentException::class.java) {
            providerRequest(base, key, mapOf("X-id" to "private\nvalue"), ApiStyle.OPENAI)
        }
        assertFalse(error.message.orEmpty().contains("private"))
    }

    @Test
    fun authAndTransportFieldsRemainProtectedInEveryProtocol() {
        listOf(
            "aUtHoRiZaTiOn", "X-API-KEY", "ANTHROPIC-VERSION", "Host", "accept", "CONTENT-Type",
            "Connection", "Transfer-Encoding", "Content-Length", "Proxy-Authorization", "Cookie",
        ).forEach { name ->
            ApiStyle.entries.forEach { style ->
                assertThrows(IllegalArgumentException::class.java) {
                    providerRequest(base, key, mapOf(name to "replacement"), style, "{}")
                }
            }
        }
    }

    @Test
    fun threeRealStreamEntryPointsMatchTheirRedactedPreviews() = runBlocking {
        val requests = mutableListOf<Request>()
        val client = ChatApi.defaultClient().newBuilder().addInterceptor { chain ->
            val request = chain.request()
            requests += request
            val frame = if (request.url.encodedPath.endsWith("messages")) {
                """{"type":"message_stop"}"""
            } else "[DONE]"
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("data: $frame\n\n".toResponseBody()).build()
        }.build()
        val api = api(client)
        api.streamChat(
            base, key, model, messages, true, "high", 8192, 1.0, 1.0, extra, fast = true,
        ).toList()
        api.streamResponses(base, key, model, messages, true, "high", 8192, 1.0, 1.0, extra).toList()
        api.streamMessage(
            base, key,
            buildAnthropicRequest(
                model.id, "", listOf(UiMessage("id", MessageRole.USER, "Hello")),
                searchEnabled = false, thinkingEnabled = true, requestTitle = false, latestReminder = null,
                maxTokens = 8192, deepSeekExtensions = false, temperature = 1.0, topP = 1.0,
            ), extra,
        ).toList()
        assertEquals(3, requests.size)
        val styles = listOf(ApiStyle.OPENAI, ApiStyle.RESPONSES, ApiStyle.ANTHROPIC)
        requests.zip(styles).forEach { (request, style) ->
            assertEquals("Bearer $key", request.header("Authorization"))
            assertEquals("text/event-stream", request.header("Accept"))
            assertEquals("Demo/2", request.header("User-Agent"))
            assertEquals("synthetic-secret", request.header("X-Relay"))
            val preview = requireNotNull(apiRequestPreview(settings(style), "Hello"))
            assertTrue(preview.startsWith("POST ${request.url}\n"))
            assertTrue(preview.contains("X-Title: Demo"))
            assertTrue(preview.contains("X-Relay: ***"))
            assertTrue(preview.contains("Authorization: Bearer ***"))
            assertFalse(preview.contains(key))
            assertFalse(preview.contains("synthetic-secret"))
            assertFalse(preview.contains("must-not-include-persona"))
            val buffer = Buffer().also { request.body!!.writeTo(it) }
            assertEquals(Json.parseToJsonElement(buffer.readUtf8()), Json.parseToJsonElement(preview.substringAfter("\n\n")))
            if (style == ApiStyle.ANTHROPIC) {
                assertEquals(AnthropicVersion, request.header("anthropic-version"))
                assertEquals(key, request.header("x-api-key"))
                assertTrue(preview.contains("x-api-key: ***"))
            }
        }
    }

    @Test
    fun modelProbeUsesSameHeadersButDoesNotLeakThemToNextProfile() = runBlocking {
        val requests = mutableListOf<Request>()
        val client = ChatApi.defaultClient().newBuilder().addInterceptor { chain ->
            val request = chain.request()
            requests += request
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("""{"data":[{"id":"one"}]}""".toResponseBody()).build()
        }.build()
        val api = api(client)
        assertEquals(listOf("one"), api.fetchModels(base, key, extra, ApiStyle.ANTHROPIC).getOrThrow())
        assertEquals(listOf("one"), api.fetchModels(base, "").getOrThrow())
        assertEquals("GET", requests.first().method)
        assertEquals("$base/models", requests.first().url.toString())
        assertEquals("application/json", requests.first().header("Accept"))
        assertEquals("synthetic-secret", requests.first().header("X-Relay"))
        assertEquals(key, requests.first().header("x-api-key"))
        assertNull(requests.last().header("Authorization"))
        assertNull(requests.last().header("X-Relay"))
        assertNull(requests.last().header("x-api-key"))
        assertEquals(ChatApi.USER_AGENT, requests.last().header("User-Agent"))
    }

    @Test
    fun redirectsNeverForwardPrivateHeadersToAnotherOrigin() = runBlocking {
        val forwarded = AtomicInteger()
        val origin = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val other = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        try {
            other.createContext("/") {
                forwarded.incrementAndGet()
                it.sendResponseHeaders(204, -1)
                it.close()
            }
            other.start()
            origin.createContext("/") {
                it.responseHeaders.set("Location", "http://127.0.0.1:${other.address.port}/other")
                it.sendResponseHeaders(302, -1)
                it.close()
            }
            origin.start()
            val api = api(ChatApi.defaultClient())
            val url = "http://127.0.0.1:${origin.address.port}/v1"
            for (style in ApiStyle.entries) {
                val headers = if (style == ApiStyle.ANTHROPIC) emptyMap() else extra
                val error = api.fetchModels(url, key, headers, style).exceptionOrNull()
                assertTrue(error?.message.orEmpty().contains("302"))
            }
            assertEquals(0, forwarded.get())
        } finally {
            origin.stop(0)
            other.stop(0)
        }
    }

    @Test
    fun previewExcludesUrlCredentialsAndUsesAutomaticProtocol() {
        val stored = settings(ApiStyle.OPENAI).copy(
            apiStyleId = "AUTO", baseUrl = "https://guest:pass@relay.example/backend-api/codex?token=in-query",
        )
        val preview = requireNotNull(apiRequestPreview(stored, "Hello"))
        assertTrue(preview.contains("\"input\""))
        listOf("guest", "pass", "in-query", "synthetic-secret", key).forEach { assertFalse(preview.contains(it)) }
        assertNull(apiRequestPreview(stored.copy(modelId = ""), "Hello"))
        assertNull(apiRequestPreview(stored.copy(baseUrl = "https://"), "Hello"))
    }

    @Test
    fun sensitiveValuesEchoedInHttpErrorsAreRedacted() {
        assertEquals("Bad *** / ***", "Bad $key / synthetic-secret".hideProviderSecrets(key, extra))
    }
}
