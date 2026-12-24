package infoscry.llm

import infoscry.storage.Database
import infoscry.storage.LlmProfileStore
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonObject

/** What the tool-calling check sends: current Anthropic models refuse a request that forces a tool. */
class LlmCapabilityProbeServiceTest {

    private val directory = Files.createTempDirectory("infoscry-probe")
    private val database = Database(directory.resolve("state.db"))

    @AfterTest
    fun close() {
        database.close()
        directory.toFile().deleteRecursively()
    }

    @Test
    fun `the Anthropic tool check offers the tool without forcing it`() = runBlocking {
        val tool = """data: {"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"c","name":"ping","input":{}}}""" + "\n\n" +
            """data: {"type":"content_block_stop","index":0}""" + "\n\n"
        val end = """data: {"type":"message_stop"}""" + "\n\n"
        FakeOpenAiServer(listOf(FakeOpenAiResponse(stream = true, body = end), FakeOpenAiResponse(stream = true, body = tool + end))).use { server ->
            val measured = LlmCapabilityProbeService(LlmProfileStore(database), { null }).probe(
                LlmProfile("id", "a", LlmProvider.ANTHROPIC, "m", 20000, 4096, 0.0, 0.0, 0.0, true, endpoint = server.url),
            )

            assertTrue(measured.toolCallingSupported)
            val sent = LlmJson.parseToJsonElement(server.requestBodies.last()).jsonObject
            assertEquals(null, sent["tool_choice"])
            assertTrue("ping" in sent.getValue("tools").toString())
        }
    }
}
