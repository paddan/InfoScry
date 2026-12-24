package infoscry.llm

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * How a stream ends decides whether its text is an answer.
 *
 * Only an end the provider announced is one. A connection that closes, an error sent in the middle and a
 * refusal are failures however much text came first, and an answer stopped at the output limit says so.
 */
class LlmStreamEndingTest {

    @Test
    fun `a stream that stops without an announced end is a failure`() {
        LlmProvider.entries.forEach { provider ->
            val seen = mutableListOf<LlmEvent>()

            assertFailsWith<LlmError.ProviderUnavailableError>("$provider") { stream(provider, text(provider), seen) }

            assertEquals(listOf<LlmEvent>(LlmEvent.TextDelta("half")), seen, "$provider")
        }
    }

    @Test
    fun `an error sent in the middle of a stream is a failure that does not repeat it`() {
        val errors = mapOf(
            LlmProvider.ANTHROPIC to """{"type":"error","error":{"type":"overloaded_error","message":"private detail"}}""",
            LlmProvider.OPENAI_COMPATIBLE to """{"error":{"message":"private detail","code":502}}""",
        )
        errors.forEach { (provider, error) ->
            val failure = assertFailsWith<LlmError.ProviderUnavailableError>("$provider") {
                stream(provider, text(provider) + data(error) + end(provider))
            }
            assertFalse(failure.toString().contains("private detail"))
        }
    }

    @Test
    fun `an answer stopped at the output limit says so before it completes`() {
        val expected = listOf(LlmEvent.TextDelta("half"), LlmEvent.Truncated, LlmEvent.Completed)
        listOf("max_tokens", "model_context_window_exceeded").forEach { reason ->
            assertEquals(expected, stream(LlmProvider.ANTHROPIC, text(LlmProvider.ANTHROPIC) + stop(LlmProvider.ANTHROPIC, reason) + end(LlmProvider.ANTHROPIC)))
        }
        assertEquals(expected, stream(LlmProvider.OPENAI_COMPATIBLE, text(LlmProvider.OPENAI_COMPATIBLE) + stop(LlmProvider.OPENAI_COMPATIBLE, "length") + end(LlmProvider.OPENAI_COMPATIBLE)))
    }

    @Test
    fun `an answer the provider refused to finish is a failure`() {
        mapOf(LlmProvider.ANTHROPIC to "refusal", LlmProvider.OPENAI_COMPATIBLE to "content_filter").forEach { (provider, reason) ->
            assertFailsWith<LlmError>("$provider") { stream(provider, text(provider) + stop(provider, reason) + end(provider)) }
        }
    }

    @Test
    fun `a finish reason ends an OpenAI stream that never sends its end marker`() {
        val provider = LlmProvider.OPENAI_COMPATIBLE

        assertEquals(listOf(LlmEvent.TextDelta("half"), LlmEvent.Completed), stream(provider, text(provider) + stop(provider, "stop")))
        assertEquals(listOf(LlmEvent.TextDelta("half"), LlmEvent.Completed), stream(provider, text(provider) + end(provider)))
    }

    @Test
    fun `an OpenAI tool call is delivered whatever the normal finish reason is called`() {
        val expected = listOf(LlmEvent.ToolCallReady(ToolCall("c1", "find", """{"q":"x"}""")), LlmEvent.Completed)
        val call = openAiCall("""{\"q\":\"x\"}""")
        listOf("tool_calls", "stop", "function_call").forEach { reason ->
            assertEquals(expected, stream(LlmProvider.OPENAI_COMPATIBLE, call + stop(LlmProvider.OPENAI_COMPATIBLE, reason) + end(LlmProvider.OPENAI_COMPATIBLE)), reason)
        }
        assertEquals(expected, stream(LlmProvider.OPENAI_COMPATIBLE, call + end(LlmProvider.OPENAI_COMPATIBLE)), "no finish reason")
    }

    @Test
    fun `a tool call cut off by the connection or the output limit is never delivered as complete`() {
        val provider = LlmProvider.OPENAI_COMPATIBLE
        val half = openAiCall("""{\"q\":""")
        listOf(half, half + stop(provider, "length") + end(provider)).forEach { body ->
            val seen = mutableListOf<LlmEvent>()
            assertFailsWith<LlmError> { stream(provider, body, seen) }
            assertEquals(emptyList(), seen)
        }
        val anthropic = data("""{"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"c1","name":"find","input":{}}}""") +
            data("""{"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"{\"q\":\"x\"}"}}""") +
            data("""{"type":"content_block_stop","index":0}""")
        // A cut-off input can parse as a smaller valid one, so the stop reason decides and not the JSON.
        assertFailsWith<LlmError> { stream(LlmProvider.ANTHROPIC, anthropic + stop(LlmProvider.ANTHROPIC, "max_tokens") + end(LlmProvider.ANTHROPIC)) }
    }

    @Test
    fun `text reaches the reader while the provider is still writing`() = runBlocking<Unit> {
        LlmProvider.entries.forEach { provider ->
            FakeOpenAiServer(listOf(FakeOpenAiResponse(stream = true, body = text(provider), declaredLength = 10_000, holdMillis = 60_000))).use { server ->
                HttpClient(CIO).use { http ->
                    withTimeout(10.seconds) {
                        assertEquals(LlmEvent.TextDelta("half"), client(provider, server.url, http).stream(REQUEST).first())
                    }
                }
            }
        }
    }

    @Test
    fun `the clients Ask and Investigate use outlast the engine's own fifteen seconds`() = runBlocking {
        LlmProvider.entries.flatMap { provider ->
            val body = text(provider) + end(provider)
            listOf(
                FakeOpenAiResponse(stream = true, body = body, responseDelayMillis = SLOW_MILLIS),
                FakeOpenAiResponse(stream = true, body = body, fragmentBytes = body.length / 4, gapMillis = SLOW_MILLIS / 4),
            ).map { response ->
                async(Dispatchers.IO) {
                    FakeOpenAiServer(listOf(response)).use { server ->
                        val profile = profile(provider, server.url)
                        val client: LlmStreamingClient = when (provider) {
                            LlmProvider.ANTHROPIC -> AnthropicClient(profile, { null })
                            LlmProvider.OPENAI_COMPATIBLE -> OpenAiCompatibleClient(profile, { null })
                        }
                        assertEquals(listOf(LlmEvent.TextDelta("half"), LlmEvent.Completed), client.stream(REQUEST).toList())
                    }
                }
            }
        }.plus(
            async(Dispatchers.IO) {
                val body = """{"choices":[{"message":{"role":"assistant","content":"whole"},"finish_reason":"stop"}]}"""
                FakeOpenAiServer(listOf(FakeOpenAiResponse(body = body, responseDelayMillis = SLOW_MILLIS))).use { server ->
                    LlmClients.completion(profile(LlmProvider.OPENAI_COMPATIBLE, server.url)).use { assertEquals("whole", it.complete(REQUEST).text) }
                }
            },
        ).awaitAll()
        Unit
    }

    @Test
    fun `a provider that goes silent is given up on`() {
        LlmProvider.entries.forEach { provider ->
            listOf(
                FakeOpenAiResponse(stream = true, body = text(provider), responseDelayMillis = 60_000),
                FakeOpenAiResponse(stream = true, body = text(provider), declaredLength = 10_000, holdMillis = 60_000),
            ).forEach { response ->
                assertFailsWith<LlmError.ProviderUnavailableError>("$provider") {
                    FakeOpenAiServer(listOf(response)).use { server ->
                        LlmClients.http(silence = 300.milliseconds).use { http ->
                            runBlocking { withTimeout(10.seconds) { client(provider, server.url, http).stream(REQUEST).toList() } }
                        }
                    }
                }
            }
        }
    }

    @Test
    fun `a failure in the reader is not reported as the provider's`() {
        LlmProvider.entries.forEach { provider ->
            val thrown = AtomicBoolean()
            assertFailsWith<IllegalStateException> {
                FakeOpenAiServer(listOf(FakeOpenAiResponse(stream = true, body = text(provider) + end(provider)))).use { server ->
                    HttpClient(CIO).use { http ->
                        runBlocking { client(provider, server.url, http).stream(REQUEST).collect { thrown.set(true); error("reader") } }
                    }
                }
            }
            assertEquals(true, thrown.get())
        }
    }

    private fun stream(provider: LlmProvider, body: String, seen: MutableList<LlmEvent> = mutableListOf()): List<LlmEvent> = runBlocking {
        FakeOpenAiServer(listOf(FakeOpenAiResponse(stream = true, body = body))).use { server ->
            HttpClient(CIO).use { http -> client(provider, server.url, http).stream(REQUEST).onEach { seen += it }.toList() }
        }
    }

    private fun client(provider: LlmProvider, url: String, http: HttpClient): LlmStreamingClient {
        val retry = RetryPolicy(retryDelay = { })
        return when (provider) {
            LlmProvider.ANTHROPIC -> AnthropicClient(profile(provider, url), { null }, http, retry)
            LlmProvider.OPENAI_COMPATIBLE -> OpenAiCompatibleClient(profile(provider, url), { null }, http, retry)
        }
    }

    private fun data(json: String) = "data: $json\n\n"

    private fun text(provider: LlmProvider) = data(
        when (provider) {
            LlmProvider.ANTHROPIC -> """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"half"}}"""
            LlmProvider.OPENAI_COMPATIBLE -> """{"choices":[{"delta":{"content":"half"},"finish_reason":null}],"error":null}"""
        },
    )

    private fun stop(provider: LlmProvider, reason: String) = data(
        when (provider) {
            LlmProvider.ANTHROPIC -> """{"type":"message_delta","delta":{"stop_reason":"$reason"}}"""
            LlmProvider.OPENAI_COMPATIBLE -> """{"choices":[{"delta":{},"finish_reason":"$reason"}]}"""
        },
    )

    private fun end(provider: LlmProvider) = data(if (provider == LlmProvider.ANTHROPIC) """{"type":"message_stop"}""" else "[DONE]")

    private fun openAiCall(arguments: String) =
        data("""{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"c1","function":{"name":"find","arguments":"$arguments"}}]}}]}""")

    private fun profile(provider: LlmProvider, endpoint: String) = LlmProfile(
        id = "p", name = "test", provider = provider, model = "m", contextWindow = 8192, maxOutputTokens = 512,
        inputPricePerMillion = 0.0, outputPricePerMillion = 0.0, cacheReadPricePerMillion = 0.0, enabled = true, endpoint = endpoint,
    )

    private companion object {
        val REQUEST = LlmRequest(listOf(LlmMessage("user", "q")))

        /** Past CIO's default request timeout of 15 seconds. */
        const val SLOW_MILLIS = 17_000L
    }
}
