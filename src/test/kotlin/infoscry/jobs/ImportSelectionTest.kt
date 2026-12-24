package infoscry.jobs

import infoscry.extract.ExtractorRegistry
import infoscry.extract.MediaTypeDetector
import infoscry.extract.TextualFallbackExtractor
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeFalse

/** The order of the selection seam: collection ignore list, then include or exclude, then what the bytes are. */
class ImportSelectionTest {

    private lateinit var directory: Path
    private val selection = ImportSelection(MediaTypeDetector(), ExtractorRegistry(emptyList(), TextualFallbackExtractor()))

    @BeforeTest
    fun createDirectory() {
        directory = Files.createTempDirectory("infoscry-selection")
    }

    @AfterTest
    fun removeDirectory() {
        directory.toFile().deleteRecursively()
    }

    @Test
    fun `the ignore list is decided first, before the extension filter and before any content is read`() {
        // A path that exists but cannot be inspected as a file is admitted by the content step ("unreadable files are
        // admitted"), so a false answer for it can only come from a step that ran before the content step.
        val uninspectable = directory.resolve("scratch.tmp").also { Files.createDirectory(it) }
        val ignore = IgnorePatterns.of(listOf("*.tmp"))
        val include = ExtensionFilter.of(include = listOf("tmp"), exclude = emptyList())

        assertFalse(selection.admits(uninspectable, "scratch.tmp", exists = true, ignore, include))
        assertTrue(
            selection.admits(uninspectable, "scratch.tmp", exists = true, IgnorePatterns.NONE, include),
            "without the ignore list the same file passes the filter and is admitted by the content step",
        )
    }

    @Test
    fun `an ignored missing source is skipped and does not become a missing-source item`() {
        val gone = directory.resolve(".DS_Store")

        assertFalse(selection.admits(gone, ".DS_Store", exists = false, IgnorePatterns.of(IgnorePatterns.DEFAULTS), ExtensionFilter.NONE))
        assertTrue(selection.admits(gone, ".DS_Store", exists = false, IgnorePatterns.NONE, ExtensionFilter.NONE))
    }

    @Test
    fun `the extension filter still applies to a file the ignore list keeps`() {
        val exclude = ExtensionFilter.of(include = emptyList(), exclude = listOf("log"))

        assertFalse(selection.admits(directory.resolve("a.log"), "a.log", exists = false, IgnorePatterns.of(listOf("*.tmp")), exclude))
    }

    @Test
    fun `a folder that cannot be read is left out and the rest of the tree is found`() {
        Files.writeString(directory.resolve("a.txt"), "a")
        Files.writeString(Files.createDirectory(directory.resolve("z")).resolve("b.txt"), "b")
        withUnreadable(Files.createDirectory(directory.resolve("locked"))) {
            val found = selection.walk(directory, recursive = true, IgnorePatterns.NONE)

            assertEquals(listOf("a.txt", "z/b.txt"), found.map { it.relativePath })
        }
    }

    @Test
    fun `a walked folder that itself cannot be read is an error, not an empty folder`() {
        withUnreadable(Files.createDirectory(directory.resolve("locked"))) { locked ->
            assertFailsWith<IOException> { selection.walk(locked, recursive = true, IgnorePatterns.NONE) }
        }
    }

    private fun withUnreadable(folder: Path, block: (Path) -> Unit) {
        Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("---------"))
        try {
            assumeFalse(Files.isReadable(folder), "this user reads every folder")
            block(folder)
        } finally {
            Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("rwx------"))
        }
    }
}
