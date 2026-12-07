package infoscry.server

import infoscry.jobs.RescanHarness
import infoscry.domain.DocumentStatus
import io.ktor.client.statement.HttpResponse
import io.ktor.client.request.request
import io.ktor.client.request.header
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlinx.coroutines.runBlocking

/** The rescan HTTP boundary: method-bound previews, idempotent admission and restartable replacement. */
class OcrRoutesTest {
    private lateinit var dataDir: Path
    private lateinit var harness: ApiTestServer
    private lateinit var picture: RescanHarness.Picture

    @BeforeTest
    fun startServer() {
        dataDir = Files.createTempDirectory("infoscry-ocr-routes")
        var archive: Path? = null
        RescanHarness(dataDir).use { seeded ->
            picture = seeded.importPicture("first reading")
            archive = seeded.archiveDir
        }
        harness = ApiTestServer(archive!!, rescanEmbedder = { true })
    }

    @AfterTest
    fun stopServer() {
        harness.close()
        dataDir.toFile().deleteRecursively()
    }

    private val prefix: String get() = "/api/collections/default/documents/${picture.documentId.value}/ocr"

    private suspend fun preview(method: String = "tesseract"): HttpResponse =
        harness.request(HttpMethod.Post, "$prefix/preview", """{"method":"$method"}""", Credential.CSRF)

    private suspend fun previewBody(body: String): HttpResponse =
        harness.request(HttpMethod.Post, "$prefix/preview", body, Credential.CSRF)

    private suspend fun previewId(method: String = "tesseract"): String {
        val response = preview(method)
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return Regex(""""previewId":"([^"]+)"""").find(response.bodyAsText())!!.groupValues[1]
    }

    private suspend fun admit(previewId: String, requestId: String): HttpResponse =
        harness.request(
            HttpMethod.Post,
            "$prefix/rescan",
            """{"previewId":"$previewId","requestId":"$requestId"}""",
            Credential.CSRF,
        )

    private suspend fun operationId(response: HttpResponse): String =
        Regex(""""operationId":"([^"]+)"""").find(response.bodyAsText())!!.groupValues[1]

    @Test
    fun `a rescan saves its entity extraction choice for the operation and refuses one that could never start`() = runBlocking {
        harness.context.llm.create(
            infoscry.llm.LlmProfile(
                id = "entity-profile", name = "entities", provider = infoscry.llm.LlmProvider.OPENAI_COMPATIBLE, model = "fake",
                contextWindow = 32_000, maxOutputTokens = 4_000, inputPricePerMillion = 1.0, outputPricePerMillion = 2.0,
                cacheReadPricePerMillion = 0.0, enabled = true, endpoint = "http://127.0.0.1:1", apiKeyEnvironmentVariable = null,
            ),
        )
        val shown = previewId()
        suspend fun admitWith(choice: String, requestId: String) = harness.request(
            HttpMethod.Post,
            "$prefix/rescan",
            """{"previewId":"$shown","requestId":"$requestId","entityExtraction":$choice}""",
            Credential.CSRF,
        )

        val refused = admitWith("""{"profileId":"entity-profile","approvedUnits":0}""", "entities-none")
        assertEquals(HttpStatusCode.BadRequest, refused.status, refused.bodyAsText())

        val admitted = admitWith("""{"profileId":"entity-profile","approvedUnits":1}""", "entities-ok")
        assertEquals(HttpStatusCode.Accepted, admitted.status, admitted.bodyAsText())
        val followup = harness.context.entityStore.followup(operationId(admitted))
        assertEquals("entity-profile", followup?.profileId)
        assertEquals(1, followup?.approvedUnits)
    }

    @Test
    fun `preview records the selected method and page count without an approval step`() = runBlocking {
        val response = preview()
        val body = response.bodyAsText()

        assertEquals(HttpStatusCode.OK, response.status, body)
        assertContains(body, "\"pageTotal\":1")
        assertContains(body, "\"externalPageUpperBound\":1")
        assertContains(body, "\"engine\":\"TESSERACT\"")
        assertFalse(body.contains("approvalRequired"), "a confirmed reading has no mid-run approval phase")
        assertFalse(body.contains("appKeyEnvironmentVariable"), "a preview never names key material")
    }

    @Test
    fun `preview returns its normalized explicit selection and admission freezes it on the operation`() = runBlocking {
        val response = previewBody("""{"method":"tesseract","selection":{"mode":"explicit","ordinals":[0,0]}}""")
        val body = response.bodyAsText()

        assertEquals(HttpStatusCode.OK, response.status, body)
        assertContains(body, "\"selection\":{\"mode\":\"explicit\",\"ordinals\":[0]}")
        val previewId = Regex(""""previewId":"([^"]+)"""").find(body)!!.groupValues[1]

        val first = admit(previewId, "selection-request")
        val replay = admit(previewId, "selection-request")

        assertEquals(HttpStatusCode.Accepted, first.status, first.bodyAsText())
        assertContains(first.bodyAsText(), "\"selection\":{\"mode\":\"explicit\",\"ordinals\":[0]}")
        assertEquals(operationId(first), operationId(replay))
        assertContains(replay.bodyAsText(), "\"selection\":{\"mode\":\"explicit\",\"ordinals\":[0]}")
    }

    @Test
    fun `empty and out of range explicit selections are rejected before preview admission`() = runBlocking {
        val empty = previewBody("""{"method":"tesseract","selection":{"mode":"explicit","ordinals":[]}}""")
        val outside = previewBody("""{"method":"tesseract","selection":{"mode":"explicit","ordinals":[1]}}""")
        val negative = previewBody("""{"method":"tesseract","selection":{"mode":"explicit","ordinals":[-1]}}""")
        val fractional = previewBody("""{"method":"tesseract","selection":{"mode":"explicit","ordinals":[0.5]}}""")

        assertEquals(HttpStatusCode.BadRequest, empty.status, empty.bodyAsText())
        assertEquals(HttpStatusCode.BadRequest, outside.status, outside.bodyAsText())
        assertEquals(HttpStatusCode.BadRequest, negative.status, negative.bodyAsText())
        assertEquals(HttpStatusCode.BadRequest, fractional.status, fractional.bodyAsText())
    }

    @Test
    fun `an explicit preview is rejected when the managed document hash changes before admission`() = runBlocking {
        val response = previewBody(
            """{"method":"tesseract","selection":{"mode":"explicit","ordinals":[0]}}""",
        )
        val previewId = Regex(""""previewId":"([^"]+)"""").find(response.bodyAsText())!!.groupValues[1]
        harness.context.database.transaction { connection ->
            connection.prepareStatement("UPDATE documents SET sha256 = ? WHERE id = ?").use { statement ->
                statement.setString(1, "c".repeat(64))
                statement.setString(2, picture.documentId.value)
                assertEquals(1, statement.executeUpdate())
            }
        }

        val admission = admit(previewId, "stale-hash-explicit")

        assertEquals(HttpStatusCode.Conflict, admission.status, admission.bodyAsText())
        assertContains(admission.bodyAsText(), "STALE_RESCAN_PREVIEW")
        assertEquals(emptyList(), harness.context.ocrOperations.operations(picture.documentId))
    }

    @Test
    fun `an explicit preview is rejected when the active base revision changes before admission`() = runBlocking {
        val response = previewBody(
            """{"method":"tesseract","selection":{"mode":"explicit","ordinals":[0]}}""",
        )
        val previewId = Regex(""""previewId":"([^"]+)"""").find(response.bodyAsText())!!.groupValues[1]
        harness.context.database.transaction { connection ->
            connection.prepareStatement("DELETE FROM document_active_revisions WHERE document_id = ?").use { statement ->
                statement.setString(1, picture.documentId.value)
                assertEquals(1, statement.executeUpdate())
            }
        }

        val admission = admit(previewId, "stale-base-explicit")

        assertEquals(HttpStatusCode.Conflict, admission.status, admission.bodyAsText())
        assertContains(admission.bodyAsText(), "STALE_RESCAN_PREVIEW")
        assertEquals(emptyList(), harness.context.ocrOperations.operations(picture.documentId))
    }

    @Test
    fun `a rescan is admitted durably and repeating its request returns the same operation`() = runBlocking {
        val previewId = previewId()
        val first = admit(previewId, "same-request")
        val firstId = operationId(first)
        val replay = admit(previewId, "same-request")

        assertEquals(HttpStatusCode.Accepted, first.status, first.bodyAsText())
        assertEquals(HttpStatusCode.Accepted, replay.status, replay.bodyAsText())
        assertEquals(firstId, operationId(replay))
        assertContains(first.bodyAsText(), "\"requestId\":\"same-request\"")
    }

    @Test
    fun `a new request replaces a live operation and preserves its published revision`() = runBlocking {
        val originalRevision = harness.context.revisions.activeRevisionId(picture.documentId)
        val first = admit(previewId(), "first-request")
        assertEquals(HttpStatusCode.Accepted, first.status, first.bodyAsText())
        val firstId = operationId(first)

        val explicitPreview = previewBody(
            """{"method":"tesseract","selection":{"mode":"explicit","ordinals":[0]}}""",
        )
        val explicitPreviewId = Regex(""""previewId":"([^"]+)"""")
            .find(explicitPreview.bodyAsText())!!.groupValues[1]
        val replacement = admit(explicitPreviewId, "second-request")
        assertEquals(HttpStatusCode.Accepted, replacement.status, replacement.bodyAsText())
        val secondId = operationId(replacement)

        assertNotEquals(firstId, secondId)
        assertEquals("CANCELLED", harness.context.ocrOperations.operation(firstId)?.stage?.name)
        assertEquals(secondId, harness.context.ocrOperations.activeOperation(picture.documentId)?.operationId)
        assertContains(replacement.bodyAsText(), "\"selection\":{\"mode\":\"explicit\",\"ordinals\":[0]}")
        assertEquals(originalRevision, harness.context.revisions.activeRevisionId(picture.documentId))
    }

    @Test
    fun `a rescan under someone else's running operation answers with that operation`() = runBlocking {
        val first = admit(previewId(), "admin-request")
        assertEquals(HttpStatusCode.Accepted, first.status, first.bodyAsText())
        val firstId = operationId(first)
        val erik = TestAccounts.ensureUser(harness.context, "erik")
        harness.context.memberships.put(infoscry.domain.CollectionId("default"), erik.id, infoscry.account.CollectionRole.EDITOR, harness.admin.id)
        val token = harness.context.accounts.createToken(erik.id, "tests", null).value
        suspend fun asErik(path: String, body: String) = harness.client.request(harness.url + path) {
            method = HttpMethod.Post
            header(io.ktor.http.HttpHeaders.Authorization, "Bearer $token")
            header(io.ktor.http.HttpHeaders.ContentType, "application/json")
            setBody(body)
        }

        val erikPreview = asErik("$prefix/preview", """{"method":"tesseract"}""")
        val erikPreviewId = Regex(""""previewId":"([^"]+)"""").find(erikPreview.bodyAsText())!!.groupValues[1]
        val answered = asErik("$prefix/rescan", """{"previewId":"$erikPreviewId","requestId":"erik-request"}""")

        assertEquals(HttpStatusCode.Accepted, answered.status, answered.bodyAsText())
        assertEquals(firstId, operationId(answered), "the running operation is the answer, not replaced")
        assertEquals(firstId, harness.context.ocrOperations.activeOperation(picture.documentId)?.operationId)
    }

    @Test
    fun `cancelling a queued rescan twice leaves its published text and records cancelled status`() = runBlocking {
        val originalRevision = harness.context.revisions.activeRevisionId(picture.documentId)
        val admitted = admit(previewId(), "queued-cancel")
        assertEquals(HttpStatusCode.Accepted, admitted.status, admitted.bodyAsText())
        val operationId = operationId(admitted)
        val cancelPath = "$prefix/operations/$operationId/cancel"

        val first = harness.request(HttpMethod.Post, cancelPath, credential = Credential.CSRF)
        val replay = harness.request(HttpMethod.Post, cancelPath, credential = Credential.CSRF)

        assertEquals(HttpStatusCode.OK, first.status, first.bodyAsText())
        assertEquals(HttpStatusCode.OK, replay.status, replay.bodyAsText())
        assertContains(replay.bodyAsText(), "\"stage\":\"CANCELLED\"")
        assertEquals(DocumentStatus.CANCELLED, harness.context.documents.get(picture.documentId)?.status)
        assertEquals(originalRevision, harness.context.revisions.activeRevisionId(picture.documentId))

        val nextPreview = previewBody(
            """{"method":"tesseract","selection":{"mode":"explicit","ordinals":[0]}}""",
        )
        assertEquals(HttpStatusCode.OK, nextPreview.status, nextPreview.bodyAsText())
        val nextPreviewId = Regex(""""previewId":"([^"]+)"""")
            .find(nextPreview.bodyAsText())!!.groupValues[1]
        val nextStart = admit(nextPreviewId, "after-stopped-run")

        assertEquals(HttpStatusCode.Accepted, nextStart.status, nextStart.bodyAsText())
        assertContains(nextStart.bodyAsText(), "\"selection\":{\"mode\":\"explicit\",\"ordinals\":[0]}")
        assertEquals(operationId(nextStart), harness.context.ocrOperations.activeOperation(picture.documentId)?.operationId)
    }

    @Test
    fun `reusing a request id for another preview is a conflict`() = runBlocking {
        assertEquals(HttpStatusCode.Accepted, admit(previewId(), "reused").status)

        val anotherMode = previewBody(
            """{"method":"tesseract","selection":{"mode":"explicit","ordinals":[0]}}""",
        )
        val conflicting = admit(
            Regex(""""previewId":"([^"]+)"""").find(anotherMode.bodyAsText())!!.groupValues[1],
            "reused",
        )

        assertEquals(HttpStatusCode.Conflict, conflicting.status, conflicting.bodyAsText())
        assertContains(conflicting.bodyAsText(), "OCR_REQUEST_CONFLICT")
    }

    @Test
    fun `an unavailable method is reported with its reason and invalid ids are bad requests`() = runBlocking {
        val unavailable = preview("llm:missing-profile")
        val invalid = preview("llm:")

        assertEquals(HttpStatusCode.Conflict, unavailable.status, unavailable.bodyAsText())
        assertContains(unavailable.bodyAsText(), "METHOD_UNAVAILABLE")
        assertEquals(HttpStatusCode.BadRequest, invalid.status, invalid.bodyAsText())
    }

    @Test
    fun `an unknown document remains not found`() = runBlocking {
        val response = harness.request(
            HttpMethod.Post,
            "/api/collections/default/documents/does-not-exist/ocr/preview",
            """{"method":"tesseract"}""",
            Credential.CSRF,
        )

        assertEquals(HttpStatusCode.NotFound, response.status, response.bodyAsText())
        assertContains(response.bodyAsText(), "NOT_FOUND")
    }
}
