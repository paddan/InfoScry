package infoscry.llm

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.engine.cio.endpoint
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * Builds the HTTP clients that carry provider calls.
 *
 * None of them has a request timeout: the CIO default of 15 seconds covers a whole call, streamed body
 * included, and would cut every slow answer. What is bounded is silence, so a provider that keeps writing is
 * never cut off and one that has gone away does not hold a reader forever.
 */
object LlmClients {

    /** How long a provider may send nothing before a call is given up: long enough for a local model to load. */
    val SILENCE_TIMEOUT: Duration = 10.minutes

    /** The transport of every streamed answer. One for the process, because each engine owns threads and connections. */
    val shared: HttpClient by lazy { http() }

    /** A transport the caller closes. */
    fun http(silence: Duration = SILENCE_TIMEOUT): HttpClient = HttpClient(CIO) {
        engine {
            requestTimeout = NO_REQUEST_TIMEOUT
            endpoint { socketTimeout = silence.inWholeMilliseconds }
        }
    }

    /** A non-streaming client that owns its HTTP engine: close it when the work it was built for is done. */
    fun completion(profile: LlmProfile, environment: (String) -> String? = System::getenv): ClosableCompletionClient {
        val http = http()
        val inner = when (profile.provider) {
            LlmProvider.OPENAI_COMPATIBLE -> OpenAiCompatibleClient(profile, environment, http)
            LlmProvider.ANTHROPIC -> AnthropicClient(profile, environment, http)
        }
        return ClosableCompletionClient(inner, http)
    }

    private const val NO_REQUEST_TIMEOUT = 0L
}

/** A completion client together with the HTTP engine it alone uses; closing it releases the engine's threads. */
class ClosableCompletionClient internal constructor(
    internal val inner: LlmCompletionClient,
    private val http: HttpClient,
) : LlmCompletionClient, AutoCloseable {
    override suspend fun complete(request: LlmRequest): LlmCompletion = inner.complete(request)

    override fun close() = http.close()
}
