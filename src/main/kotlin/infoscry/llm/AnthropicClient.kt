package infoscry.llm

import infoscry.investigate.NativeReasoning
import kotlinx.serialization.json.JsonArray
import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * A client for Anthropic's Messages API.
 *
 * One implementation covers every Anthropic endpoint that speaks `/v1/messages`: it sends the key in
 * the `x-api-key` header (their auth model), the required `anthropic-version` header, and the streamed
 * tool protocol, and reassembles the provider-neutral [LlmEvent] stream so Ask and Investigate cannot
 * tell it from the OpenAI adapter.
 *
 * ## Messages streaming protocol (Anthropic)
 *
 * The stream is SSE with `event:`/`data:` pairs. The JSON payload always carries a `type`; this adapter
 * dispatches on that type:
 *
 * - `message_start` — may carry the first `usage` block (emit `Usage`).
 * - `content_block_start` — a text block begins (its `text` may already be present), or a `tool_use`
 *   block begins with its `id`, `name` and an `input` object that may already hold a partial
 *   argument document.
 * - `content_block_delta` — `text_delta` appends answer text; `input_json_delta` appends to the
 *   argument JSON of the tool-use block at `index`.
 * - `content_block_stop` — the block at `index` is complete; a tool-use block is now a complete
 *   [LlmEvent.ToolCallReady].
 * - `message_delta` — may carry the final `usage` (including cache reads) and the `stop_reason`.
 * - `message_stop` — the stream's end. There is no `[DONE]` sentinel in this protocol, and a stream that
 *   stops without this event was cut off.
 * - `error` — the provider failed after the response began.
 * - `ping` and unknown types — ignored, so a provider that adds a type never breaks the loop.
 *
 * ## Streaming and failure discipline
 *
 * Identical to the OpenAI adapter: retry on 429/5xx **before the first delta** via [RetryPolicy]; a
 * stream that has begun emitting is never replayed; a stream that ends while a tool-use block is still
 * open is a [LlmError.MalformedResponseError], and any other stream without `message_stop` is a
 * [LlmError.ProviderUnavailableError]. An answer stopped at the output limit emits [LlmEvent.Truncated], and
 * a tool call in such an answer is refused even when its input parses. A [LlmError] carries typed fields only — no request
 * body, response body, prompt or key value ever reaches an error message or a log line.
 */
class AnthropicClient(
    private val profile: LlmProfile,
    private val lookup: (String) -> String?,
    private val client: HttpClient = LlmClients.shared,
    private val retryPolicy: RetryPolicy = RetryPolicy(),
) : LlmStreamingClient, LlmCompletionClient {

    init {
        require(profile.endpoint.isNotBlank()) {
            "an Anthropic profile must configure an endpoint, was '${profile.endpoint}'"
        }
        require(profile.provider == LlmProvider.ANTHROPIC) {
            "AnthropicClient requires an ANTHROPIC profile, was ${profile.provider}"
        }
    }

    private val endpoint: String = profile.endpoint.trimEnd('/')
    private val url: String get() = "$endpoint/v1/messages"

    private class ToolUseAccumulator(
        val index: Int,
        var id: String? = null,
        var name: String? = null,
        val arguments: StringBuilder = StringBuilder(),
    )

    override fun stream(request: LlmRequest): Flow<LlmEvent> = flow {
        var attempt = 1
        while (true) {
            val finished = LlmStreamTransport.post(client, url, profile.name, { request(request) }) { response ->
                val status = response.status.value
                when {
                    response.status.isSuccess() -> {
                        consume(response, request.reasoning is NativeReasoning.AnthropicThinkingBudget)
                        true
                    }
                    retryPolicy.isRetryableStatus(status) && attempt <= retryPolicy.maxRetries -> false
                    else -> throw mapFailure(status)
                }
            }
            if (finished) {
                emit(LlmEvent.Completed)
                return@flow
            }
            retryPolicy.waitBeforeRetry(attempt)
            attempt += 1
        }
    }

    override suspend fun complete(request: LlmRequest): LlmCompletion {
        val response = client.post(url) { request(request, stream = false) }
        if (!response.status.isSuccess()) throw mapFailure(response.status.value)
        val body = response.bodyAsText()
        val result = try {
            LlmJson.decodeFromString<AnthropicCompletionResponse>(body)
        } catch (failure: Throwable) {
            throw LlmError.MalformedResponseError("the provider returned an invalid correction response", failure)
        }
        if (result.stop_reason == STOP_REFUSED) throw refused()
        return LlmCompletion(
            // Models that always think put a thinking block before the text.
            text = result.content.filter { it.type == "text" }.joinToString("") { it.text.orEmpty() },
            usage = result.usage?.let(::usageOf) ?: TokenUsage(0, 0),
            truncated = result.stop_reason in STOP_TRUNCATED,
        )
    }

    private fun HttpRequestBuilder.request(request: LlmRequest, stream: Boolean = true) {
        profile.apiKeyEnvironmentVariable?.let { variable ->
            lookup(variable)?.let { key -> header("x-api-key", key) }
        }
        header("anthropic-version", "2023-06-01")
        contentType(ContentType.Application.Json)
        setBody(LlmJson.encodeToString(buildAnthropicMessagesRequest(profile.model, request, stream)))
    }

    // ---- Response consumption (a FlowCollector extension so `emit` binds to the stream) ----

    /** Dispatches each event by its JSON `type`, then decides from the stop reason what the stream was. */
    private suspend fun FlowCollector<LlmEvent>.consume(response: HttpResponse, thinking: Boolean) {
        val content = AnthropicContentAccumulator(thinking)
        val toolUses = ArrayList<ToolUseAccumulator>()
        var calledTool = false
        var stopReason: String? = null
        val ended = LlmStreamTransport.readEvents(response) { event ->
            val payload = event.data.trim()
            if (payload.isEmpty()) return@readEvents true // a keep-alive or a bare ping
            content.accept(payload)
            val message = decode(payload)
            message.delta?.stop_reason?.let { stopReason = it }
            if (message.content_block?.type == "tool_use") calledTool = true
            applyEvent(message, toolUses)
        }
        if (!ended && toolUses.isNotEmpty()) {
            throw LlmError.MalformedResponseError("the provider ended the stream before completing a tool call")
        }
        val assistantContent = content.finish()
        if (!ended) throw LlmStreamTransport.endedEarly()
        if (stopReason == STOP_REFUSED) throw refused()
        if (stopReason in STOP_TRUNCATED) {
            if (calledTool) throw LlmError.MalformedResponseError("the output limit cut off a tool call")
            emit(LlmEvent.Truncated)
        }
        assistantContent?.let { emit(LlmEvent.AssistantContentReady(it)) }
    }

    /**
     * Returns false once `message_stop` is seen; throws on an unparseable event. On `content_block_stop`
     * a complete tool-use call is emitted immediately, so a later truncation cannot present a partial
     * call as complete.
     */
    private suspend fun FlowCollector<LlmEvent>.applyEvent(
        message: AnthropicEvent,
        toolUses: MutableList<ToolUseAccumulator>,
    ): Boolean {
        if (message.type == "message_stop") {
            return false
        }
        if (message.type == "message_start") {
            message.usage?.let { emitUsage(it) }
        } else if (message.type == "content_block_start") {
            val index = message.index
            if (index == null) {
                throw malformed("content_block_start carried no block index")
            }
            val block = message.content_block
            if (block == null) {
                throw malformed("content_block_start carried no content block")
            }
            if (block.type == "text") {
                block.text?.let { emit(LlmEvent.TextDelta(it)) }
            } else if (block.type == "tool_use") {
                var accumulated = toolUses.firstOrNull { it.index == index }
                if (accumulated == null) {
                    accumulated = ToolUseAccumulator(index = index)
                    toolUses.add(accumulated)
                }
                block.id?.let { accumulated.id = it }
                block.name?.let { accumulated.name = it }
                block.input?.let { input ->
                    val initial = inputJson(input)
                    // Anthropic's `input` at content_block_start is an *initial* argument object that the
                    // input_json_delta fragments continue. An empty object is a placeholder and must not
                    // be prepended — `{}{...}` is invalid JSON and would break every assembled tool call.
                    if (initial.isNotEmpty() && initial != "{}") {
                        accumulated.arguments.append(initial)
                    }
                }
            }
        } else if (message.type == "content_block_delta") {
            val index = message.index
            val delta = message.delta
            if (index == null || delta == null) {
                throw malformed("content_block_delta carried no index or delta")
            }
            if (delta.type == "text_delta") {
                delta.text?.let { emit(LlmEvent.TextDelta(it)) }
            } else if (delta.type == "input_json_delta") {
                val accumulated = toolUses.firstOrNull { it.index == index }
                if (accumulated == null) {
                    throw malformed("input_json_delta arrived for an unknown block index $index")
                }
                delta.partial_json?.let { accumulated.arguments.append(it) }
            }
        } else if (message.type == "content_block_stop") {
            val index = message.index
            if (index == null) {
                throw malformed("content_block_stop carried no block index")
            }
            val completed = toolUses.firstOrNull { it.index == index }
            if (completed != null) {
                flushToolUse(completed)
                toolUses.remove(completed)
            }
        } else if (message.type == "message_delta") {
            message.usage?.let { emitUsage(it) }
        } else if (message.type == "error") {
            throw LlmError.ProviderUnavailableError("the provider failed while answering")
        } else {
            // ping and unknown types are ignored.
        }
        return true
    }

    /** Emits one completed tool call; an id or name that never arrived is a truncated stream. */
    private suspend fun FlowCollector<LlmEvent>.flushToolUse(call: ToolUseAccumulator) {
        val id = call.id
        val name = call.name
        if (id == null || name == null) {
            throw LlmError.MalformedResponseError(
                "the provider ended the block before completing a tool call",
            )
        }
        emit(
            LlmEvent.ToolCallReady(
                ToolCall(id = id, name = name, arguments = call.arguments.toString().ifEmpty { "{}" }),
            ),
        )
    }

    private suspend fun FlowCollector<LlmEvent>.emitUsage(usage: AnthropicUsage) {
        emit(LlmEvent.Usage(usageOf(usage)))
    }

    private fun usageOf(usage: AnthropicUsage): TokenUsage = TokenUsage(
        inputTokens = nonNegative(usage.input_tokens),
        outputTokens = nonNegative(usage.output_tokens),
        cacheReadTokens = nonNegative(usage.cache_read_input_tokens),
    )

    private fun refused() = LlmError.MalformedResponseError("the provider refused to finish the answer")

    private fun malformed(reason: String): LlmError.MalformedResponseError =
        LlmError.MalformedResponseError(reason)

    // ---- Decoding ----

    /**
     * Decodes one SSE payload. Unlike the OpenAI adapter's first version, the payload is **never**
     * interpolated into the error message or printed: a response body in an error crosses the
     * logging/API boundary unredacted, which Review Focus 5 forbids.
     */
    private fun decode(payload: String): AnthropicEvent = try {
        LlmJson.decodeFromString<AnthropicEvent>(payload)
    } catch (failure: Throwable) {
        throw LlmError.MalformedResponseError(
            "the provider sent an event that is not its protocol",
            cause = failure,
        )
    }

    /** Serialises a tool-use `input` object (possibly partial) as the opening of the arguments JSON. */
    private fun inputJson(input: JsonElement): String = try {
        input.toString()
    } catch (failure: Throwable) {
        throw LlmError.MalformedResponseError(
            "a tool-use input could not be represented as JSON",
            cause = failure,
        )
    }

    // ---- Request encoding ----

    private fun mapFailure(statusCode: Int): LlmError {
        if (statusCode == 400) {
            return LlmError.UnsupportedToolsError(
                "the provider refused the request (HTTP 400): the model, the tools or a requested " +
                    "option is not supported on this endpoint",
            )
        }
        if (statusCode == 429) {
            return LlmError.RateLimitedError(
                "the provider asked us to slow down (HTTP 429)",
                statusCode = statusCode,
            )
        }
        if (statusCode == 401 || statusCode == 403 || statusCode == 422) {
            return LlmError.AuthenticationError(
                "the provider rejected the credential or the request (HTTP $statusCode)",
                statusCode = statusCode,
            )
        }
        return LlmError.ProviderUnavailableError(
            if (statusCode in 500..599) "the provider failed (HTTP $statusCode)"
            else "the provider responded unexpectedly (HTTP $statusCode)",
            statusCode = statusCode,
        )
    }

    private fun nonNegative(value: Long?): Long = (value ?: 0L).let { if (it < 0) 0L else it }

    private companion object {
        const val STOP_REFUSED = "refusal"
        val STOP_TRUNCATED = setOf("max_tokens", "model_context_window_exceeded")
    }
}

// ---- Anthropic Messages wire types ----

@Serializable
data class AnthropicThinking(val type: String = "enabled", val budget_tokens: Int? = null)

@Serializable
data class AnthropicOutputConfig(val effort: String)

@Serializable
data class AnthropicMessagesRequest(
    val model: String,
    val max_tokens: Int,
    val stream: Boolean = true,
    /** The rules of the conversation. The protocol has no system message at the start of [messages]. */
    val system: String? = null,
    val messages: List<AnthropicMessage>,
    val tools: List<AnthropicTool>? = null,
    val tool_choice: AnthropicToolChoice? = null,
    val thinking: AnthropicThinking? = null,
    val output_config: AnthropicOutputConfig? = null,
)

@Serializable
data class AnthropicToolChoice(
    val type: String = "tool",
    val name: String,
)

@Serializable
data class AnthropicMessage(
    val role: String,
    val content: JsonElement,
)

@Serializable
data class AnthropicTool(
    val name: String,
    val description: String = "",
    /** The parameters schema as a JSON object; [LlmRequest] tools carry it as its own document. */
    val input_schema: JsonElement? = null,
)

/** One SSE `data:` payload in a Messages stream. */
@Serializable
data class AnthropicEvent(
    val type: String,
    val index: Int? = null,
    val content_block: AnthropicContentBlock? = null,
    val delta: AnthropicDelta? = null,
    val usage: AnthropicUsage? = null,
)

@Serializable
data class AnthropicContentBlock(
    val type: String? = null,
    val id: String? = null,
    val name: String? = null,
    val text: String? = null,
    val input: JsonElement? = null,
)

@Serializable
data class AnthropicDelta(
    val type: String? = null,
    val text: String? = null,
    val partial_json: String? = null,
    /** Why the answer ended; only on a `message_delta`. */
    val stop_reason: String? = null,
)

@Serializable
data class AnthropicUsage(
    val input_tokens: Long? = null,
    val output_tokens: Long? = null,
    val cache_read_input_tokens: Long? = null,
)
@Serializable data class AnthropicCompletionResponse(val content: List<AnthropicContentBlock> = emptyList(), val usage: AnthropicUsage? = null, val stop_reason: String? = null)

/**
 * The one place a request becomes an Anthropic Messages envelope. The adapter sends exactly what
 * [RequestBudget.measure] measures, so tool encoding exists in one copy only.
 */
internal fun buildAnthropicMessagesRequest(
    model: String,
    request: LlmRequest,
    stream: Boolean = true,
): AnthropicMessagesRequest = AnthropicMessagesRequest(
    model = model,
    max_tokens = request.maxOutputTokens,
    thinking = when (val reasoning = request.reasoning) {
        is NativeReasoning.AnthropicThinkingBudget -> AnthropicThinking(budget_tokens = reasoning.tokens)
        is NativeReasoning.AnthropicEffort -> AnthropicThinking(type = "adaptive")
        else -> null
    },
    output_config = (request.reasoning as? NativeReasoning.AnthropicEffort)?.let { AnthropicOutputConfig(it.value) },
    stream = stream,
    system = request.messages.filter { it.role == "system" }.joinToString("\n\n") { it.content }.ifEmpty { null },
    messages = request.messages.filter { it.role != "system" }.map { message ->
        when {
            message.assistantContent != null && request.reasoning is NativeReasoning.AnthropicThinkingBudget -> AnthropicMessage(
                role = "assistant", content = JsonArray(message.assistantContent.blocks),
            )
            message.toolCalls.isNotEmpty() -> AnthropicMessage(
                role = message.role, // the contract invariant guarantees "assistant"
                content = buildJsonArray {
                    message.toolCalls.forEach { call ->
                        add(
                            buildJsonObject {
                                put("type", "tool_use")
                                put("id", call.id)
                                put("name", call.name)
                                put("input", toolParametersJson(call.arguments))
                            },
                        )
                    }
                },
            )
            message.toolCallId != null -> AnthropicMessage(
                role = "user", // Anthropic sends tool results as user-role content blocks
                content = buildJsonArray {
                    add(
                        buildJsonObject {
                            put("type", "tool_result")
                            put("tool_use_id", message.toolCallId)
                            put("content", message.content)
                        },
                    )
                },
            )
            else -> AnthropicMessage(role = message.role, content = JsonPrimitive(message.content))
        }
    },
    tools = request.tools.takeIf { it.isNotEmpty() }?.map { tool ->
        AnthropicTool(
            name = tool.name,
            description = tool.description,
            input_schema = toolParametersJson(tool.parametersJson ?: EMPTY_INPUT_SCHEMA),
        )
    },
    tool_choice = request.requiredToolName?.let { required ->
        AnthropicToolChoice(name = required)
    },
)

/** The protocol requires a schema, also from a tool that takes no input. */
private const val EMPTY_INPUT_SCHEMA = """{"type":"object","properties":{}}"""

/** Parses one tool parameters/arguments JSON document; the shared gate for both providers and the budget. */
internal fun toolParametersJson(raw: String): JsonElement = try {
    LlmJson.parseToJsonElement(raw)
} catch (failure: Throwable) {
    throw LlmError.MalformedResponseError(
        "a tool carried invalid parameters JSON",
        cause = failure,
    )
}
