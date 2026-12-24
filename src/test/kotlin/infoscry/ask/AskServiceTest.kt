package infoscry.ask

import infoscry.llm.defaultTestPrompt

import infoscry.domain.CollectionId
import infoscry.domain.ContentUnitId
import infoscry.domain.DocumentId
import infoscry.domain.SourceLocation
import infoscry.llm.LlmCompletion
import infoscry.llm.LlmCompletionClient
import infoscry.llm.LlmEvent
import infoscry.llm.LlmProfile
import infoscry.llm.LlmProvider
import infoscry.llm.LlmRequest
import infoscry.llm.LlmStreamingClient
import infoscry.llm.PromptService
import infoscry.llm.TokenUsage
import infoscry.llm.LlmError
import infoscry.search.SearchFilters
import infoscry.search.SearchHit
import infoscry.search.SearchMode
import infoscry.search.SearchOutcome
import infoscry.storage.Database
import infoscry.storage.LlmProfileStore
import infoscry.storage.SchemaMigrator
import java.nio.file.Files
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class AskServiceTest {
    private val directory = Files.createTempDirectory("infoscry-ask-service")
    private val database = Database(directory.resolve("state.db"))
    private val store = LlmProfileStore(database)

    init { SchemaMigrator(database).migrate() }

    @AfterTest
    fun close() {
        database.close()
        directory.toFile().deleteRecursively()
    }

    @Test
    fun `streams initial answer then makes one non-streaming correction and persists both call snapshots`() = runBlocking {
        val search = CapturedSearch(listOf(hit()))
        val provider = ScriptedProvider(
            streamed = listOf(LlmEvent.TextDelta("initial [S999]"), LlmEvent.Usage(TokenUsage(11, 13, 17))),
            completion = LlmCompletion("corrected [S1]", TokenUsage(19, 23, 29)),
        )
        val saved = mutableListOf<SavedAsk>()
        val service = service(search, provider) { request, answer, evidence, initialUsage, initialCitations, retrievalSnapshot, correction ->
            saved += SavedAsk(request, answer, evidence, initialUsage, initialCitations, retrievalSnapshot, correction)
            "conversation-id"
        }

        val events = service.ask(request()).toList()

        assertEquals(listOf("question"), search.questions)
        assertEquals(1, provider.streamRequests.size)
        assertEquals(1, provider.completionRequests.size)
        assertEquals("initial [S999]", provider.completionRequests.single().messages.last().content.substringAfterLast("Answer to correct:\n"))
        assertTrue(provider.completionRequests.single().messages.first().content.contains("S1"))
        assertEquals("user", provider.completionRequests.single().messages.last().role)
        assertEquals("corrected [S1]", assertIs<AskEvent.Done>(events.last()).answer)
        assertEquals(listOf(AskEvent.Citation("S1", true)), events.filterIsInstance<AskEvent.Citation>())
        assertEquals(1, saved.size)
        assertEquals("{\"mode\":\"HYBRID\",\"topHits\":30,\"maxEvidence\":12}", saved.single().retrievalSnapshot)
        assertEquals(TokenUsage(11, 13, 17), saved.single().initialUsage)
        assertEquals(listOf("S999"), saved.single().initialCitations.invalid)
        assertEquals("corrected [S1]", saved.single().correction?.answer)
        assertEquals(TokenUsage(19, 23, 29), saved.single().correction?.usage)
        assertEquals(listOf("S1"), saved.single().correction?.citations?.valid)
    }

    @Test
    fun `an answer cut off at the output limit is shown and saved as cut off`() = runBlocking {
        val note = infoscry.llm.TruncatedAnswer.NOTE
        listOf(
            ScriptedProvider(listOf(LlmEvent.TextDelta("half [S1]"), LlmEvent.Truncated, LlmEvent.Completed), LlmCompletion("unused")) to "half [S1]$note",
            ScriptedProvider(listOf(LlmEvent.TextDelta("half [S9]"), LlmEvent.Truncated, LlmEvent.Completed), LlmCompletion("half [S1]")) to "half [S1]$note",
            ScriptedProvider(listOf(LlmEvent.TextDelta("whole [S9]"), LlmEvent.Completed), LlmCompletion("who", truncated = true)) to "who$note",
        ).forEach { (provider, expected) ->
            var saved: String? = null
            val service = service(CapturedSearch(listOf(hit())), provider) { _, answer, _, _, _, _, _ -> saved = answer; "id" }

            val events = service.ask(request()).toList()

            assertEquals(expected, assertIs<AskEvent.Done>(events.last()).answer)
            assertEquals(expected, saved)
        }
    }

    @Test
    fun `blank question makes no search provider or persistence call`() = runBlocking {
        val provider = ScriptedProvider(listOf(LlmEvent.TextDelta("unused")), LlmCompletion("unused"))
        val service = service(CapturedSearch(listOf(hit())), provider) { _, _, _, _, _, _, _ -> error("must not persist") }

        val events = service.ask(AskRequest(CollectionId("collection"), "   ", profile(), prompt = defaultTestPrompt())).toList()

        assertEquals("INVALID_REQUEST", assertIs<AskEvent.Error>(events.single()).code)
        assertTrue(provider.streamRequests.isEmpty())
    }

    @Test
    fun `a switched-off profile is refused where the answer would be dispatched`() = runBlocking {
        // The route and the CLI check this before they reach the service; a caller that arrives here directly
        // must not be able to send the question through a profile nobody has enabled.
        val provider = ScriptedProvider(listOf(LlmEvent.TextDelta("unused")), LlmCompletion("unused"))
        val service = service(CapturedSearch(listOf(hit())), provider) { _, _, _, _, _, _, _ -> error("must not persist") }

        val events = service.ask(
            AskRequest(CollectionId("collection"), "a question", profile().copy(enabled = false), prompt = defaultTestPrompt()),
        ).toList()

        val refusal = assertIs<AskEvent.Error>(events.single())
        assertEquals("INVALID_REQUEST", refusal.code)
        assertTrue(refusal.message.contains("disabled"), refusal.message)
        assertTrue(provider.streamRequests.isEmpty(), "nothing may be dispatched")
        assertTrue(provider.completionRequests.isEmpty(), "not even the correction call")
    }

    @Test
    fun `multiple invalid ids trigger exactly one correction and unknown markers are reported invalid`() = runBlocking {
        val provider = ScriptedProvider(
            streamed = listOf(LlmEvent.TextDelta("first [S998] second [S999]")),
            completion = LlmCompletion("corrected [S1] still [S777]", TokenUsage(1, 2, 0)),
        )
        var saved: SavedAsk? = null
        val service = service(CapturedSearch(listOf(hit())), provider) { request, answer, evidence, initialUsage, initialCitations, retrievalSnapshot, correction ->
            saved = SavedAsk(request, answer, evidence, initialUsage, initialCitations, retrievalSnapshot, correction)
            "conversation-id"
        }

        val events = service.ask(request()).toList()

        assertEquals(1, provider.completionRequests.size)
        assertEquals("corrected [S1] still [S777]", assertIs<AskEvent.Done>(events.last()).answer)
        val snapshot = requireNotNull(saved)
        assertEquals(listOf("S1"), snapshot.correction?.citations?.valid)
        assertEquals(listOf("S777"), snapshot.correction?.citations?.invalid)
        assertEquals(
            listOf(AskEvent.Citation("S1", true), AskEvent.Citation("S777", false)),
            events.filterIsInstance<AskEvent.Citation>(),
        )
    }

    @Test
    fun `a provider failure maps to a typed error and is not persisted`() = runBlocking {
        val service = service(CapturedSearch(listOf(hit())), FailingProvider) { _, _, _, _, _, _, _ -> error("must not persist") }

        val events = service.ask(request()).toList()

        assertEquals(
            AskEvent.Error("LLM_REQUEST_FAILED", "the configured model could not answer the question: down"),
            events.single(),
        )
    }

    @Test
    fun `initial budget overflow makes no streaming or correction calls`() = runBlocking {
        val provider = ScriptedProvider(listOf(LlmEvent.TextDelta("unused")), LlmCompletion("unused"))
        val service = service(CapturedSearch(listOf(hit())), provider) { _, _, _, _, _, _, _ -> error("must not persist") }

        val events = service.ask(request(profile = profile(contextWindow = 1))).toList()

        assertEquals(listOf(AskEvent.Error("CONTEXT_BUDGET_EXCEEDED", "the request is too large for the configured model")), events)
        assertTrue(provider.streamRequests.isEmpty())
        assertTrue(provider.completionRequests.isEmpty())
    }

    @Test
    fun `a correction that does not fit the budget keeps and saves the answer already given`() = runBlocking {
        val provider = ScriptedProvider(
            streamed = listOf(LlmEvent.TextDelta("x".repeat(8_000) + " [S999]"), LlmEvent.Usage(TokenUsage(1, 1))),
            completion = LlmCompletion("unused"),
        )
        val saved = mutableListOf<SavedAsk>()

        val events = service(CapturedSearch(listOf(hit())), provider, saving(saved)).ask(request(profile = profile(contextWindow = 3_000))).toList()

        assertEquals(1, provider.streamRequests.size)
        assertTrue(provider.completionRequests.isEmpty())
        assertKeptAnswer("x".repeat(8_000) + " [S999]", events, saved)
    }

    @Test
    fun `a correction call that fails keeps and saves the answer already given`() = runBlocking {
        listOf(infoscry.llm.LlmError.RateLimitedError("slow down", statusCode = 429), java.io.IOException("reset")).forEach { failure ->
            val provider = object : AskProvider {
                override fun stream(request: LlmRequest): Flow<LlmEvent> =
                    flowOf(LlmEvent.TextDelta("initial [S999]"), LlmEvent.Usage(TokenUsage(1, 1)), LlmEvent.Completed)
                override suspend fun complete(request: LlmRequest): LlmCompletion = throw failure
            }
            val saved = mutableListOf<SavedAsk>()

            val events = service(CapturedSearch(listOf(hit())), provider, saving(saved)).ask(request()).toList()

            assertKeptAnswer("initial [S999]", events, saved)
        }
    }

    @Test
    fun `an empty correction keeps the answer already given and still counts what it cost`() = runBlocking {
        val provider = ScriptedProvider(
            streamed = listOf(LlmEvent.TextDelta("initial [S999]"), LlmEvent.Usage(TokenUsage(1, 1))),
            completion = LlmCompletion("  \n", TokenUsage(19, 23)),
        )
        val saved = mutableListOf<SavedAsk>()

        val events = service(CapturedSearch(listOf(hit())), provider, saving(saved)).ask(request()).toList()

        assertEquals("initial [S999]", assertIs<AskEvent.Done>(events.last()).answer)
        assertEquals("initial [S999]", saved.single().correction?.answer)
        assertEquals(TokenUsage(19, 23), saved.single().correction?.usage)
    }

    @Test
    fun `a cancelled correction is a cancellation, not a kept answer`() = runBlocking<Unit> {
        val provider = object : AskProvider {
            override fun stream(request: LlmRequest): Flow<LlmEvent> = flowOf(LlmEvent.TextDelta("initial [S999]"), LlmEvent.Completed)
            override suspend fun complete(request: LlmRequest): LlmCompletion = throw kotlinx.coroutines.CancellationException("stopped")
        }
        val service = service(CapturedSearch(listOf(hit())), provider) { _, _, _, _, _, _, _ -> error("must not persist") }

        kotlin.test.assertFailsWith<kotlinx.coroutines.CancellationException> { service.ask(request()).toList() }
    }

    @Test
    fun `a search that is unavailable answers with its own code and remedy`() = runBlocking {
        val provider = ScriptedProvider(listOf(LlmEvent.TextDelta("unused")), LlmCompletion("unused"))
        val search = AskSearch { _, _, _ -> throw infoscry.search.SearchUnavailableException("INDEX_REBUILD_REQUIRED", "rebuild the index") }

        val events = service(search, provider) { _, _, _, _, _, _, _ -> error("must not persist") }.ask(request()).toList()

        assertEquals(listOf<AskEvent>(AskEvent.Error("INDEX_REBUILD_REQUIRED", "rebuild the index")), events)
    }

    @Test
    fun `a failure is logged by its type, without the question or the message`() = runBlocking {
        val provider = ScriptedProvider(listOf(LlmEvent.TextDelta("unused")), LlmCompletion("unused"))
        val search = AskSearch { question, _, _ -> error("could not search for $question") }
        val logger = org.slf4j.LoggerFactory.getLogger(AskService::class.java) as ch.qos.logback.classic.Logger
        val records = ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>().apply { start() }
        logger.addAppender(records)
        try {
            val events = service(search, provider) { _, _, _, _, _, _, _ -> error("must not persist") }
                .ask(request().copy(question = "vem betalade")).toList()
            assertEquals("ASK_FAILED", assertIs<AskEvent.Error>(events.single()).code)
        } finally {
            logger.detachAppender(records)
        }

        val record = records.list.single()
        assertEquals("IllegalStateException", record.keyValuePairs.single { it.key == "error_type" }.value)
        assertTrue(record.throwableProxy == null && "betalade" !in record.formattedMessage + record.keyValuePairs)
    }

    private fun saving(saved: MutableList<SavedAsk>) =
        AskPersistence { request, answer, evidence, initialUsage, initialCitations, retrievalSnapshot, correction ->
            saved += SavedAsk(request, answer, evidence, initialUsage, initialCitations, retrievalSnapshot, correction)
            "conversation-id"
        }

    /** The streamed answer is what the caller ends with and what is stored, with its invalid citation marked. */
    private fun assertKeptAnswer(answer: String, events: List<AskEvent>, saved: List<SavedAsk>) {
        assertEquals(answer, assertIs<AskEvent.Done>(events.last()).answer)
        assertEquals(listOf(AskEvent.Citation("S999", false)), events.filterIsInstance<AskEvent.Citation>())
        assertEquals(answer, saved.single().answer)
        assertEquals(null, saved.single().correction)
    }

    @Test
    fun `the evidence text the session renders is what the model is sent and what is saved`() = runBlocking {
        val provider = ScriptedProvider(
            streamed = listOf(LlmEvent.TextDelta("answer [S1]"), LlmEvent.Usage(TokenUsage(1, 1))),
            completion = LlmCompletion("unused"),
        )
        val service = AskService(
            CapturedSearch(listOf(hit())), PromptService(), client = { provider },
            persistence = { _, _, _, _, _, _, _ -> "conversation-id" },
            evidenceSession = { _ -> { _ -> "| rendered | table |" } },
        )

        val events = service.ask(request()).toList()

        val sent = provider.streamRequests.single().messages.last().content
        assertTrue(sent.contains("| rendered | table |"), "the request carries the rendered text")
        assertTrue(!sent.contains("\nevidence\n"), "the raw hit text is not sent")
        assertEquals("| rendered | table |", assertIs<AskEvent.Done>(events.last()).evidence.single().text)
    }

    @Test
    fun `the glossary groups the question names are in the request sent`() = runBlocking {
        val provider = ScriptedProvider(
            streamed = listOf(LlmEvent.TextDelta("answer [S1]"), LlmEvent.Usage(TokenUsage(1, 1))),
            completion = LlmCompletion("unused"),
        )
        val group = infoscry.glossary.GlossaryGroup(
            "g1", CollectionId("collection"),
            infoscry.glossary.GlossaryRules.normalize(listOf(infoscry.glossary.GlossaryTermInput("Sthlm"), infoscry.glossary.GlossaryTermInput("Stockholm"))),
            "t", "t",
        )
        val service = AskService(
            CapturedSearch(listOf(hit())), PromptService(), client = { provider },
            persistence = { _, _, _, _, _, _, _ -> "conversation-id" },
            glossary = { id -> infoscry.glossary.Glossary(id, listOf(group)) },
        )

        service.ask(request().copy(question = "Vad hände i Sthlm?")).toList()

        assertTrue(provider.streamRequests.single().messages.first().content.contains("- Sthlm = Stockholm"))
    }

    @Test
    fun `a glossary that cannot be read still answers`() = runBlocking {
        val provider = ScriptedProvider(
            streamed = listOf(LlmEvent.TextDelta("answer [S1]"), LlmEvent.Usage(TokenUsage(1, 1))),
            completion = LlmCompletion("unused"),
        )
        val service = AskService(
            CapturedSearch(listOf(hit())), PromptService(), client = { provider },
            persistence = { _, _, _, _, _, _, _ -> "conversation-id" },
            glossary = { error("database is locked") },
        )

        val events = service.ask(request()).toList()

        assertIs<AskEvent.Done>(events.last())
        assertTrue(!provider.streamRequests.single().messages.first().content.contains("Glossary"))
    }

    private fun service(search: AskSearch, provider: AskProvider, persistence: AskPersistence): AskService =
        AskService(search, PromptService(), client = { provider }, persistence = persistence)

    private fun request(profile: LlmProfile = profile()) = AskRequest(CollectionId("collection"), "question", profile, prompt = defaultTestPrompt())

    private fun profile(contextWindow: Int = 10_000) = LlmProfile(
        id = "profile", name = "test", provider = LlmProvider.OPENAI_COMPATIBLE, model = "model",
        contextWindow = contextWindow, maxOutputTokens = 20,
        inputPricePerMillion = 2.0, outputPricePerMillion = 3.0, cacheReadPricePerMillion = 4.0,
        enabled = true,
    )

    private fun hit() = SearchHit(
        collectionId = CollectionId("collection"), documentId = DocumentId("document"), unitId = ContentUnitId("unit"),
        chunkOrdinal = 0, text = "evidence", highlighted = null, locator = SourceLocation.TextLines(1, 1),
        locatorLabel = "lines 1", matchedBy = setOf(SearchMode.HYBRID),
    )

    private data class SavedAsk(
        val request: AskRequest, val answer: String, val evidence: List<Evidence>, val initialUsage: TokenUsage,
        val initialCitations: CitationValidation, val retrievalSnapshot: String, val correction: CorrectionSnapshot?,
    )

    private class CapturedSearch(private val hits: List<SearchHit>) : AskSearch {
        val questions = mutableListOf<String>()
        override fun search(question: String, mode: SearchMode, filters: SearchFilters): SearchOutcome {
            questions += question
            assertEquals(SearchMode.HYBRID, mode)
            assertEquals(CollectionId("collection"), filters.collectionId)
            return SearchOutcome(hits, 0)
        }
    }

    private interface AskProvider : LlmStreamingClient, LlmCompletionClient

    private class ScriptedProvider(
        private val streamed: List<LlmEvent>, private val completion: LlmCompletion,
    ) : AskProvider {
        val streamRequests = mutableListOf<LlmRequest>()
        val completionRequests = mutableListOf<LlmRequest>()

        override fun stream(request: LlmRequest): Flow<LlmEvent> {
            streamRequests += request
            return flowOf(*streamed.toTypedArray())
        }

        override suspend fun complete(request: LlmRequest): LlmCompletion {
            completionRequests += request
            return completion
        }
    }

    private object FailingProvider : AskProvider {
        override fun stream(request: LlmRequest): Flow<LlmEvent> =
            kotlinx.coroutines.flow.flow { throw infoscry.llm.LlmError.ProviderUnavailableError("down") }

        override suspend fun complete(request: LlmRequest): LlmCompletion = error("must not correct")
    }
}
