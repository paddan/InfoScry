package infoscry.entity

import infoscry.domain.CollectionId
import infoscry.domain.ContentUnitId
import infoscry.domain.DocumentId
import infoscry.domain.EditConflictException
import infoscry.glossary.GlossaryRules
import infoscry.glossary.GlossaryTermInput
import infoscry.storage.CollectionStore
import infoscry.storage.Database
import infoscry.storage.EntityReviewStore
import infoscry.storage.EntityStore
import infoscry.storage.GlossaryStore
import infoscry.storage.SchemaMigrator
import infoscry.storage.UnitKey
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonPrimitive

class EntityReviewServiceTest {

    private lateinit var directory: Path
    private lateinit var database: Database
    private lateinit var store: EntityStore
    private lateinit var review: EntityReviewService
    private val texts = mutableMapOf<ContentUnitId, String>()
    private var collectionId = CollectionId("unset")

    @BeforeTest
    fun open() {
        directory = Files.createTempDirectory("infoscry-entity-review")
        database = Database(directory.resolve("state.db"))
        SchemaMigrator(database).migrate()
        store = EntityStore(database)
        review = EntityReviewService(EntityReviewStore(database), currentText = { texts[it] })
        collectionId = CollectionStore(database).create("Acme").id
        listOf("d1", "d2", "d3").forEach(::document)
    }

    @AfterTest
    fun close() {
        database.close()
        directory.toFile().deleteRecursively()
    }

    @Test
    fun `confirm twice is idempotent`() {
        commit("d1", "u1", HASH_A, "Anna Berg")
        val mention = mention("d1")
        val first = review.reviewMention(collectionId, mention.first, mention.second, ClaimDecision.Confirm)
        val second = review.reviewMention(collectionId, mention.first, mention.second, ClaimDecision.Confirm)
        assertEquals(ClaimStatus.CONFIRMED, first.status)
        assertEquals(first, second)
    }

    @Test
    fun `stale version is EDIT_CONFLICT`() {
        commit("d1", "u1", HASH_A, "Anna Berg")
        val (id, version) = mention("d1")
        review.reviewMention(collectionId, id, version, ClaimDecision.Confirm)
        assertFailsWith<EditConflictException> { review.reviewMention(collectionId, id, version, ClaimDecision.Reject) }
    }

    @Test
    fun `correct keeps the original`() {
        commit("d1", "u1", HASH_A, "Anna Berg")
        val (id, version) = mention("d1")
        val corrected = review.reviewMention(collectionId, id, version, ClaimDecision.Correct(mapOf("name" to JsonPrimitive("Anna Bergström"))))
        assertEquals(ClaimStatus.CORRECTED, corrected.status)
        assertEquals("Anna Bergström", corrected.name)
        assertTrue(scalar("SELECT original_json FROM entity_mentions WHERE id = '$id'").contains("Anna Berg"))
        assertEquals(GlossaryRules.key("Anna Bergström"), scalar("SELECT match_key FROM entity_mentions WHERE id = '$id'"))
    }

    @Test
    fun `a type correction must use the collection vocabulary`() {
        commit("d1", "u1", HASH_A, "Anna Berg")
        val (id, version) = mention("d1")
        val decision = ClaimDecision.Correct(mapOf("type" to JsonPrimitive("WITNESS")))
        assertFailsWith<infoscry.storage.InvalidEntityReviewException> { review.reviewMention(collectionId, id, version, decision) }
        store.setOntology(collectionId, listOf(OntologyType("WITNESS", "Named witnesses", emptyList())), store.ontology(collectionId).version)
        assertEquals("WITNESS", review.reviewMention(collectionId, id, version, decision).type.name)
    }

    @Test
    fun `keeping a reviewed property never confirms a different value`() {
        val key = UnitKey(collectionId, DocumentId("d1"), ContentUnitId("u1"), HASH_A, "1-old")
        fun answer(value: String) = ValidatedAnswer(listOf(ValidMention(
            0, EntityType.PERSON, "Anna", "anna", false, null, "Anna 10 to 11 kg", null, null,
            listOf(ValidPropertyValue("weight", "NUMBER", "kg", value)),
        )), emptyList(), 0)
        store.commitUnit(key, "profile", "model", "first", answer("10"))
        val (old, version) = mention("d1")
        review.reviewMention(collectionId, old, version, ClaimDecision.Confirm)
        store.commitUnit(key.copy(schemaVersion = "1-new"), "profile", "model", "second", answer("11"))
        texts[key.unitId] = "Anna 10 to 11 kg"
        review.keepOutdated(collectionId, old, currentVersion(old))
        assertEquals("10", scalar("SELECT properties->0->>'value' FROM entity_mentions WHERE status = 'CONFIRMED'"))
        assertEquals("11", scalar("SELECT properties->0->>'value' FROM entity_mentions WHERE status = 'UNREVIEWED'"))
    }

    @Test
    fun `accepting a proposal merges and the old id redirects`() {
        commit("d1", "u1", HASH_A, "Anna Berg")
        commit("d2", "u2", HASH_A, "Anna Berg")
        val (a, b, version) = proposal()

        review.decideProposal(collectionId, EntityId(a), EntityId(b), version, accept = true)

        assertEquals(1, count("SELECT count(DISTINCT entity_id) FROM entity_mentions"))
        val survivor = scalar("SELECT entity_id FROM entity_mentions LIMIT 1")
        val loser = if (survivor == a) b else a
        assertEquals(survivor, scalar("SELECT to_id FROM entity_redirects WHERE from_id = '$loser'"))
        assertEquals("ACCEPTED", scalar("SELECT status FROM entity_identity_proposals"))
    }

    @Test
    fun `merges in a chain resolve in one hop and retarget the pending proposal`() {
        commit("d1", "u1", HASH_A, "Anna Berg")
        commit("d2", "u2", HASH_A, "Anna Berg")
        commit("d3", "u3", HASH_A, "Anna Berg")
        val e1 = entityOf("d1")
        val e2 = entityOf("d2")
        val e3 = entityOf("d3")
        // d2 and d3 were each proposed against d1, the busiest; merge d2 into d1 first.
        val first = proposalBetween(e1, e2)
        review.decideProposal(collectionId, EntityId(e1), EntityId(e2), first, accept = true)
        val survivor = entityOf("d1")
        val pending = rows("SELECT entity_a || '|' || entity_b || ':' || status FROM entity_identity_proposals WHERE status = 'PROPOSED'")
        assertEquals(1, pending.size)
        assertTrue(pending.single().contains(survivor) && pending.single().contains(e3), pending.toString())

        review.decideProposal(collectionId, EntityId(survivor), EntityId(e3), proposalBetween(survivor, e3), accept = true)

        val finalId = entityOf("d3")
        assertEquals(1, count("SELECT count(DISTINCT entity_id) FROM entity_mentions"))
        rows("SELECT to_id FROM entity_redirects").forEach { assertEquals(finalId, it) }
        assertEquals(0, count("SELECT count(*) FROM entity_identity_proposals WHERE entity_a = entity_b"))
    }

    @Test
    fun `rejecting is remembered across a re-run`() {
        commit("d1", "u1", HASH_A, "Anna Berg")
        commit("d2", "u2", HASH_A, "Anna Berg")
        val (a, b, version) = proposal()
        review.decideProposal(collectionId, EntityId(a), EntityId(b), version, accept = false)
        commit("d2", "u2", HASH_B, "Anna Berg")
        assertEquals(listOf("REJECTED"), rows("SELECT status FROM entity_identity_proposals"))
    }

    @Test
    fun `accept all for a name merges every pending same-name proposal`() {
        listOf("d1", "d2", "d3").forEach { commit(it, "u-$it", HASH_A, "Anna Berg") }
        val merged = review.acceptAllForName(collectionId, EntityType.PERSON, "anna berg")
        assertEquals(2, merged)
        assertEquals(1, count("SELECT count(DISTINCT entity_id) FROM entity_mentions"))
    }

    @Test
    fun `a glossary group merges entities as ACCEPTED GLOSSARY`() {
        commit("d1", "u1", HASH_A, "Sthlm", type = EntityType.PLACE)
        commit("d2", "u2", HASH_A, "Stockholm", type = EntityType.PLACE)
        GlossaryStore(database).put(collectionId, "g1", listOf(GlossaryTermInput("Stockholm"), GlossaryTermInput("Sthlm")))

        review.applyGlossary(collectionId)

        assertEquals(1, count("SELECT count(DISTINCT entity_id) FROM entity_mentions"))
        assertEquals(listOf("GLOSSARY:ACCEPTED"), rows("SELECT reason || ':' || status FROM entity_identity_proposals"))
        review.applyGlossary(collectionId)
        assertEquals(1, count("SELECT count(*) FROM entity_identity_proposals"))
    }

    @Test
    fun `split records a rejected proposal so a re-run does not merge`() {
        commit("d1", "u1", HASH_A, "Anna Berg")
        commit("d2", "u2", HASH_A, "Anna Berg")
        val (a, b, version) = proposal()
        review.decideProposal(collectionId, EntityId(a), EntityId(b), version, accept = true)
        val survivor = scalar("SELECT entity_id FROM entity_mentions LIMIT 1")
        val moving = scalar("SELECT id FROM entity_mentions WHERE document_id = 'd2'")

        val split = review.split(collectionId, EntityId(survivor), listOf(moving), entityVersion(survivor))

        assertEquals(split.value, scalar("SELECT entity_id FROM entity_mentions WHERE id = '$moving'"))
        val (x, y) = EntityStore.canonicalPair(survivor, split.value)
        assertEquals("REJECTED", scalar("SELECT status FROM entity_identity_proposals WHERE entity_a = '$x' AND entity_b = '$y'"))
        commit("d2", "u2", HASH_B, "Anna Berg")
        review.applyGlossary(collectionId)
        assertEquals(2, count("SELECT count(DISTINCT entity_id) FROM entity_mentions WHERE status <> 'OUTDATED'"))
    }

    @Test
    fun `keep moves the decision to the matching new claim`() {
        commit("d1", "u1", HASH_A, "Anna Berg")
        val (old, version) = mention("d1")
        review.reviewMention(collectionId, old, version, ClaimDecision.Confirm)
        commit("d1", "u1", HASH_B, "Anna Berg")
        texts[ContentUnitId("u1")] = "Anna Berg"

        review.keepOutdated(collectionId, old, currentVersion(old))

        assertEquals(listOf("CONFIRMED:$HASH_B"), rows("SELECT status || ':' || text_sha256 FROM entity_mentions"))
    }

    @Test
    fun `keep without a match restores when the excerpt is still in the text, else SOURCE_TEXT_CHANGED`() {
        commit("d1", "u1", HASH_A, "Anna Berg")
        val (old, version) = mention("d1")
        review.reviewMention(collectionId, old, version, ClaimDecision.Confirm)
        store.retireUnit(collectionId, ContentUnitId("u1"))
        texts[ContentUnitId("u1")] = "Nothing here"
        val refused = assertFailsWith<infoscry.domain.ApiFaultException> { review.keepOutdated(collectionId, old, currentVersion(old)) }
        assertEquals("SOURCE_TEXT_CHANGED", refused.code)

        texts[ContentUnitId("u1")] = "Here is Anna Berg again"
        review.keepOutdated(collectionId, old, currentVersion(old))
        assertEquals("CONFIRMED", scalar("SELECT status FROM entity_mentions WHERE id = '$old'"))

        commit("d1", "u1", HASH_B, "Other")
        review.discardOutdated(collectionId, old, currentVersion(old))
        assertEquals("REJECTED", scalar("SELECT status FROM entity_mentions WHERE id = '$old'"))
    }

    // ---- helpers ----

    private fun commit(document: String, unit: String, hash: String, name: String, type: EntityType = EntityType.PERSON) {
        val key = UnitKey(collectionId, DocumentId(document), ContentUnitId(unit), hash, ENTITY_SCHEMA_VERSION)
        val mention = ValidMention(0, type, name, GlossaryRules.key(name), false, null, name, null, null)
        store.commitUnit(key, "p", "m", "{\"$name\":1}", ValidatedAnswer(listOf(mention), emptyList(), 0))
    }

    private fun document(id: String) {
        database.transaction { connection ->
            connection.createStatement().use {
                it.executeUpdate(
                    "INSERT INTO documents (id, collection_id, sha256, media_type, original_filename, original_path, size_bytes, status, " +
                        "created_at, updated_at) VALUES ('$id', '${collectionId.value}', '$id', 'text/plain', '$id.txt', '/$id.txt', 1, " +
                        "'COMPLETE', '2026-12-06T00:00:00.000Z', '2026-12-06T00:00:00.000Z')",
                )
            }
        }
    }

    private fun rows(query: String): List<String> = database.read { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery(query).use { rows -> buildList { while (rows.next()) add(rows.getString(1)) } }
        }
    }

    private fun scalar(query: String) = rows(query).single()
    private fun count(query: String) = scalar(query).toInt()
    private fun entityOf(document: String) = scalar("SELECT DISTINCT entity_id FROM entity_mentions WHERE document_id = '$document'")
    private fun entityVersion(id: String) = scalar("SELECT version FROM entities WHERE id = '$id'").toLong()
    private fun currentVersion(mention: String) = scalar("SELECT version FROM entity_mentions WHERE id = '$mention'").toLong()
    private fun mention(document: String): Pair<String, Long> {
        val id = scalar("SELECT id FROM entity_mentions WHERE document_id = '$document' AND status <> 'OUTDATED'")
        return id to currentVersion(id)
    }

    private fun proposal(): Triple<String, String, Long> {
        val row = rows("SELECT entity_a || '|' || entity_b || '|' || version FROM entity_identity_proposals").single().split("|")
        return Triple(row[0], row[1], row[2].toLong())
    }

    private fun proposalBetween(x: String, y: String): Long {
        val (a, b) = EntityStore.canonicalPair(x, y)
        return scalar("SELECT version FROM entity_identity_proposals WHERE entity_a = '$a' AND entity_b = '$b'").toLong()
    }

    private companion object {
        val HASH_A = "a".repeat(64)
        val HASH_B = "b".repeat(64)
    }
}
