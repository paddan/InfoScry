package infoscry.jobs

import infoscry.AppContext
import infoscry.domain.CollectionId
import infoscry.domain.ContentUnit
import infoscry.domain.ContentUnitId
import infoscry.domain.Document
import infoscry.domain.DocumentId
import infoscry.domain.DocumentStatus
import infoscry.domain.Job
import infoscry.domain.JobState
import infoscry.domain.SourceLocation
import infoscry.entity.EntityExtractionJobPayload
import infoscry.entity.EntityExtractionService
import infoscry.entity.OntologyType
import infoscry.entity.OntologyProperty
import infoscry.entity.EntityExtractor
import infoscry.entity.EntityUnitSource
import infoscry.image.ImageIdentity
import infoscry.llm.LlmCompletion
import infoscry.llm.LlmCompletionClient
import infoscry.llm.LlmProfile
import infoscry.llm.LlmProvider
import infoscry.llm.LlmRequest
import infoscry.storage.EntityStore
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking

class EntityExtractionJobHandlerTest {

    private lateinit var dataDir: Path
    private val collection = CollectionId("c")

    @BeforeTest
    fun open() {
        dataDir = Files.createTempDirectory("infoscry-entity-job")
        AppContext.open(dataDir).use { context -> context.seedCollectionWithId("c", "C") }
    }

    @AfterTest
    fun remove() {
        dataDir.toFile().deleteRecursively()
    }

    /** Documents and their units, editable by a test between runs. */
    private class FakeSource : EntityUnitSource {
        val docs = linkedMapOf<DocumentId, Document>()
        val units = mutableMapOf<DocumentId, List<ContentUnit>>()
        val busy = mutableSetOf<DocumentId>()
        val gone = mutableSetOf<DocumentId>()
        override fun documents(collectionId: CollectionId) = docs.values.toList()
        override fun units(documentId: DocumentId) = units[documentId].orEmpty()
        override fun isBusy(documentId: DocumentId) = documentId in busy
        override fun exists(documentId: DocumentId) = documentId !in gone
    }

    /** Answers with Anna Berg for every unit; fails as told. */
    private class FakeClient(var failOnCall: Int = -1, var answer: () -> LlmCompletion = { ANNA }) : LlmCompletionClient, AutoCloseable {
        val calls = AtomicInteger()
        val closes = AtomicInteger()
        override fun close() {
            closes.incrementAndGet()
        }
        override suspend fun complete(request: LlmRequest): LlmCompletion {
            val call = calls.incrementAndGet()
            if (call == failOnCall) throw Killed()
            return answer()
        }
    }

    private class Killed : RuntimeException("the process died here")

    private inner class Harness(val context: AppContext, val source: FakeSource = FakeSource(), val client: FakeClient = FakeClient()) {
        val store = EntityStore(context.database)
        val profile: LlmProfile = context.llm.create(profile())
        val service = EntityExtractionService(
            collections = context.collectionService,
            jobs = context.jobs,
            mutations = context.mutations,
            store = store,
            source = source,
            profiles = { id -> context.llm.findById(id) },
            startRequests = context.startRequests,
            cancelJob = { id -> context.jobs.cancel(id) },
        )

        fun handler(afterUnit: () -> Unit = {}) = EntityExtractionJobHandler(
            service = { service },
            store = store,
            source = source,
            profiles = { id -> context.llm.findById(id) },
            language = { "sv" },
            extractorFor = { EntityExtractor(client, maxInputBytes = 10_000) },
            concurrency = 1,
        )

        fun document(id: String, vararg texts: String) {
            context.database.transaction { connection ->
                connection.createStatement().use {
                    it.executeUpdate(
                        "INSERT INTO documents (id, collection_id, sha256, media_type, original_filename, original_path, size_bytes, " +
                            "status, created_at, updated_at) VALUES ('$id', 'c', '$id', 'text/plain', '$id.txt', '/$id.txt', 1, " +
                            "'COMPLETE', '2026-12-06T00:00:00.000Z', '2026-12-06T00:00:00.000Z') ON CONFLICT DO NOTHING",
                    )
                }
            }
            val documentId = DocumentId(id)
            source.docs[documentId] = Document(
                id = documentId, collectionId = collection, sha256 = id, mediaType = "text/plain", originalFilename = "$id.txt",
                sourcePath = "/$id.txt", sizeBytes = 1, status = DocumentStatus.COMPLETE, title = null, author = null, language = null,
                errorCode = null, errorMessage = null, createdAt = "2026-12-06T00:00:00.000Z", updatedAt = "2026-12-06T00:00:00.000Z",
            )
            source.units[documentId] = texts.mapIndexed { index, text -> unit(id, index, text) }
        }

        fun payload(maxUnits: Int = 100, again: Boolean = false, documents: List<String>? = null) =
            EntityExtractionJobPayload(profile.id, documents, again, maxUnits)

        fun run(payload: EntityExtractionJobPayload = payload()): Job {
            val job = runBlocking { service.start(collection, payload) }
            context.jobs.claim(job.id)
            runCatching { runBlocking { handler().handle(checkNotNull(context.jobs.get(job.id)), JobStage(job.id, context.jobs, context.collections, context.mutations)) } }
                .onSuccess { context.jobs.complete(job.id) }
                .onFailure { context.jobs.fail(job.id, (it as? EntityExtractionFailedException)?.code ?: "JOB_FAILED", "failed") }
            return checkNotNull(context.jobs.get(job.id))
        }

        fun count(query: String): Int = context.database.read { connection ->
            connection.createStatement().use { it.executeQuery(query).use { rows -> rows.next(); rows.getInt(1) } }
        }
    }

    private fun unit(document: String, index: Int, text: String) = ContentUnit(
        id = ContentUnitId("$document-u$index"),
        documentId = DocumentId(document),
        ordinal = index,
        locator = SourceLocation.PdfPage(index + 1),
        extractedText = text,
        searchText = text,
    )

    private fun profile() = LlmProfile(
        id = "entity-profile", name = "entities", provider = LlmProvider.OPENAI_COMPATIBLE, model = "fake", contextWindow = 32_000,
        maxOutputTokens = 4_000, inputPricePerMillion = 1.0, outputPricePerMillion = 2.0, cacheReadPricePerMillion = 0.0,
        enabled = true, endpoint = "http://127.0.0.1:1", apiKeyEnvironmentVariable = null,
    )

    @Test
    fun `a run closes its model client, also when a unit throws`() = AppContext.open(dataDir).use { context ->
        val h = Harness(context)
        h.document("d1", "Anna Berg var där.")
        assertEquals(JobState.COMPLETE, h.run().state)
        assertEquals(1, h.client.closes.get())

        h.document("d2", "Per Ek var där.")
        h.client.failOnCall = 2
        h.run()
        assertEquals(2, h.client.closes.get(), "a run that died still let go of its connections")
    }

    @Test
    fun `a second run makes zero model calls`() = AppContext.open(dataDir).use { context ->
        val h = Harness(context)
        h.document("d1", "Anna Berg var där.", "Anna Berg igen.")

        assertEquals(JobState.COMPLETE, h.run().state)
        assertEquals(2, h.client.calls.get())
        assertEquals(JobState.COMPLETE, h.run().state)

        assertEquals(2, h.client.calls.get())
        assertEquals(2, h.count("SELECT count(*) FROM entity_mentions"))
    }

    @Test
    fun `ontology snapshot survives edit and stored properties survive restore`() = AppContext.open(dataDir).use { context ->
        val h = Harness(context)
        h.document("d1", "Car A weighs 15 kg.")
        val types = listOf(OntologyType("VEHICLE", "Registered vehicles", listOf(OntologyProperty("weight", "NUMBER", unit = "kg"))))
        val settings = h.store.setOntology(collection, types, h.store.ontology(collection).version)
        val job = runBlocking { h.service.start(collection, h.payload()) }
        h.store.setOntology(collection, emptyList(), settings.version)
        h.client.answer = { LlmCompletion("""{"mentions":[{"type":"VEHICLE","name":"Car A","excerpt":"Car A weighs 15 kg.","properties":{"weight":"15"}}],"relations":[]}""") }
        context.jobs.claim(job.id)
        runBlocking { h.handler().handle(job, JobStage(job.id, context.jobs, context.collections, context.mutations)) }
        context.jobs.complete(job.id)
        fun assertProperty() {
            assertEquals(1, h.count("SELECT count(*) FROM entity_mentions WHERE type='VEHICLE' AND properties->0->>'value'='15'"))
        }
        assertProperty()
        val vehicle = context.entityReadService.list(collection, null, null, false, 0, 10).rows.single()
        val profile = context.entityReadService.entity(collection, infoscry.entity.EntityId(vehicle.id), false)!!
        val line = profile.mentions.single().lines.single()
        assertEquals("Car A weighs 15 kg.", line.excerpt)
        assertEquals(listOf(infoscry.entity.ValidPropertyValue("weight", "NUMBER", "kg", "15")), line.properties)
        assertEquals(0, h.service.census(collection, h.profile.id, again = false).toRead)
        h.source.units[DocumentId("d1")] = listOf(unit("d1", 0, "Anna Berg"))
        h.client.answer = { ANNA }
        h.run()
        h.source.units[DocumentId("d1")] = listOf(unit("d1", 0, "Car A weighs 15 kg."))
        h.run()
        assertEquals(2, h.client.calls.get())
        assertProperty()
        h.run(h.payload(again = true))
        assertEquals(3, h.client.calls.get())
    }

    @Test
    fun `census counts current passages read with earlier definitions`() = AppContext.open(dataDir).use { context ->
        val h = Harness(context)
        h.document("d1", "Anna Berg")
        h.client.answer = { ANNA }
        h.run()
        assertEquals(0, h.service.census(collection, h.profile.id, again = false).earlierDefinitions)
        val types = listOf(OntologyType("VEHICLE", "Registered vehicles", emptyList()))
        h.store.setOntology(collection, types, h.store.ontology(collection).version)
        val census = h.service.census(collection, h.profile.id, again = false)
        assertEquals(0, census.toRead)
        assertEquals(1, census.current)
        assertEquals(1, census.earlierDefinitions)
        h.run(h.payload(again = true))
        assertEquals(0, h.service.census(collection, h.profile.id, again = false).earlierDefinitions)
    }

    @Test
    fun `a run interrupted after three units resumes at the fourth`() = AppContext.open(dataDir).use { context ->
        val h = Harness(context, client = FakeClient(failOnCall = 4))
        h.document("d1", "Anna Berg 1.", "Anna Berg 2.", "Anna Berg 3.", "Anna Berg 4.", "Anna Berg 5.")

        assertEquals(JobState.FAILED, h.run().state)
        assertEquals(3, h.count("SELECT count(*) FROM entity_extractions WHERE outcome = 'DONE'"))
        h.client.failOnCall = -1
        h.client.calls.set(0)
        assertEquals(JobState.COMPLETE, h.run().state)

        assertEquals(2, h.client.calls.get())
        assertEquals(5, h.count("SELECT count(*) FROM entity_extractions WHERE outcome = 'DONE'"))
    }

    @Test
    fun `interrupted extract again resumes within the approved cap`() = AppContext.open(dataDir).use { context ->
        val h = Harness(context, client = FakeClient(failOnCall = 2))
        h.document("d1", "Anna Berg 1.", "Anna Berg 2.", "Anna Berg 3.")
        val job = runBlocking { h.service.start(collection, h.payload(maxUnits = 2, again = true)) }
        context.jobs.claim(job.id)
        val stage = JobStage(job.id, context.jobs, context.collections, context.mutations)
        kotlin.test.assertFails { runBlocking { h.handler().handle(job, stage) } }
        assertEquals(1, h.count("SELECT count(*) FROM entity_extractions"))
        h.client.calls.set(0)
        h.client.failOnCall = -1
        runBlocking { h.handler().handle(job, stage) }
        assertEquals(1, h.client.calls.get())
        assertEquals(2, h.count("SELECT count(*) FROM entity_extractions"))
    }

    @Test
    fun `two concurrent starts return the same job`() = AppContext.open(dataDir).use { context ->
        val h = Harness(context)
        val jobs = runBlocking { (1..2).map { async { h.service.start(collection, h.payload()) } }.awaitAll() }
        assertEquals(1, jobs.map { it.id }.toSet().size)
    }

    @Test
    fun `a repeated request id returns the same job`() = AppContext.open(dataDir).use { context ->
        val h = Harness(context)
        val first = runBlocking { h.service.start(collection, h.payload(documents = listOf("d1")), requestId = "entities:job-1") }
        context.jobs.claim(first.id)
        context.jobs.complete(first.id)
        val second = runBlocking { h.service.start(collection, h.payload(documents = listOf("d1")), requestId = "entities:job-1") }
        assertEquals(first.id, second.id)
    }

    @Test
    fun `maxUnits caps model calls`() = AppContext.open(dataDir).use { context ->
        val h = Harness(context)
        h.document("d1", "Anna Berg 1.", "Anna Berg 2.", "Anna Berg 3.")
        val job = h.run(h.payload(maxUnits = 2))
        assertEquals(2, h.client.calls.get())
        assertTrue(job.currentItem!!.contains("1 unit skipped"), job.currentItem)
    }

    @Test
    fun `a unit failed twice is skipped unless again`() = AppContext.open(dataDir).use { context ->
        val h = Harness(context, client = FakeClient(answer = { LlmCompletion("not json") }))
        h.document("d1", "Anna Berg var där.")
        h.run()
        h.run()
        assertEquals(2, h.client.calls.get())
        h.run()
        assertEquals(2, h.client.calls.get())
        assertEquals(1, h.service.census(collection, h.profile.id, again = false).skipped[EntityExtractionService.SKIP_FAILED_TWICE])
        h.run(h.payload(again = true))
        assertEquals(3, h.client.calls.get())
    }

    @Test
    fun `a busy document is skipped and counted`() = AppContext.open(dataDir).use { context ->
        val h = Harness(context)
        h.document("d1", "Anna Berg var där.")
        h.document("d2", "Anna Berg var där.")
        h.source.busy += DocumentId("d2")
        val job = h.run()
        assertEquals(1, h.client.calls.get())
        assertTrue(job.currentItem!!.contains("1 unit skipped"), job.currentItem)
    }

    @Test
    fun `a document deleted before commit is skipped and the run completes`() = AppContext.open(dataDir).use { context ->
        val h = Harness(context)
        h.document("d1", "Anna Berg var där.")
        h.client.answer = {
            h.source.gone += DocumentId("d1")
            ANNA
        }
        val job = h.run()
        assertEquals(JobState.COMPLETE, job.state)
        assertEquals(0, h.count("SELECT count(*) FROM entity_mentions"))
    }

    @Test
    fun `image units are never sent`() = AppContext.open(dataDir).use { context ->
        val h = Harness(context)
        h.document("d1", "Anna Berg var där.")
        val image = unit("d1", 0, "Anna Berg caption").copy(id = ContentUnitId("img"), ordinal = ImageIdentity.ORDINAL_BASE + 5)
        h.source.units[DocumentId("d1")] = h.source.units.getValue(DocumentId("d1")) + image
        h.run()
        assertEquals(1, h.client.calls.get())
    }

    @Test
    fun `a restore to text with a DONE extraction makes no call and re-commits its claims`() = AppContext.open(dataDir).use { context ->
        val h = Harness(context)
        h.document("d1", "Anna Berg var där.")
        h.run()
        h.source.units[DocumentId("d1")] = listOf(unit("d1", 0, "Per Ek var där."))
        h.client.answer = { LlmCompletion("""{"mentions":[{"type":"PERSON","name":"Per Ek","excerpt":"Per Ek"}],"relations":[]}""") }
        h.run()
        assertEquals(2, h.client.calls.get())
        assertEquals(0, h.count("SELECT count(*) FROM entity_mentions WHERE name = 'Anna Berg'"))

        h.source.units[DocumentId("d1")] = listOf(unit("d1", 0, "Anna Berg var där."))
        h.run()

        assertEquals(2, h.client.calls.get())
        assertEquals(1, h.count("SELECT count(*) FROM entity_mentions WHERE name = 'Anna Berg' AND status = 'UNREVIEWED'"))
        assertEquals(0, h.count("SELECT count(*) FROM entity_mentions WHERE name = 'Per Ek'"))
    }

    private companion object {
        val ANNA = LlmCompletion("""{"mentions":[{"type":"PERSON","name":"Anna Berg","excerpt":"Anna Berg"}],"relations":[]}""")
    }
}
