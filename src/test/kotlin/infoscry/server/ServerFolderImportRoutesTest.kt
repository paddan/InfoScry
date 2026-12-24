package infoscry.server

import infoscry.account.CollectionRole
import infoscry.chunk.Chunker
import infoscry.chunk.WhitespaceTokenCounter
import infoscry.cli.FakeDocumentEmbedder
import infoscry.cli.ImportProcessHarness
import infoscry.domain.CollectionId
import infoscry.jobs.ImportJobHandler
import infoscry.jobs.ServerFolders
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
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assumptions.assumeFalse

/** Importing a folder the server's administrator made available, without uploading it. */
class ServerFolderImportRoutesTest {

    private lateinit var directory: Path
    private lateinit var archive: Path
    private lateinit var harness: ApiTestServer
    private lateinit var collectionId: String
    private val tokens = mutableMapOf<String, String>()

    @BeforeTest
    fun start() {
        directory = Files.createTempDirectory("infoscry-server-folder-import")
        archive = Files.createDirectories(directory.resolve("Archive"))
        Files.createDirectories(archive.resolve("Letters/1950"))
        Files.writeString(archive.resolve("Letters/brev.txt"), "Ett brev om hamnen.\n")
        Files.writeString(archive.resolve("Letters/1950/kort.txt"), "Ett vykort.\n")
        Files.writeString(directory.resolve("secret.txt"), "Not shared.\n")
        ServerFolders.fromEnvironment = { archive.toString() }
        harness = ApiTestServer(directory.resolve("data"))
        ImportJobHandler.attachTo(
            harness.context,
            ImportProcessHarness.harnessPipeline(harness.context),
            chunker = Chunker(WhitespaceTokenCounter(prefixTokens = 2, specialTokens = 1)),
            documentEmbedder = { FakeDocumentEmbedder },
        )
        collectionId = runBlocking {
            harness.createCollection("Archive")
            harness.collectionIdOf("Archive")
        }
        for ((name, role) in listOf("editor" to CollectionRole.EDITOR, "reader" to CollectionRole.READER, "outsider" to null)) {
            val user = TestAccounts.ensureUser(harness.context, name)
            role?.let { harness.context.memberships.put(CollectionId(collectionId), user.id, it, harness.admin.id) }
            tokens[name] = harness.context.accounts.createToken(user.id, "tests", null).value
        }
    }

    @AfterTest
    fun stop() {
        harness.close()
        ServerFolders.fromEnvironment = { System.getenv(ServerFolders.VARIABLE) }
        directory.toFile().deleteRecursively()
    }

    private suspend fun send(who: String, method: HttpMethod, path: String, body: String? = null): HttpResponse =
        harness.client.request(harness.url + path) {
            this.method = method
            header(HttpHeaders.Authorization, "Bearer ${tokens.getValue(who)}")
            if (body != null) {
                contentType(ContentType.Application.Json)
                setBody(body)
            }
        }

    private fun json(text: String) = Json.parseToJsonElement(text).jsonObject

    @Test
    fun `editors browse the server folders, readers and outsiders cannot`() = runBlocking {
        val top = send("editor", HttpMethod.Get, "/api/collections/$collectionId/server-folders")
        assertEquals(HttpStatusCode.OK, top.status, top.bodyAsText())
        val body = json(top.bodyAsText())
        assertEquals("Archive", body["roots"]!!.jsonArray.single().jsonObject["name"]!!.jsonPrimitive.content)
        assertEquals(listOf("Letters"), body["folders"]!!.jsonArray.map { it.jsonObject["path"]!!.jsonPrimitive.content })

        val letters = json(send("editor", HttpMethod.Get, "/api/collections/$collectionId/server-folders?root=0&path=Letters").bodyAsText())
        assertEquals(listOf("Letters/1950"), letters["folders"]!!.jsonArray.map { it.jsonObject["path"]!!.jsonPrimitive.content })
        assertEquals(1, letters["files"]!!.jsonPrimitive.content.toInt())

        assertEquals(HttpStatusCode.Forbidden, send("reader", HttpMethod.Get, "/api/collections/$collectionId/server-folders").status)
        assertEquals(HttpStatusCode.NotFound, send("outsider", HttpMethod.Get, "/api/collections/$collectionId/server-folders").status)
        assertEquals(HttpStatusCode.NotFound, send("editor", HttpMethod.Get, "/api/collections/$collectionId/server-folders?root=0&path=..").status)
    }

    @Test
    fun `a server folder is previewed and imported with its subfolders, and its files stay as they were`() = runBlocking {
        val folder = """"serverFolder":{"root":"0","path":"Letters"},"recursive":true"""
        val shown = send("editor", HttpMethod.Post, "/api/imports/preview", """{"collection":"$collectionId",$folder,"method":"none"}""")
        assertEquals(HttpStatusCode.OK, shown.status, shown.bodyAsText())
        val preview = json(shown.bodyAsText())
        assertEquals(
            listOf("Archive/Letters/brev.txt", "Archive/Letters/1950/kort.txt").sorted(),
            preview["files"]!!.jsonArray.map { it.jsonObject["path"]!!.jsonPrimitive.content }.sorted(),
            "files are named inside the server folder, not by the server's own path",
        )
        val hash = preview["previewHash"]!!.jsonPrimitive.content
        val started = send(
            "editor", HttpMethod.Post, "/api/imports",
            """{"collection":"$collectionId",$folder,"method":"none","previewHash":"$hash","requestId":"${UUID.randomUUID()}"}""",
        )
        assertEquals(HttpStatusCode.Accepted, started.status, started.bodyAsText())
        val jobId = json(started.bodyAsText())["job"]!!.jsonObject["id"]!!.jsonPrimitive.content
        withTimeout(30_000) {
            while (json(send("editor", HttpMethod.Get, "/api/jobs/$jobId").bodyAsText())["job"]!!.jsonObject["state"]!!.jsonPrimitive.content != "COMPLETE") delay(50)
        }
        val names = harness.context.documents.listByCollection(CollectionId(collectionId), 10, 0).map { it.originalFilename }.sorted()
        assertEquals(listOf("brev.txt", "kort.txt"), names)
        assertEquals("Ett brev om hamnen.\n", Files.readString(archive.resolve("Letters/brev.txt")))

        val notRecursive = send("editor", HttpMethod.Post, "/api/imports/preview", """{"collection":"$collectionId","serverFolder":{"root":"0","path":"Letters"},"method":"none"}""")
        assertEquals(1, json(notRecursive.bodyAsText())["files"]!!.jsonArray.size, "without subfolders only the folder's own files")
    }

    @Test
    fun `a subfolder the server cannot read is named in the preview and the rest is offered`() = runBlocking {
        val locked = Files.createDirectory(archive.resolve("Letters/locked"))
        Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("---------"))
        try {
            assumeFalse(Files.isReadable(locked), "this user reads every folder")
            val shown = send(
                "editor", HttpMethod.Post, "/api/imports/preview",
                """{"collection":"$collectionId","serverFolder":{"root":"0","path":"Letters"},"recursive":true,"method":"none"}""",
            )

            assertEquals(HttpStatusCode.OK, shown.status, shown.bodyAsText())
            val preview = json(shown.bodyAsText())
            assertEquals(2, preview["files"]!!.jsonArray.size)
            assertEquals(
                listOf("Archive/Letters/locked"),
                preview["unreadableFolders"]?.jsonArray?.map { it.jsonPrimitive.content },
            )
        } finally {
            Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("rwx------"))
        }
    }

    @Test
    fun `a server folder import names exactly one source inside a root`() = runBlocking {
        val upload = harness.client.request(harness.url + "/api/collections/$collectionId/uploads") {
            method = HttpMethod.Post
            header(HttpHeaders.Authorization, "Bearer ${tokens.getValue("editor")}")
            header(UPLOAD_FILENAME_HEADER, "a.txt")
            contentType(ContentType.Application.OctetStream)
            setBody("A.\n".toByteArray())
        }
        val uploadId = json(upload.bodyAsText())["uploadId"]!!.jsonPrimitive.content
        val both = send("editor", HttpMethod.Post, "/api/imports/preview", """{"collection":"$collectionId","uploads":["$uploadId"],"serverFolder":{"root":"0","path":""},"method":"none"}""")
        assertEquals(HttpStatusCode.BadRequest, both.status, both.bodyAsText())
        val neither = send("editor", HttpMethod.Post, "/api/imports/preview", """{"collection":"$collectionId","method":"none"}""")
        assertEquals(HttpStatusCode.BadRequest, neither.status, neither.bodyAsText())
        for (path in listOf("..", "../secret.txt", "Missing")) {
            val outside = send("editor", HttpMethod.Post, "/api/imports/preview", """{"collection":"$collectionId","serverFolder":{"root":"0","path":"$path"},"method":"none"}""")
            assertEquals(HttpStatusCode.NotFound, outside.status, "$path: ${outside.bodyAsText()}")
        }
        val reader = send("reader", HttpMethod.Post, "/api/imports/preview", """{"collection":"$collectionId","serverFolder":{"root":"0","path":""},"method":"none"}""")
        assertEquals(HttpStatusCode.Forbidden, reader.status)
    }
}
