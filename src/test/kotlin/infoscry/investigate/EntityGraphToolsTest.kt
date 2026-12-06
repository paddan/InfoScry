package infoscry.investigate

import infoscry.domain.CollectionId
import infoscry.domain.ContentUnitId
import infoscry.domain.Document
import infoscry.domain.DocumentId
import infoscry.domain.DocumentStatus
import infoscry.domain.ExtractionMethod
import infoscry.domain.SourceLocation
import infoscry.entity.ENTITY_SCHEMA_VERSION
import infoscry.entity.EntityReadService
import infoscry.entity.EntityType
import infoscry.entity.ValidMention
import infoscry.entity.ValidRelation
import infoscry.entity.ValidatedAnswer
import infoscry.extract.ContentUnitDraft
import infoscry.extract.ExtractionFingerprint
import infoscry.extract.ExtractionSettings
import infoscry.glossary.GlossaryRules
import infoscry.storage.CollectionStore
import infoscry.storage.ContentStore
import infoscry.storage.Database
import infoscry.storage.DocumentStore
import infoscry.storage.EntityReadStore
import infoscry.storage.EntityStore
import infoscry.storage.Instants
import infoscry.storage.SchemaMigrator
import infoscry.storage.UnitKey
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** The three entity tools Investigate gains: pointers into the collection that are never evidence themselves. */
class EntityGraphToolsTest {

    private lateinit var directory: Path
    private lateinit var database: Database
    private lateinit var content: ContentStore
    private lateinit var documents: DocumentStore
    private lateinit var entities: EntityStore
    private lateinit var read: EntityReadService
    private var collection = CollectionId("unset")
    private val fingerprint = ExtractionFingerprint.of(sha256 = "f".repeat(64), settings = ExtractionSettings(ocrLanguages = "eng"))

    @BeforeTest
    fun open() {
        directory = Files.createTempDirectory("infoscry-entity-tools")
        database = Database(directory.resolve("state.db"))
        SchemaMigrator(database).migrate()
        content = ContentStore(database)
        documents = DocumentStore(database)
        entities = EntityStore(database)
        read = EntityReadService(EntityReadStore(database), entities::hasDoneExtraction)
        collection = CollectionStore(database).create("Archive").id
    }

    @AfterTest
    fun close() {
        database.close()
        directory.toFile().deleteRecursively()
    }

    @Test
    fun `graph tools are absent without a done extraction`() {
        val before = tools().definitions.map { it.name }
        assertEquals(5, before.size)
        val document = document()
        commit(document, unit(document, 0, "Anna Berg met Per Ek."), person(0, "Anna Berg"))
        val after = tools().definitions.map { it.name }
        assertEquals(before + listOf("find_entities", "entity_profile", "entity_connections"), after)
        after.drop(5).forEach { name ->
            val description = tools().definitions.single { it.name == name }.description
            assertTrue(description.endsWith("Results point to units; read them with read_content_unit before citing."), description)
        }
    }

    @Test
    fun `entity_profile is bounded and carries unit ids`() {
        val document = document()
        val unitId = unit(document, 0, "Anna Berg wrote many letters.")
        val others = (1..30).map { person(it, "Person $it") }
        val relations = (1..30).map { ValidRelation(it - 1, 0, it, "wrote to", "Anna Berg wrote a long letter to Person $it ".repeat(4), null) }
        commit(document, unitId, person(0, "Anna Berg"), *others.toTypedArray(), relations = relations)
        val anna = scalar("SELECT entity_id FROM entity_mentions WHERE name = 'Anna Berg'")

        val result = assertIs<ToolResult.Success>(tools().execute("entity_profile", """{"entityId":"$anna","limit":50}"""))

        assertTrue(result.payloadJson.toByteArray(StandardCharsets.UTF_8).size <= 2_048, "${result.payloadJson.length}")
        val payload = Json.parseToJsonElement(result.payloadJson).jsonObject
        val lines = payload.getValue("lines").jsonArray
        assertTrue(lines.isNotEmpty())
        assertEquals(unitId.value, lines.first().jsonObject.getValue("contentUnitId").jsonPrimitive.content)
        assertEquals("UNREVIEWED", lines.first().jsonObject.getValue("status").jsonPrimitive.content)
        assertTrue(result.evidence.isEmpty())
    }

    @Test
    fun `a graph result supplies no evidence`() {
        val document = document()
        commit(document, unit(document, 0, "Anna Berg."), person(0, "Anna Berg"))
        val result = assertIs<ToolResult.Success>(tools().execute("find_entities", """{"name":"anna"}"""))
        assertTrue(result.payloadJson.contains("Anna Berg"), result.payloadJson)
        assertTrue(result.evidence.isEmpty())
        assertIs<ToolResult.Failure>(tools().execute("entity_profile", """{"entityId":"no-such-entity"}"""))
    }

    @Test
    fun `entity_connections finds a shared entity two steps away`() {
        val document = document()
        commit(document, unit(document, 0, "Anna Berg and Carl Ny."), person(0, "Anna Berg"), person(1, "Carl Ny"))
        commit(document, unit(document, 1, "Carl Ny and Per Ek."), person(0, "Carl Ny"), person(1, "Per Ek"))
        val anna = scalar("SELECT entity_id FROM entity_mentions WHERE name = 'Anna Berg'")
        val per = scalar("SELECT entity_id FROM entity_mentions WHERE name = 'Per Ek'")

        val result = assertIs<ToolResult.Success>(tools().execute("entity_connections", """{"entityId":"$anna","otherEntityId":"$per"}"""))

        val payload = Json.parseToJsonElement(result.payloadJson).jsonObject
        assertEquals(0, payload.getValue("sharedUnits").jsonArray.size)
        assertEquals(listOf("Carl Ny"), payload.getValue("via").jsonArray.map { it.jsonObject.getValue("name").jsonPrimitive.content })
        assertTrue(result.evidence.isEmpty())
    }

    // ---- helpers ----

    private fun tools() = InvestigationTools(
        collection,
        InvestigationSearch { _, _, _ -> error("not searched") },
        content,
        documents,
        entities = read,
    )

    private fun person(position: Int, name: String) =
        ValidMention(position, EntityType.PERSON, name, GlossaryRules.key(name), false, null, name, null, null)

    private fun commit(document: DocumentId, unit: ContentUnitId, vararg mentions: ValidMention, relations: List<ValidRelation> = emptyList()) {
        val text = content.readUnit(unit)!!.extractedText
        entities.commitUnit(
            UnitKey(collection, document, unit, EntityStore.sha256(text), ENTITY_SCHEMA_VERSION),
            "p", "m", "{\"${unit.value}\":1}", ValidatedAnswer(mentions.toList(), relations, 0),
        )
    }

    private fun document(): DocumentId {
        val document = Document(
            id = DocumentId.new(), collectionId = collection, sha256 = "f".repeat(64), mediaType = "text/plain",
            originalFilename = "letters.txt", sourcePath = "/letters.txt", sizeBytes = 100, status = DocumentStatus.COMPLETE,
            createdAt = Instants.now(), updatedAt = Instants.now(), title = "Letters", author = null, language = "en",
        )
        documents.insert(document)
        return document.id
    }

    private fun unit(document: DocumentId, ordinal: Int, text: String): ContentUnitId = content.commitExtractedUnit(
        documentId = document,
        fingerprint = fingerprint,
        key = "unit-$ordinal",
        ordinal = ordinal,
        draft = ContentUnitDraft(locator = SourceLocation.TextLines(ordinal + 1, ordinal + 1), extractedText = text, searchText = text, method = ExtractionMethod.DIRECT_TEXT),
        artifactRoot = directory.resolve("artifacts"),
    ).unit.id

    private fun scalar(query: String): String = database.read { connection ->
        connection.createStatement().use { it.executeQuery(query).use { rows -> rows.next(); rows.getString(1) } }
    }
}
