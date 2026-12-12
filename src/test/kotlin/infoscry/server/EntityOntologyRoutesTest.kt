package infoscry.server

import io.ktor.client.request.request
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

class EntityOntologyRoutesTest {
    private lateinit var h: EntityRoutesHarness
    @BeforeTest fun start() { h = EntityRoutesHarness() }
    @AfterTest fun stop() { h.close() }

    @Test fun `reader reads editor writes and unauthenticated or nonmember caller is hidden`() = runBlocking {
        val url = h.path("entities/ontology")
        val anon = h.server.client.request(h.server.url + url) { method = HttpMethod.Get }
        assertEquals(HttpStatusCode.Unauthorized, anon.status)
        assertEquals(HttpStatusCode.NotFound, h.send("outsider", HttpMethod.Get, url).status)
        val reader = h.send("reader", HttpMethod.Get, url)
        assertEquals(HttpStatusCode.OK, reader.status, reader.bodyAsText())
        assertEquals(0, h.json(reader).getValue("types").jsonArray.size)
        assertEquals(HttpStatusCode.Forbidden, h.send("reader", HttpMethod.Put, url, """{"version":1,"types":[]}""").status)
        val put = h.send("editor", HttpMethod.Put, url, """{"version":1,"types":[{"name":"CASE","description":"Cases","properties":[{"name":"weight","kind":"NUMBER","unit":"kg"}]}]}""")
        assertEquals(HttpStatusCode.OK, put.status, put.bodyAsText())
        assertTrue(h.json(put).getValue("version").jsonPrimitive.long > 1)
        assertEquals(HttpStatusCode.NotFound, h.send("outsider", HttpMethod.Put, url, """{"version":1,"types":[]}""").status)
    }

    @Test fun `stale write conflicts and malformed definitions answer bad request`() = runBlocking {
        val url = h.path("entities/ontology")
        val initial = h.json(h.send("reader", HttpMethod.Get, url)).getValue("version").jsonPrimitive.long
        assertEquals(HttpStatusCode.BadRequest, h.send("editor", HttpMethod.Put, url, """{"types":[]}""").status)
        assertEquals(HttpStatusCode.BadRequest, h.send("editor", HttpMethod.Put, url, """{"version":$initial}""").status)
        val set = """{"version":$initial,"types":[{"name":"CASE","description":"Cases","properties":[]}]}"""
        assertEquals(HttpStatusCode.OK, h.send("editor", HttpMethod.Put, url, set).status)
        val stale = h.send("editor", HttpMethod.Put, url, """{"version":$initial,"types":[]}""")
        assertEquals(HttpStatusCode.Conflict, stale.status, stale.bodyAsText())
        assertTrue(stale.bodyAsText().contains("EDIT_CONFLICT"))
        val invalid = h.send("editor", HttpMethod.Put, url, """{"version":$initial,"types":[{"name":"CASE","description":"Cases","properties":[{"name":"weight","kind":"NUMBER","unit":" "}]}]}""")
        assertEquals(HttpStatusCode.BadRequest, invalid.status, invalid.bodyAsText())
        assertTrue(invalid.bodyAsText().contains("weight"), invalid.bodyAsText())
        assertTrue(invalid.bodyAsText().contains("unit"), invalid.bodyAsText())
    }
}
