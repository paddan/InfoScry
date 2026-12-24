package infoscry.llm

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/** A non-streamed completion says whether the provider stopped it at the output limit. */
class CompletionTruncationTest {

    @Test
    fun `an OpenAI completion stopped by the output limit is truncated`() = runBlocking {
        assertTrue(openAi("length").truncated)
        assertFalse(openAi("stop").truncated)
        assertEquals("{}", openAi("stop").text)
    }

    @Test
    fun `an Anthropic completion stopped by the output limit is truncated`() = runBlocking {
        assertTrue(anthropic("max_tokens").truncated)
        assertFalse(anthropic("end_turn").truncated)
        assertEquals("{}", anthropic("end_turn").text)
    }

    @Test
    fun `an Anthropic completion that begins with thinking still returns its text`() = runBlocking {
        val body = """{"content":[{"type":"thinking","thinking":"","signature":"s"},{"type":"text","text":"a"},{"type":"text","text":"b"}],"stop_reason":"end_turn"}"""

        val completion = complete(LlmProvider.ANTHROPIC, body) { profile, client -> AnthropicClient(profile, { null }, client) }

        assertEquals("ab", completion.text)
    }

    @Test
    fun `a completion the provider refused is not an answer`() = runBlocking<Unit> {
        assertFailsWith<LlmError> { anthropic("refusal") }
        assertFailsWith<LlmError> { openAi("content_filter") }
    }

    @Test
    fun `a completion client is built for each provider`() {
        assertTrue(LlmClients.completion(profile(LlmProvider.OPENAI_COMPATIBLE, "http://127.0.0.1:1")).inner is OpenAiCompatibleClient)
        assertTrue(LlmClients.completion(profile(LlmProvider.ANTHROPIC, "http://127.0.0.1:1")).inner is AnthropicClient)
    }

    private suspend fun openAi(finishReason: String): LlmCompletion {
        val body = """{"choices":[{"message":{"role":"assistant","content":"{}"},"finish_reason":"$finishReason"}],"usage":{"prompt_tokens":3,"completion_tokens":1}}"""
        return complete(LlmProvider.OPENAI_COMPATIBLE, body) { profile, client -> OpenAiCompatibleClient(profile, { null }, client, RetryPolicy(retryDelay = { })) }
    }

    private suspend fun anthropic(stopReason: String): LlmCompletion {
        val body = """{"content":[{"type":"text","text":"{}"}],"stop_reason":"$stopReason","usage":{"input_tokens":3,"output_tokens":1}}"""
        return complete(LlmProvider.ANTHROPIC, body) { profile, client -> AnthropicClient(profile, { null }, client, RetryPolicy(retryDelay = { })) }
    }

    private suspend fun complete(
        provider: LlmProvider,
        body: String,
        build: (LlmProfile, HttpClient) -> LlmCompletionClient,
    ): LlmCompletion {
        val server = FakeOpenAiServer(listOf(FakeOpenAiResponse(body = body)))
        val client = HttpClient(CIO)
        try {
            return build(profile(provider, server.url), client)
                .complete(LlmRequest(messages = listOf(LlmMessage("user", "q"))))
        } finally {
            client.close()
            server.close()
        }
    }

    private fun profile(provider: LlmProvider, endpoint: String): LlmProfile = LlmProfile(
        id = "test-profile",
        name = "test",
        provider = provider,
        model = "test-model",
        contextWindow = 8192,
        maxOutputTokens = 512,
        inputPricePerMillion = 1.0,
        outputPricePerMillion = 1.0,
        cacheReadPricePerMillion = 0.0,
        enabled = true,
        endpoint = endpoint,
        apiKeyEnvironmentVariable = null,
    )
}
