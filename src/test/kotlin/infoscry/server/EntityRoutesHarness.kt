package infoscry.server

import infoscry.account.CollectionRole
import infoscry.domain.CollectionId
import infoscry.llm.LlmProfile
import infoscry.llm.LlmProvider
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/** A server with one collection and a reader, an editor and an outsider, for the entity routes. */
internal class EntityRoutesHarness : AutoCloseable {
    val dataDir: Path = Files.createTempDirectory("infoscry-entity-routes")
    val server = ApiTestServer(dataDir)
    val collectionId: String
    private val tokens = mutableMapOf<String, String>()

    init {
        check(runBlocking { server.createCollection("Archive") }.status == HttpStatusCode.Created)
        collectionId = runBlocking { server.collectionIdOf("Archive") }
        for ((name, role) in listOf("reader" to CollectionRole.READER, "editor" to CollectionRole.EDITOR, "outsider" to null)) {
            val user = TestAccounts.ensureUser(server.context, name)
            tokens[name] = server.context.accounts.createToken(user.id, "tests", null).value
            role?.let { server.context.memberships.put(CollectionId(collectionId), user.id, it, server.admin.id) }
        }
    }

    val profile: LlmProfile = server.context.llm.create(
        LlmProfile(
            id = "entity-profile", name = "entities", provider = LlmProvider.OPENAI_COMPATIBLE, model = "fake",
            contextWindow = 32_000, maxOutputTokens = 4_000, inputPricePerMillion = 1.0, outputPricePerMillion = 2.0,
            cacheReadPricePerMillion = 0.0, enabled = true, endpoint = "http://127.0.0.1:1", apiKeyEnvironmentVariable = null,
        ),
    )

    fun path(rest: String) = "/api/collections/$collectionId/$rest"

    suspend fun send(who: String, method: HttpMethod, path: String, body: String? = null): HttpResponse =
        server.client.request(server.url + path) {
            this.method = method
            header(HttpHeaders.Authorization, "Bearer ${tokens.getValue(who)}")
            if (body != null) {
                contentType(ContentType.Application.Json)
                setBody(body)
            }
        }

    suspend fun json(response: HttpResponse): JsonObject = Json.parseToJsonElement(response.bodyAsText()).jsonObject

    fun sql(statement: String) {
        server.context.database.transaction { connection -> connection.createStatement().use { it.executeUpdate(statement) } }
    }

    fun count(query: String): Int = server.context.database.read { connection ->
        connection.createStatement().use { it.executeQuery(query).use { rows -> rows.next(); rows.getInt(1) } }
    }

    fun document(id: String) = sql(
        "INSERT INTO documents (id, collection_id, sha256, media_type, original_filename, original_path, size_bytes, status, " +
            "created_at, updated_at) VALUES ('$id', '$collectionId', '$id', 'text/plain', '$id.txt', '/$id.txt', 1, 'COMPLETE', " +
            "'2026-12-06T00:00:00.000Z', '2026-12-06T00:00:00.000Z')",
    )

    override fun close() {
        server.close()
        dataDir.toFile().deleteRecursively()
    }
}
