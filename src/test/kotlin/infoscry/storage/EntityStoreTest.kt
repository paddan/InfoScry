package infoscry.storage

import infoscry.domain.CollectionId
import infoscry.domain.ContentUnitId
import infoscry.domain.DocumentId
import infoscry.entity.ENTITY_SCHEMA_VERSION
import infoscry.entity.EntityType
import infoscry.entity.ValidMention
import infoscry.entity.ValidRelation
import infoscry.entity.ValidatedAnswer
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EntityStoreTest {

    private lateinit var directory: Path
    private lateinit var database: Database
    private lateinit var store: EntityStore
    private var collectionId = CollectionId("unset")

    @BeforeTest
    fun open() {
        directory = Files.createTempDirectory("infoscry-entities")
        database = Database(directory.resolve("state.db"))
        SchemaMigrator(database).migrate()
        store = EntityStore(database)
        collectionId = CollectionStore(database).create("Acme").id
        listOf("d1", "d2", "d3").forEach(::document)
    }

    @AfterTest
    fun close() {
        database.close()
        directory.toFile().deleteRecursively()
    }

    @Test
    fun `committing the same answer twice changes nothing`() {
        val first = store.commitUnit(key("d1", "u1", HASH_A), "p", "m", "{}", answer(person(0, "Anna Berg"), person(1, "Per Ek"), relation = true))
        val ids = ids("entity_mentions") + ids("entity_relations") + ids("entities")
        store.commitUnit(key("d1", "u1", HASH_A), "p", "m", "{}", answer(person(0, "Anna Berg"), person(1, "Per Ek"), relation = true))

        assertEquals(CommitResult(2, 1, 0), first)
        assertEquals(ids, ids("entity_mentions") + ids("entity_relations") + ids("entities"))
        assertEquals("DONE", store.extraction(key("d1", "u1", HASH_A))?.outcome)
    }

    @Test
    fun `a new hash deletes unreviewed claims and outdates reviewed ones`() {
        store.commitUnit(key("d1", "u1", HASH_A), "p", "m", "{}", answer(person(0, "Anna Berg"), person(1, "Per Ek")))
        sql("UPDATE entity_mentions SET status = 'CONFIRMED' WHERE name = 'Anna Berg'")

        store.commitUnit(key("d1", "u1", HASH_B), "p", "m", "{}", answer(person(0, "Anna Berg")))

        assertEquals(listOf("Anna Berg:$HASH_A:OUTDATED", "Anna Berg:$HASH_B:UNREVIEWED"), mentionRows())
    }

    @Test
    fun `same name in one document is one entity`() {
        store.commitUnit(key("d1", "u1", HASH_A), "p", "m", "{}", answer(person(0, "Anna Berg")))
        store.commitUnit(key("d1", "u2", HASH_B), "p", "m", "{}", answer(person(0, "ANNA BERG")))

        assertEquals(1, count("SELECT count(DISTINCT entity_id) FROM entity_mentions"))
        assertEquals(0, count("SELECT count(*) FROM entity_identity_proposals"))
    }

    @Test
    fun `same name in a second document gives one proposal against the busiest entity`() {
        store.commitUnit(key("d1", "u1", HASH_A), "p", "m", "{}", answer(person(0, "Anna Berg")))
        store.commitUnit(key("d2", "u2", HASH_A), "p", "m", "{}", answer(person(0, "Anna Berg")))
        sql("UPDATE entity_mentions SET status = 'CONFIRMED' WHERE document_id = 'd2'")
        val busiest = scalar("SELECT entity_id FROM entity_mentions WHERE document_id = 'd2'")

        val result = store.commitUnit(key("d3", "u3", HASH_A), "p", "m", "{}", answer(person(0, "Anna Berg")))

        val newEntity = scalar("SELECT entity_id FROM entity_mentions WHERE document_id = 'd3'")
        assertEquals(1, result.proposals)
        assertEquals(
            listOf(listOf(busiest, newEntity).sorted().joinToString("|") + ":SAME_NAME:PROPOSED"),
            proposalRows().filter { it.contains(newEntity) },
        )
    }

    @Test
    fun `a rejected pair is never proposed again`() {
        store.commitUnit(key("d1", "u1", HASH_A), "p", "m", "{}", answer(person(0, "Anna Berg")))
        store.commitUnit(key("d2", "u2", HASH_A), "p", "m", "{}", answer(person(0, "Anna Berg")))
        sql("UPDATE entity_identity_proposals SET status = 'REJECTED'")

        store.commitUnit(key("d2", "u2", HASH_B), "p", "m", "{}", answer(person(0, "Anna Berg")))

        assertEquals(1, proposalRows().size)
        assertTrue(proposalRows().single().endsWith(":REJECTED"))
    }

    @Test
    fun `a redacted mention never gets a proposal`() {
        store.commitUnit(key("d1", "u1", HASH_A), "p", "m", "{}", answer(redacted(0)))
        store.commitUnit(key("d2", "u2", HASH_A), "p", "m", "{}", answer(redacted(0)))

        assertEquals(2, count("SELECT count(DISTINCT entity_id) FROM entity_mentions"))
        assertTrue(proposalRows().isEmpty())
    }

    @Test
    fun `retiring a unit outdates its reviewed claims and deletes an orphaned entity with a redirect to null`() {
        store.commitUnit(key("d1", "u1", HASH_A), "p", "m", "{}", answer(person(0, "Anna Berg"), person(1, "Per Ek")))
        sql("UPDATE entity_mentions SET status = 'CONFIRMED' WHERE name = 'Anna Berg'")
        val perEk = scalar("SELECT entity_id FROM entity_mentions WHERE name = 'Per Ek'")

        store.retireUnit(collectionId, ContentUnitId("u1"))

        assertEquals(listOf("Anna Berg:$HASH_A:OUTDATED"), mentionRows())
        assertEquals(0, count("SELECT count(*) FROM entities WHERE id = '$perEk'"))
        assertEquals(1, count("SELECT count(*) FROM entity_redirects WHERE from_id = '$perEk' AND to_id IS NULL"))
        assertEquals(setOf(ContentUnitId("u1")), store.unitsWithClaims(DocumentId("d1")))
    }

    @Test
    fun `recordFailure counts per hash and resets for a new hash`() {
        store.recordFailure(key("d1", "u1", HASH_A), "p", "m", "ENTITY_EXTRACTION_TRUNCATED")
        store.recordFailure(key("d1", "u1", HASH_A), "p", "m", "ENTITY_EXTRACTION_TRUNCATED")

        assertEquals(2, store.extraction(key("d1", "u1", HASH_A))?.failureCount)
        assertNull(store.extraction(key("d1", "u1", HASH_B)))
        store.recordFailure(key("d1", "u1", HASH_B), "p", "m", "ENTITY_EXTRACTION_INVALID")
        assertEquals(1, store.extraction(key("d1", "u1", HASH_B))?.failureCount)

        store.commitUnit(key("d1", "u1", HASH_A), "p", "m", "{}", answer(person(0, "Anna Berg")))
        assertEquals("DONE", store.extraction(key("d1", "u1", HASH_A))?.outcome)
    }

    // ---- helpers ----

    private fun key(document: String, unit: String, hash: String) =
        UnitKey(collectionId, DocumentId(document), ContentUnitId(unit), hash, ENTITY_SCHEMA_VERSION)

    private fun person(position: Int, name: String) = ValidMention(
        position, EntityType.PERSON, name, infoscry.glossary.GlossaryRules.key(name), false, null, name, null, null,
    )

    private fun redacted(position: Int) = ValidMention(position, EntityType.PERSON, "[MASKAD]", null, true, null, "[MASKAD]", null, null)

    private fun answer(vararg mentions: ValidMention, relation: Boolean = false) = ValidatedAnswer(
        mentions.toList(),
        if (relation) listOf(ValidRelation(0, 0, 1, "called", "x", null)) else emptyList(),
        0,
    )

    private fun document(id: String) = sql(
        "INSERT INTO documents (id, collection_id, sha256, media_type, original_filename, original_path, size_bytes, status, " +
            "created_at, updated_at) VALUES ('$id', '${collectionId.value}', '$id', 'text/plain', '$id.txt', '/$id.txt', 1, " +
            "'COMPLETE', '2026-12-06T00:00:00.000Z', '2026-12-06T00:00:00.000Z')",
    )

    private fun sql(statement: String) {
        database.transaction { connection -> connection.createStatement().use { it.executeUpdate(statement) } }
    }

    private fun rows(query: String): List<String> = database.read { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery(query).use { rows ->
                buildList { while (rows.next()) add((1..rows.metaData.columnCount).joinToString(":") { rows.getString(it) ?: "null" }) }
            }
        }
    }

    private fun count(query: String): Int = rows(query).single().toInt()
    private fun scalar(query: String): String = rows(query).single()
    private fun ids(table: String): List<String> = rows("SELECT id FROM $table ORDER BY id")
    private fun mentionRows(): List<String> = rows("SELECT name, text_sha256, status FROM entity_mentions ORDER BY name, status")
    private fun proposalRows(): List<String> =
        rows("SELECT entity_a || '|' || entity_b, reason, status FROM entity_identity_proposals ORDER BY entity_a")

    private companion object {
        val HASH_A = "a".repeat(64)
        val HASH_B = "b".repeat(64)
    }
}
