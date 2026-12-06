package infoscry.server

import infoscry.EXTERNAL_TAG
import infoscry.account.CollectionRole
import infoscry.chunk.Chunker
import infoscry.chunk.WhitespaceTokenCounter
import infoscry.domain.CollectionId
import infoscry.domain.JobType
import infoscry.embedding.QueryEmbedder
import infoscry.embedding.TestDocumentEmbedder
import infoscry.jobs.Harness
import infoscry.jobs.ImportJobHandler
import infoscry.jobs.SingleLargeUnit
import infoscry.llm.FakeOpenAiResponse
import infoscry.llm.FakeOpenAiServer
import infoscry.llm.LlmProfile
import infoscry.llm.LlmProvider
import java.nio.file.Files
import java.nio.file.Paths
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import org.junit.jupiter.api.Tag

/**
 * Real Chromium and HTTP against a disposable archive and a local fake provider: an editor extracts people, places and
 * events, merges a same-name entity, confirms a mention and follows a line to its source; a reader changes nothing.
 */
@Tag(EXTERNAL_TAG)
class EntitiesBrowserAcceptanceTest {

    @Test
    fun `an editor extracts, merges, confirms and follows a line while a reader only reads`() {
        val tempDir = Files.createTempDirectory("infoscry-entities-browser-")
        try {
            val texts = listOf(
                "letter.txt" to "Anna Berg met Per Ek at the station.",
                "memo.txt" to "Later Anna Berg met Per Ek again by the harbour.",
            )
            Harness(tempDir).use { importer ->
                texts.forEach { (name, text) -> importer.importDurably(listOf(importer.writeText(name, text)), SingleLargeUnit(text)) }
            }
            FakeOpenAiServer(listOf(extraction())).use { fake ->
                ApiTestServer(tempDir.resolve("data"), queryEmbedder = { QueryEmbedder { VECTOR.copyOf() } }).use { harness ->
                    val context = harness.context
                    ImportJobHandler.attachTo(
                        context,
                        documentEmbedder = { TestDocumentEmbedder() },
                        chunker = Chunker(WhitespaceTokenCounter(prefixTokens = 2, specialTokens = 1)),
                    )
                    context.llm.create(
                        LlmProfile(
                            id = "browser-entities", name = "Fake entities", provider = LlmProvider.OPENAI_COMPATIBLE, model = "fake-chat",
                            contextWindow = 32_000, maxOutputTokens = 4_000, inputPricePerMillion = 0.0, outputPricePerMillion = 0.0,
                            cacheReadPricePerMillion = 0.0, enabled = true, endpoint = fake.url, apiKeyEnvironmentVariable = "PATH",
                        ),
                    )
                    val collection = CollectionId("default")
                    val editor = TestAccounts.ensureUser(context, "editor")
                    val reader = TestAccounts.ensureUser(context, "reader")
                    context.memberships.put(collection, editor.id, CollectionRole.EDITOR, harness.admin.id)
                    context.memberships.put(collection, reader.id, CollectionRole.READER, harness.admin.id)
                    val editorCookie = runBlocking { TestAccounts.signIn(harness.client, harness.url, "editor") }.first
                    val readerCookie = runBlocking { TestAccounts.signIn(harness.client, harness.url, "reader") }.first

                    run(harness.url, editorCookie, readerCookie)

                    assertEquals(1, context.jobs.list(20).count { it.type == JobType.ENTITY_EXTRACTION })
                    assertEquals(2, fake.requests.count { it.path.endsWith("/chat/completions") }, "one request per unit")
                    val bodies = fake.requestBodies.joinToString("\n")
                    assertTrue(bodies.contains("Anna Berg met Per Ek"), "the unit text was sent")
                }
            }
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    private fun run(url: String, editorCookie: String, readerCookie: String) {
        val script = Paths.get(System.getProperty("user.dir"), "web", "e2e", "entities-browser-acceptance.mjs")
        val outputFile = Files.createTempFile("infoscry-entities-browser-", ".log")
        try {
            val process = ProcessBuilder("node", script.toString())
                .directory(script.parent.toFile())
                .redirectErrorStream(true)
                .redirectOutput(outputFile.toFile())
                .apply {
                    environment()["BASE_URL"] = url
                    environment()["INFOSCRY_SESSION_COOKIE"] = editorCookie
                    environment()["READER_SESSION_COOKIE"] = readerCookie
                }
                .start()
            if (!process.waitFor(240, TimeUnit.SECONDS)) {
                process.destroyForcibly().waitFor(5, TimeUnit.SECONDS)
                error("Entities browser acceptance timed out: ${Files.readString(outputFile)}")
            }
            check(process.exitValue() == 0) { "Entities browser acceptance failed: ${Files.readString(outputFile)}" }
        } finally {
            Files.deleteIfExists(outputFile)
        }
    }

    /** The same answer for every unit: both texts say Anna Berg met Per Ek, dated in the relation. */
    private fun extraction(): FakeOpenAiResponse {
        val excerpt = JsonPrimitive("Anna Berg met Per Ek")
        val answer = buildJsonObject {
            put(
                "mentions",
                buildJsonArray {
                    add(buildJsonObject { put("type", JsonPrimitive("PERSON")); put("name", JsonPrimitive("Anna Berg")); put("excerpt", excerpt) })
                    add(buildJsonObject { put("type", JsonPrimitive("PERSON")); put("name", JsonPrimitive("Per Ek")); put("excerpt", excerpt) })
                },
            )
            put(
                "relations",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("subject", JsonPrimitive(0))
                            put("object", JsonPrimitive(1))
                            put("label", JsonPrimitive("met"))
                            put("excerpt", excerpt)
                            put(
                                "time",
                                buildJsonObject {
                                    put("text", JsonPrimitive("28 February 1986"))
                                    put("dateFrom", JsonPrimitive("1986-02-28"))
                                    put("dateTo", JsonPrimitive("1986-02-28"))
                                    put("precision", JsonPrimitive("DAY"))
                                },
                            )
                        },
                    )
                },
            )
        }.toString()
        val body = buildJsonObject {
            put(
                "choices",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("message", buildJsonObject { put("role", JsonPrimitive("assistant")); put("content", JsonPrimitive(answer)) })
                            put("finish_reason", JsonPrimitive("stop"))
                        },
                    )
                },
            )
            put("usage", buildJsonObject { put("prompt_tokens", JsonPrimitive(200)); put("completion_tokens", JsonPrimitive(80)) })
        }.toString()
        return FakeOpenAiResponse(body = body)
    }

    companion object {
        private val VECTOR = FloatArray(768) { if (it == 0) 1f else 0f }
    }
}
