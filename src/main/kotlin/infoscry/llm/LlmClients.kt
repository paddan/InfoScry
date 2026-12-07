package infoscry.llm

/**
 * Builds the non-streaming client a profile's provider speaks.
 *
 * Its engine sets no request timeout of its own: the CIO default of 15 seconds would cut every slow non-streamed
 * answer (a local model extracting a long passage), and the caller bounds each call itself.
 */
object LlmClients {

    /** A client that owns its HTTP engine: close it when the work it was built for is done. */
    fun completion(profile: LlmProfile, environment: (String) -> String? = System::getenv): ClosableCompletionClient {
        val http = httpClient(profile)
        val inner = when (profile.provider) {
            LlmProvider.OPENAI_COMPATIBLE -> OpenAiCompatibleClient(profile, environment, http)
            LlmProvider.ANTHROPIC -> AnthropicClient(profile, environment, http)
        }
        return ClosableCompletionClient(inner, http)
    }

    /** The engine request timeout a completion client for [profile] is built with; 0 means none. */
    internal fun completionEngineRequestTimeoutMillis(@Suppress("UNUSED_PARAMETER") profile: LlmProfile): Long = NO_ENGINE_TIMEOUT

    private fun httpClient(profile: LlmProfile) = io.ktor.client.HttpClient(io.ktor.client.engine.cio.CIO) {
        engine { requestTimeout = completionEngineRequestTimeoutMillis(profile) }
    }

    private const val NO_ENGINE_TIMEOUT = 0L
}

/** A completion client together with the HTTP engine it alone uses; closing it releases the engine's threads. */
class ClosableCompletionClient internal constructor(
    internal val inner: LlmCompletionClient,
    private val http: io.ktor.client.HttpClient,
) : LlmCompletionClient, AutoCloseable {
    override suspend fun complete(request: LlmRequest): LlmCompletion = inner.complete(request)

    override fun close() = http.close()
}
