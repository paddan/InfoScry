package infoscry.llm

import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.preparePost
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.CancellationException

/** The transport both adapters stream through, so they cannot disagree about whose failure a failure is. */
internal object LlmStreamTransport {

    /**
     * Posts to [url] and hands the response to [consume] while its body is still arriving.
     *
     * `HttpClient.post` reads the whole body before it returns, which would turn a streamed answer into one
     * that appears at the end. A failure to reach the provider becomes a [LlmError]; anything [consume]
     * throws, a failing reader included, passes unchanged.
     */
    suspend fun <T> post(
        client: HttpClient,
        url: String,
        profileName: String,
        configure: HttpRequestBuilder.() -> Unit,
        consume: suspend (HttpResponse) -> T,
    ): T {
        var answered = false
        return try {
            client.preparePost(url, configure).execute { response ->
                answered = true
                consume(response)
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Throwable) {
            if (answered) throw failure
            throw LlmError.ProviderUnavailableError("the provider could not be reached: $profileName", cause = failure)
        }
    }

    /**
     * Passes each server-sent event of [response] to [accept] until it returns false.
     *
     * Returns whether [accept] ended the stream; false means the connection did.
     */
    suspend fun readEvents(response: HttpResponse, accept: suspend (SseEvent) -> Boolean): Boolean {
        val scanner = SseScanner()
        val channel = response.bodyAsChannel()
        while (true) {
            val line = readLine(channel) ?: break
            for (event in scanner.feed(line + "\n")) if (!accept(event)) return true
        }
        for (event in scanner.finish()) if (!accept(event)) return true
        return false
    }

    /** The failure of a stream whose provider never said it was finished. */
    fun endedEarly(cause: Throwable? = null): LlmError =
        LlmError.ProviderUnavailableError("the provider's answer ended before it was complete", cause = cause)

    private suspend fun readLine(channel: ByteReadChannel): String? = try {
        LlmSseLineReader.readLine(channel)
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (failure: Throwable) {
        throw endedEarly(failure)
    }
}
