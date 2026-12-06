package infoscry.server

import infoscry.domain.CollectionId
import infoscry.domain.ContentUnitId
import infoscry.domain.DocumentId
import infoscry.entity.ENTITY_SCHEMA_VERSION
import infoscry.entity.EntityType
import infoscry.entity.ValidMention
import infoscry.entity.ValidatedAnswer
import infoscry.storage.UnitKey
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonPrimitive

class EntityReviewRoutesTest {

    private lateinit var h: EntityRoutesHarness

    @BeforeTest
    fun start() {
        h = EntityRoutesHarness()
        h.document("d1")
        h.document("d2")
        listOf("d1", "d2").forEach { document ->
            val key = UnitKey(CollectionId(h.collectionId), DocumentId(document), ContentUnitId("u-$document"), "a".repeat(64), ENTITY_SCHEMA_VERSION)
            val mention = ValidMention(0, EntityType.PERSON, "Anna Berg", "anna berg", false, null, "Anna Berg", null, null)
            h.server.context.entityStore.commitUnit(key, "p", "m", "{}", ValidatedAnswer(listOf(mention), emptyList(), 0))
        }
    }

    @AfterTest
    fun stop() {
        h.close()
    }

    private fun mentionId() = h.server.context.database.read { connection ->
        connection.createStatement().use { it.executeQuery("SELECT id FROM entity_mentions WHERE document_id = 'd1'").use { rows -> rows.next(); rows.getString(1) } }
    }

    @Test
    fun `reader cannot review, outsider gets 404, editor confirms and a stale version conflicts`() = runBlocking {
        val path = h.path("entities/mentions/${mentionId()}/review")
        assertEquals(HttpStatusCode.Forbidden, h.send("reader", HttpMethod.Post, path, """{"version":1,"decision":"confirm"}""").status)
        assertEquals(HttpStatusCode.NotFound, h.send("outsider", HttpMethod.Post, path, """{"version":1,"decision":"confirm"}""").status)

        val confirmed = h.send("editor", HttpMethod.Post, path, """{"version":1,"decision":"confirm"}""")
        assertEquals(HttpStatusCode.OK, confirmed.status, confirmed.bodyAsText())
        assertEquals("CONFIRMED", h.json(confirmed).getValue("status").jsonPrimitive.content)
        assertEquals(HttpStatusCode.OK, h.send("editor", HttpMethod.Post, path, """{"version":1,"decision":"confirm"}""").status)
        val stale = h.send("editor", HttpMethod.Post, path, """{"version":1,"decision":"reject"}""")
        assertEquals(HttpStatusCode.Conflict, stale.status)
        assertTrue(stale.bodyAsText().contains("EDIT_CONFLICT"))
        assertEquals(HttpStatusCode.BadRequest, h.send("editor", HttpMethod.Post, path, """{"version":2,"decision":"maybe"}""").status)
        assertEquals(HttpStatusCode.NotFound, h.send("editor", HttpMethod.Post, h.path("entities/mentions/nope/review"), """{"version":1,"decision":"confirm"}""").status)
    }

    @Test
    fun `an editor accepts all same-name proposals and the entities merge`() = runBlocking {
        val path = h.path("entities/proposals/accept-name")
        assertEquals(HttpStatusCode.Forbidden, h.send("reader", HttpMethod.Post, path, """{"type":"PERSON","matchKey":"anna berg"}""").status)
        val accepted = h.send("editor", HttpMethod.Post, path, """{"type":"PERSON","matchKey":"anna berg"}""")
        assertEquals(HttpStatusCode.OK, accepted.status, accepted.bodyAsText())
        assertEquals(1, h.json(accepted).getValue("merged").jsonPrimitive.content.toInt())
        assertEquals(1, h.count("SELECT count(DISTINCT entity_id) FROM entity_mentions"))
    }
}
