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
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class EntityReadRoutesTest {

    private lateinit var h: EntityRoutesHarness

    @BeforeTest
    fun start() {
        h = EntityRoutesHarness()
        h.document("d1")
        val key = UnitKey(CollectionId(h.collectionId), DocumentId("d1"), ContentUnitId("u1"), "a".repeat(64), ENTITY_SCHEMA_VERSION)
        val mention = ValidMention(0, EntityType.PERSON, "Anna Berg", "anna berg", false, null, "Anna Berg", null, null)
        h.server.context.entityStore.commitUnit(key, "p", "m", "{}", ValidatedAnswer(listOf(mention), emptyList(), 0))
    }

    @AfterTest
    fun stop() {
        h.close()
    }

    @Test
    fun `filters can use a configured type before its first mention and after definition removal`() = runBlocking {
        val store = h.server.context.entityStore
        val collection = CollectionId(h.collectionId)
        val type = infoscry.entity.OntologyType("VEHICLE", "Vehicles", emptyList())
        val settings = store.setOntology(collection, listOf(type), store.ontology(collection).version)
        val path = h.path("entities?type=VEHICLE")
        assertEquals(HttpStatusCode.OK, h.send("reader", HttpMethod.Get, path).status)
        val mention = ValidMention(0, EntityType.valueOf("VEHICLE"), "Car", "car", false, null, "Car", null, null)
        val key = UnitKey(collection, DocumentId("d1"), ContentUnitId("u2"), "b".repeat(64), "1-vehicle")
        store.commitUnit(key, "p", "m", "{}", ValidatedAnswer(listOf(mention), emptyList(), 0))
        store.setOntology(collection, emptyList(), settings.version)
        val response = h.send("reader", HttpMethod.Get, path)
        assertEquals("VEHICLE", h.json(response).getValue("rows").jsonArray.single().jsonObject.getValue("type").jsonPrimitive.content)
    }

    @Test
    fun `a reader lists entities, opens one and reads the review queue while an outsider gets 404`() = runBlocking {
        val list = h.send("reader", HttpMethod.Get, h.path("entities?type=PERSON&name=anna"))
        assertEquals(HttpStatusCode.OK, list.status, list.bodyAsText())
        val row = h.json(list).getValue("rows").jsonArray.single().jsonObject
        assertEquals("Anna Berg", row.getValue("displayName").jsonPrimitive.content)
        val id = row.getValue("id").jsonPrimitive.content

        val page = h.send("reader", HttpMethod.Get, h.path("entities/$id"))
        assertEquals(HttpStatusCode.OK, page.status, page.bodyAsText())
        assertEquals(1, h.json(page).getValue("mentionCount").jsonPrimitive.content.toInt())
        assertEquals(HttpStatusCode.OK, h.send("reader", HttpMethod.Get, h.path("entities/review")).status)
        assertEquals(HttpStatusCode.NotFound, h.send("reader", HttpMethod.Get, h.path("entities/unknown-id")).status)

        assertEquals(HttpStatusCode.NotFound, h.send("outsider", HttpMethod.Get, h.path("entities")).status)
        assertEquals(HttpStatusCode.NotFound, h.send("outsider", HttpMethod.Get, h.path("entities/$id")).status)
        assertEquals(HttpStatusCode.BadRequest, h.send("reader", HttpMethod.Get, h.path("entities?type=ANIMAL")).status)
    }
}
