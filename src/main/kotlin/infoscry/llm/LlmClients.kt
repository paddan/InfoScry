package infoscry.llm

/**
 * Builds the non-streaming client a profile's provider speaks.
 *
 * Its engine sets no request timeout of its own: the CIO default of 15 seconds would cut every slow non-streamed
 * answer (a local model extracting a long passage), and the caller bounds each call itself.
 */
object LlmClients {

    fun completion(profile: LlmProfile, environment: (String) -> String? = System::getenv): LlmCompletionClient =
        when (profile.provider) {
            LlmProvider.OPENAI_COMPATIBLE -> OpenAiCompatibleClient(profile, environment, httpClient(profile))
            LlmProvider.ANTHROPIC -> AnthropicClient(profile, environment, httpClient(profile))
        }

    /** The engine request timeout a completion client for [profile] is built with; 0 means none. */
    internal fun completionEngineRequestTimeoutMillis(@Suppress("UNUSED_PARAMETER") profile: LlmProfile): Long = NO_ENGINE_TIMEOUT

    private fun httpClient(profile: LlmProfile) = io.ktor.client.HttpClient(io.ktor.client.engine.cio.CIO) {
        engine { requestTimeout = completionEngineRequestTimeoutMillis(profile) }
    }

    private const val NO_ENGINE_TIMEOUT = 0L
}
