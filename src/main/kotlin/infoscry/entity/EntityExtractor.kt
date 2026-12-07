package infoscry.entity

import infoscry.ask.ContextPacker
import infoscry.glossary.GlossaryRules
import infoscry.llm.LlmCompletionClient
import infoscry.llm.LlmError
import infoscry.llm.LlmMessage
import infoscry.llm.LlmRequest
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json

/** What one unit is read with: its document's title, its locator label, the collection language and its text. */
data class ExtractionInput(val documentTitle: String?, val locatorLabel: String, val language: String, val text: String)

sealed interface ExtractionOutcome {
    /** The merged answer as stored ([answerJson]) and its validated claims. */
    data class Done(val answerJson: String, val answer: ValidatedAnswer) : ExtractionOutcome

    data class Failed(val code: String) : ExtractionOutcome
}

/**
 * Reads one text unit with an LLM and returns its validated claims.
 *
 * The unit's text is framed and escaped as untrusted data. A text larger than [maxInputBytes] (UTF-8 bytes, the same
 * conservative measure `RequestBudget` uses) is read in windows split at blank lines, each window starting with the
 * previous window's last paragraph; mentions found twice in an overlap are collapsed. Every failure becomes one of the
 * extraction codes and carries no text.
 */
class EntityExtractor(
    private val client: LlmCompletionClient,
    private val maxInputBytes: Int,
    private val maxOutputTokens: Int = DEFAULT_MAX_OUTPUT_TOKENS,
    private val timeout: Duration = 180.seconds,
) : AutoCloseable {
    init {
        require(maxInputBytes > 0) { "maxInputBytes must be positive" }
    }

    /** Releases the client's connections when it holds any; a run closes its extractor when it ends. */
    override fun close() {
        (client as? AutoCloseable)?.close()
    }

    suspend fun extract(input: ExtractionInput): ExtractionOutcome {
        val answers = mutableListOf<ExtractionAnswer>()
        for (window in windows(input.text)) {
            when (val result = call(input, window)) {
                is WindowResult.Answer -> answers += result.answer
                is WindowResult.Failure -> return ExtractionOutcome.Failed(result.code)
            }
        }
        val merged = merge(answers)
        return ExtractionOutcome.Done(JSON.encodeToString(ExtractionAnswer.serializer(), merged), ExtractionValidator.validate(merged, input.text))
    }

    private sealed interface WindowResult {
        data class Answer(val answer: ExtractionAnswer) : WindowResult
        data class Failure(val code: String) : WindowResult
    }

    private suspend fun call(input: ExtractionInput, window: String): WindowResult {
        val request = LlmRequest(
            messages = listOf(LlmMessage("system", systemPrompt(input.language)), LlmMessage("user", userMessage(input, window))),
            maxOutputTokens = maxOutputTokens,
        )
        val completion = try {
            withTimeoutOrNull(timeout) { client.complete(request) } ?: return WindowResult.Failure(TIMEOUT)
        } catch (_: io.ktor.client.plugins.HttpRequestTimeoutException) {
            // Checked first: a transport timeout is this unit's outcome, never the run's.
            return WindowResult.Failure(TIMEOUT)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: LlmError) {
            return WindowResult.Failure(codeOf(failure))
        } catch (_: java.io.IOException) {
            // The endpoint could not be reached or dropped the connection: the profile is not usable now.
            return WindowResult.Failure(PROFILE_UNAVAILABLE)
        }
        if (completion.truncated) return WindowResult.Failure(TRUNCATED)
        if (completion.text.isBlank()) return WindowResult.Failure(REFUSED)
        return try {
            WindowResult.Answer(unescape(ExtractionValidator.parse(completion.text)))
        } catch (_: ExtractionInvalidException) {
            WindowResult.Failure(ExtractionInvalidException.CODE)
        }
    }

    private fun codeOf(failure: LlmError): String = when (failure) {
        is LlmError.AuthenticationError, is LlmError.ProviderUnavailableError, is LlmError.RateLimitedError -> PROFILE_UNAVAILABLE
        is LlmError.MalformedResponseError, is LlmError.UnsupportedToolsError -> ExtractionInvalidException.CODE
    }

    private fun userMessage(input: ExtractionInput, window: String): String = buildString {
        input.documentTitle?.takeIf(String::isNotBlank)?.let { appendLine("Document: ${ContextPacker.escapeEvidence(it)}") }
        appendLine("<unit locator=\"${ContextPacker.escapeEvidence(input.locatorLabel).replace("\"", "&quot;")}\">")
        appendLine(ContextPacker.escapeEvidence(window))
        append("</unit>")
    }

    /** The text split into windows of at most [maxInputBytes], at blank lines, each repeating the previous last paragraph. */
    internal fun windows(text: String): List<String> {
        if (text.utf8() <= maxInputBytes) return listOf(text)
        val paragraphs = text.split(PARAGRAPH).filter(String::isNotBlank).flatMap(::splitLong)
        val windows = mutableListOf<String>()
        var start = 0
        while (start < paragraphs.size) {
            var end = start
            var size = paragraphs[start].utf8()
            while (end + 1 < paragraphs.size && size + 2 + paragraphs[end + 1].utf8() <= maxInputBytes) {
                end++
                size += 2 + paragraphs[end].utf8()
            }
            windows += paragraphs.subList(start, end + 1).joinToString("\n\n")
            if (end + 1 >= paragraphs.size) break
            // The next window repeats this one's last paragraph, unless that would make no progress.
            start = if (end > start) end else end + 1
        }
        return windows
    }

    /** A paragraph larger than a window, cut at whitespace so no window exceeds the limit. */
    private fun splitLong(paragraph: String): List<String> {
        if (paragraph.utf8() <= maxInputBytes) return listOf(paragraph)
        val pieces = mutableListOf<String>()
        val current = StringBuilder()
        for (word in paragraph.split(' ')) {
            val candidate = if (current.isEmpty()) word else "$current $word"
            if (candidate.utf8() > maxInputBytes && current.isNotEmpty()) {
                pieces += current.toString()
                current.setLength(0)
                current.append(word)
            } else {
                current.setLength(0)
                current.append(candidate)
            }
        }
        if (current.isNotEmpty()) pieces += current.toString()
        return pieces
    }

    private fun String.utf8(): Int = toByteArray(Charsets.UTF_8).size

    companion object {
        const val DEFAULT_MAX_OUTPUT_TOKENS = 8_000
        const val TRUNCATED = "ENTITY_EXTRACTION_TRUNCATED"
        const val REFUSED = "ENTITY_EXTRACTION_REFUSED"
        const val TIMEOUT = "ENTITY_EXTRACTION_TIMEOUT"
        const val PROFILE_UNAVAILABLE = "ENTITY_PROFILE_UNAVAILABLE"

        private val JSON = Json { encodeDefaults = false }
        private val PARAGRAPH = Regex("\\n\\s*\\n")

        private val PROMPT: String by lazy {
            EntityExtractor::class.java.classLoader.getResourceAsStream("entity/extraction-prompt.md")
                ?.use { it.readBytes().decodeToString() }
                ?: error("entity/extraction-prompt.md is missing from the classpath")
        }

        fun systemPrompt(language: String): String =
            PROMPT.replace("{{SCHEMA}}", ANSWER_JSON_SCHEMA).replace("{{LANGUAGE}}", language.ifBlank { "the unit's language" })

        /** Undoes the frame's escaping in what the model copied, so excerpts compare with the raw text. */
        private fun unescape(answer: ExtractionAnswer): ExtractionAnswer {
            fun String.raw() = replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&amp;", "&")
            return answer.copy(
                mentions = answer.mentions.map { it.copy(name = it.name.raw(), excerpt = it.excerpt.raw(), description = it.description?.raw()) },
                relations = answer.relations.map { it.copy(label = it.label.raw(), excerpt = it.excerpt.raw()) },
            )
        }

        /**
         * Concatenates window answers, collapsing a mention seen again (same type, key and excerpt) into its first
         * occurrence, and renumbers each window's relations and places onto the merged list.
         */
        internal fun merge(answers: List<ExtractionAnswer>): ExtractionAnswer {
            if (answers.size == 1) return answers.single()
            val mentions = mutableListOf<AnswerMention>()
            val relations = mutableListOf<AnswerRelation>()
            val seen = mutableMapOf<Triple<String, String, String>, Int>()
            for (answer in answers) {
                val positions = answer.mentions.map { mention ->
                    val identity = Triple(mention.type, GlossaryRules.key(mention.name), ExtractionValidator.normalize(mention.excerpt))
                    seen.getOrPut(identity) {
                        mentions += mention
                        mentions.size - 1
                    }
                }
                answer.mentions.forEachIndexed { index, mention ->
                    val merged = positions[index]
                    if (mention.place != null && mentions[merged] === mention) {
                        mentions[merged] = mention.copy(place = positions.getOrNull(mention.place) ?: -1)
                    }
                }
                answer.relations.forEach { relation ->
                    relations += relation.copy(
                        subject = positions.getOrNull(relation.subject) ?: -1,
                        obj = positions.getOrNull(relation.obj) ?: -1,
                    )
                }
            }
            return ExtractionAnswer(mentions, relations)
        }
    }
}
