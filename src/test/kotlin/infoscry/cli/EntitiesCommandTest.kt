package infoscry.cli

import infoscry.domain.CollectionId
import infoscry.domain.Document
import infoscry.domain.DocumentId
import infoscry.domain.DocumentStatus
import infoscry.domain.ExtractionMethod
import infoscry.domain.SourceLocation
import infoscry.entity.ENTITY_SCHEMA_VERSION
import infoscry.entity.EntityType
import infoscry.entity.ValidMention
import infoscry.entity.ValidatedAnswer
import infoscry.extract.ContentUnitDraft
import infoscry.extract.ExtractionFingerprint
import infoscry.extract.ExtractionSettings
import infoscry.llm.LlmProfile
import infoscry.llm.LlmProvider
import infoscry.storage.EntityStore
import infoscry.storage.Instants
import infoscry.storage.UnitKey
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** `infoscry collection entities` as a real process. */
class EntitiesCommandTest {

    private lateinit var dataDir: Path
    private lateinit var server: CliTestServer
    private var collection = CollectionId("unset")

    @BeforeTest
    fun start() {
        dataDir = Files.createTempDirectory("infoscry-cli-entities")
        server = CliTestServer(dataDir)
        server.run("collection", "create", "Default")
        collection = server.context.collections.list().single { it.name == "Default" }.id
    }

    @AfterTest
    fun stop() {
        server.close()
        dataDir.toFile().deleteRecursively()
    }

    @Test
    fun `list prints names and counts`() {
        val (document, unit) = documentWithUnit("Anna Berg met Per Ek.")
        val mention = ValidMention(0, EntityType.PERSON, "Anna Berg", "anna berg", false, null, "Anna Berg", null, null)
        server.context.entityStore.commitUnit(
            UnitKey(collection, document, unit, EntityStore.sha256("Anna Berg met Per Ek."), ENTITY_SCHEMA_VERSION),
            "p", "m", "{}", ValidatedAnswer(listOf(mention), emptyList(), 0),
        )

        val listed = server.run("collection", "entities", "list", "Default", "--type", "PERSON")

        assertEquals(0, listed.exitCode, listed.stderr)
        assertEquals("Anna Berg\tPERSON\t1 mention\t1 document\t1 to review", listed.stdout.trim())
    }

    @Test
    fun `extract prints the job and waits`() {
        documentWithUnit("Anna Berg met Per Ek.")
        server.context.llm.create(
            LlmProfile(
                id = "entity-profile", name = "entities", provider = LlmProvider.OPENAI_COMPATIBLE, model = "fake", contextWindow = 32_000,
                maxOutputTokens = 4_000, inputPricePerMillion = 1.0, outputPricePerMillion = 2.0, cacheReadPricePerMillion = 0.0,
                enabled = true, endpoint = "http://127.0.0.1:1", apiKeyEnvironmentVariable = null,
            ),
        )

        val run = server.run("collection", "entities", "extract", "Default", "--profile", "entity-profile", "--max-units", "5", "--wait")

        assertTrue(run.stdout.contains("Started extraction job "), run.stdout + run.stderr)
        assertTrue(run.stdout.contains("up to 1 unit with entity-profile."), run.stdout)
        assertTrue(Regex("Extraction job \\S+ ended: (COMPLETE|FAILED)").containsMatchIn(run.stdout), run.stdout)
    }

    private fun documentWithUnit(text: String): Pair<DocumentId, infoscry.domain.ContentUnitId> {
        val document = Document(
            id = DocumentId.new(), collectionId = collection, sha256 = "f".repeat(64), mediaType = "text/plain",
            originalFilename = "letters.txt", sourcePath = "/letters.txt", sizeBytes = 100, status = DocumentStatus.COMPLETE,
            createdAt = Instants.now(), updatedAt = Instants.now(), title = "Letters", author = null, language = "en",
        )
        server.context.documents.insert(document)
        val unit = server.context.content.commitExtractedUnit(
            documentId = document.id,
            fingerprint = ExtractionFingerprint.of(sha256 = "f".repeat(64), settings = ExtractionSettings(ocrLanguages = "eng")),
            key = "unit-0",
            ordinal = 0,
            draft = ContentUnitDraft(locator = SourceLocation.TextLines(1, 1), extractedText = text, searchText = text, method = ExtractionMethod.DIRECT_TEXT),
            artifactRoot = dataDir.resolve("artifacts"),
        ).unit.id
        return document.id to unit
    }
}
