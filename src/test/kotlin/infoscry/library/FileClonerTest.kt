package infoscry.library

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FileClonerTest {

    private lateinit var directory: Path

    @BeforeTest
    fun create() {
        directory = Files.createTempDirectory("infoscry-clone")
    }

    @AfterTest
    fun remove() {
        directory.toFile().deleteRecursively()
    }

    @Test
    fun `a clone on APFS has the source's bytes and leaves the source as it was`() {
        val source = Files.writeString(directory.resolve("report.pdf"), "the report")
        val target = directory.resolve("copy.part")

        val cloned = FileCloner.clone(source, target)

        if (System.getProperty("os.name").startsWith("Mac")) assertTrue(cloned, "the temporary directory of a Mac is APFS")
        if (cloned) {
            assertContentEquals("the report".toByteArray(), Files.readAllBytes(target))
            Files.writeString(target, "changed")
            assertEquals("the report", Files.readString(source), "a clone shares no writes with its source")
        }
    }

    @Test
    fun `a clone never replaces an existing file and a missing source is no clone`() {
        val source = Files.writeString(directory.resolve("a.txt"), "a")
        val existing = Files.writeString(directory.resolve("b.txt"), "b")

        assertFalse(FileCloner.clone(source, existing))
        assertEquals("b", Files.readString(existing))
        assertFalse(FileCloner.clone(directory.resolve("missing.txt"), directory.resolve("c.txt")))
        assertFalse(Files.exists(directory.resolve("c.txt")))
    }
}
