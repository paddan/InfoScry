package infoscry.entity

import infoscry.domain.CollectionId
import infoscry.domain.ContentUnitId
import infoscry.domain.DocumentId
import infoscry.glossary.GlossaryRules
import infoscry.storage.CollectionStore
import infoscry.storage.Database
import infoscry.storage.EntityReadStore
import infoscry.storage.EntityReviewStore
import infoscry.storage.EntityStore
import infoscry.storage.SchemaMigrator
import infoscry.storage.UnitKey
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDate
import java.time.LocalTime
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EntityReadServiceTest {

    private lateinit var directory: Path
    private lateinit var database: Database
    private lateinit var store: EntityStore
    private lateinit var read: EntityReadService
    private var collectionId = CollectionId("unset")

    @BeforeTest
    fun open() {
        directory = Files.createTempDirectory("infoscry-entity-read")
        database = Database(directory.resolve("state.db"))
        SchemaMigrator(database).migrate()
        store = EntityStore(database)
        read = EntityReadService(EntityReadStore(database))
        collectionId = CollectionStore(database).create("Acme").id
        listOf("d1", "d2").forEach(::document)
    }

    @AfterTest
    fun close() {
        database.close()
        directory.toFile().deleteRecursively()
    }

    private fun person(position: Int, name: String) =
        ValidMention(position, EntityType.PERSON, name, GlossaryRules.key(name), false, null, name, null, null)

    private fun event(position: Int, name: String, date: LocalDate?, clock: LocalTime? = null) = ValidMention(
        position, EntityType.EVENT, name, GlossaryRules.key(name), false, null, name,
        date?.let { ClaimTime("t", it, it, TimePrecision.DAY, clock, null) } ?: ClaimTime("someday", null, null, TimePrecision.UNKNOWN, null, null),
        null,
    )

    private fun commit(document: String, unit: String, hash: String, vararg mentions: ValidMention, relations: List<ValidRelation> = emptyList()) =
        store.commitUnit(
            UnitKey(collectionId, DocumentId(document), ContentUnitId(unit), hash, ENTITY_SCHEMA_VERSION),
            "p", "m", "{\"$unit$hash\":1}", ValidatedAnswer(mentions.toList(), relations, 0),
        )

    private fun entityOf(name: String) = scalar("SELECT entity_id FROM entity_mentions WHERE name = '$name' LIMIT 1")

    @Test
    fun `timeline orders by date then clock with undated last`() {
        commit(
            "d1", "u1", hash("x"),
            person(0, "Anna Berg"), event(1, "Meeting", LocalDate.of(1986, 3, 1)), event(2, "Call", LocalDate.of(1986, 2, 28), LocalTime.of(23, 20)),
            event(3, "Lunch", LocalDate.of(1986, 2, 28), LocalTime.of(12, 0)), event(4, "Rumour", null),
            relations = listOf(
                ValidRelation(0, 0, 1, "attended", "Meeting", null), ValidRelation(1, 0, 2, "made", "Call", null),
                ValidRelation(2, 0, 3, "ate", "Lunch", null), ValidRelation(3, 0, 4, "heard", "Rumour", null),
            ),
        )
        val profile = read.entity(collectionId, EntityId(entityOf("Anna Berg")), reviewedOnly = false)!!
        assertEquals(listOf("Lunch", "Call", "Meeting", "Rumour"), profile.timeline.map { it.otherName })
    }

    @Test
    fun `reviewed only hides unreviewed`() {
        commit("d1", "u1", hash("x"), person(0, "Anna Berg"))
        commit("d2", "u2", hash("x"), person(0, "Per Ek"))
        sql("UPDATE entity_mentions SET status = 'CONFIRMED' WHERE name = 'Per Ek'")
        assertEquals(listOf("Per Ek"), read.list(collectionId, null, null, reviewedOnly = true, 0, 50).rows.map { it.displayName })
        assertEquals(2, read.list(collectionId, null, null, reviewedOnly = false, 0, 50).rows.size)
    }

    @Test
    fun `rejected and outdated never appear`() {
        commit("d1", "u1", hash("x"), person(0, "Anna Berg"), person(1, "Per Ek"), person(2, "Eva Ny"))
        sql("UPDATE entity_mentions SET status = 'REJECTED' WHERE name = 'Per Ek'")
        sql("UPDATE entity_mentions SET status = 'OUTDATED' WHERE name = 'Eva Ny'")
        assertEquals(listOf("Anna Berg"), read.list(collectionId, null, null, false, 0, 50).rows.map { it.displayName })
        assertNull(read.entity(collectionId, EntityId(entityOf("Per Ek")), false)?.mentions?.flatMap { it.lines }?.firstOrNull())
    }

    @Test
    fun `a merged id resolves to the survivor and a gone entity answers ENTITY_GONE`() {
        commit("d1", "u1", hash("x"), person(0, "Anna Berg"))
        commit("d2", "u2", hash("x"), person(0, "Anna Berg"))
        val before = rows("SELECT DISTINCT entity_id FROM entity_mentions")
        EntityReviewStore(database).acceptAllForName(collectionId, EntityType.PERSON, "anna berg")
        val survivor = entityOf("Anna Berg")
        before.forEach { assertEquals(survivor, read.entity(collectionId, EntityId(it), false)!!.id) }
        assertEquals(2, read.entity(collectionId, EntityId(survivor), false)!!.documentCount)

        store.retireUnit(collectionId, ContentUnitId("u1"))
        store.retireUnit(collectionId, ContentUnitId("u2"))
        assertFailsWith<EntityGoneException> { read.entity(collectionId, EntityId(survivor), false) }
        assertNull(read.entity(collectionId, EntityId("never-existed"), false))
    }

    @Test
    fun `a line from changed text is marked and names its revision`() {
        sql("INSERT INTO document_revisions (id, document_id, state, provenance, created_at) VALUES ('r1', 'd1', 'SUPERSEDED', 'IMPORT', '2026-12-06T00:00:00.000Z')")
        sql(
            "INSERT INTO page_text_revisions (revision_id, ordinal, unit_id, locator, extracted_text, search_text, approval, created_at) " +
                "VALUES ('r1', 0, 'u1', '{\"type\":\"pdf_page\",\"page\":1}', 'Anna Berg old', 'Anna Berg old', 'APPROVED', '2026-12-06T00:00:00.000Z')",
        )
        commit("d1", "u1", EntityStore.sha256("Anna Berg old"), person(0, "Anna Berg"))
        val line = read.entity(collectionId, EntityId(entityOf("Anna Berg")), false)!!.mentions.single().lines.single()
        assertTrue(line.textChanged)
        assertEquals("r1", line.revisionId)
    }

    @Test
    fun `co-occurrence counts the same unit only`() {
        commit("d1", "u1", hash("x"), person(0, "Anna Berg"), person(1, "Per Ek"))
        commit("d1", "u2", hash("y"), person(0, "Eva Ny"))
        val profile = read.entity(collectionId, EntityId(entityOf("Anna Berg")), false)!!
        assertEquals(listOf("Per Ek"), profile.coOccurring.map { it.name })
    }

    // ---- helpers ----

    private fun hash(seed: String) = EntityStore.sha256(seed)

    private fun document(id: String) = sql(
        "INSERT INTO documents (id, collection_id, sha256, media_type, original_filename, original_path, size_bytes, status, created_at, updated_at) " +
            "VALUES ('$id', '${collectionId.value}', '$id', 'text/plain', '$id.txt', '/$id.txt', 1, 'COMPLETE', '2026-12-06T00:00:00.000Z', '2026-12-06T00:00:00.000Z')",
    )

    private fun sql(statement: String) {
        database.transaction { connection -> connection.createStatement().use { it.executeUpdate(statement) } }
    }

    private fun rows(query: String): List<String> = database.read { connection ->
        connection.createStatement().use { statement -> statement.executeQuery(query).use { rows -> buildList { while (rows.next()) add(rows.getString(1)) } } }
    }

    private fun scalar(query: String) = rows(query).first()
}
