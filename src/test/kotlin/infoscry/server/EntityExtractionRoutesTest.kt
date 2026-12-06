package infoscry.server

import infoscry.domain.ContentUnitId
import infoscry.domain.DocumentId
import infoscry.entity.ENTITY_SCHEMA_VERSION
import infoscry.entity.EntityExtractionJobPayload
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
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

class EntityExtractionRoutesTest {

    private lateinit var h: EntityRoutesHarness

    @BeforeTest
    fun start() {
        h = EntityRoutesHarness()
    }

    @AfterTest
    fun stop() {
        h.close()
    }

    private fun startBody(approved: Int = 10) = """{"profileId":"${h.profile.id}","again":false,"approvedUnits":$approved}"""

    @Test
    fun `reader reads census, editor starts, non-member gets 404`() = runBlocking {
        val census = h.path("entities/extraction?profileId=${h.profile.id}")
        val reader = h.send("reader", HttpMethod.Get, census)
        assertEquals(HttpStatusCode.OK, reader.status, reader.bodyAsText())
        assertEquals(0, h.json(reader).getValue("toRead").jsonPrimitive.content.toInt())
        assertEquals(HttpStatusCode.NotFound, h.send("outsider", HttpMethod.Get, census).status)
        assertEquals(HttpStatusCode.Forbidden, h.send("reader", HttpMethod.Post, h.path("entities/extraction"), startBody()).status)
        assertEquals(HttpStatusCode.NotFound, h.send("outsider", HttpMethod.Post, h.path("entities/extraction"), startBody()).status)
        val started = h.send("editor", HttpMethod.Post, h.path("entities/extraction"), startBody())
        assertEquals(HttpStatusCode.OK, started.status, started.bodyAsText())
        assertEquals(HttpStatusCode.OK, h.send("reader", HttpMethod.Get, h.path("entities/extraction/run")).status)
        assertEquals(HttpStatusCode.Forbidden, h.send("reader", HttpMethod.Post, h.path("entities/extraction/cancel")).status)
        assertEquals(HttpStatusCode.OK, h.send("editor", HttpMethod.Post, h.path("entities/extraction/cancel")).status)
    }

    @Test
    fun `start twice answers the same job`() = runBlocking {
        val first = h.json(h.send("editor", HttpMethod.Post, h.path("entities/extraction"), startBody()))
        val second = h.json(h.send("editor", HttpMethod.Post, h.path("entities/extraction"), startBody()))
        assertEquals(first.getValue("job").jsonObject.getValue("id"), second.getValue("job").jsonObject.getValue("id"))
    }

    @Test
    fun `approvedUnits caps the payload and must be positive`() = runBlocking {
        val job = h.json(h.send("editor", HttpMethod.Post, h.path("entities/extraction"), startBody(approved = 7)))
        val id = job.getValue("job").jsonObject.getValue("id").jsonPrimitive.content
        val payload = EntityExtractionJobPayload.decode(h.server.context.jobs.get(infoscry.domain.JobId(id))?.payload)
        assertEquals(7, payload.maxUnits)
        assertEquals(HttpStatusCode.BadRequest, h.send("editor", HttpMethod.Post, h.path("entities/extraction"), startBody(approved = 0)).status)
    }

    @Test
    fun `stale collection version on the default profile is EDIT_CONFLICT`() = runBlocking {
        val settings = h.json(h.send("reader", HttpMethod.Get, h.path("entities/settings")))
        val version = settings.getValue("version").jsonPrimitive.long
        assertEquals(null, settings["defaultProfileId"]?.takeUnless { it is kotlinx.serialization.json.JsonNull })

        val put = h.send("editor", HttpMethod.Put, h.path("entities/settings"), """{"defaultProfileId":"${h.profile.id}","version":$version}""")
        assertEquals(HttpStatusCode.OK, put.status, put.bodyAsText())
        assertEquals(h.profile.id, h.json(put).getValue("defaultProfileId").jsonPrimitive.content)
        val again = h.send("editor", HttpMethod.Put, h.path("entities/settings"), """{"defaultProfileId":"${h.profile.id}","version":$version}""")
        assertEquals(HttpStatusCode.OK, again.status, "setting the value it has changes nothing")
        val stale = h.send("editor", HttpMethod.Put, h.path("entities/settings"), """{"defaultProfileId":null,"version":$version}""")
        assertEquals(HttpStatusCode.Conflict, stale.status)
        assertEquals(true, stale.bodyAsText().contains("EDIT_CONFLICT"))
        assertEquals(HttpStatusCode.Forbidden, h.send("reader", HttpMethod.Put, h.path("entities/settings"), """{"defaultProfileId":null,"version":$version}""").status)
    }

    @Test
    fun `deleting a collection removes its entity rows`() = runBlocking {
        h.document("d1")
        val store = h.server.context.entityStore
        val key = UnitKey(infoscry.domain.CollectionId(h.collectionId), DocumentId("d1"), ContentUnitId("u1"), "a".repeat(64), ENTITY_SCHEMA_VERSION)
        store.commitUnit(key, "p", "m", "{}", ValidatedAnswer(listOf(ValidMention(0, EntityType.PERSON, "Anna", "anna", false, null, "Anna", null, null)), emptyList(), 0))
        assertEquals(1, h.count("SELECT count(*) FROM entities"))

        val operation = h.server.admitCollectionDeletion(h.collectionId, "Archive")
        h.server.awaitDeletion(operation.operationId)

        for (table in listOf("entity_extractions", "entities", "entity_mentions", "entity_relations", "entity_identity_proposals", "entity_redirects")) {
            assertEquals(0, h.count("SELECT count(*) FROM $table"), table)
        }
    }
}
