package infoscry.jobs

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ServerFoldersTest {

    private lateinit var directory: Path
    private lateinit var archive: Path
    private lateinit var folders: ServerFolders

    @BeforeTest
    fun create() {
        directory = Files.createTempDirectory("infoscry-server-folders")
        archive = Files.createDirectories(directory.resolve("Archive"))
        Files.createDirectories(archive.resolve("Letters/1950"))
        Files.createDirectories(archive.resolve("Reports"))
        Files.createDirectories(archive.resolve(".hidden"))
        Files.writeString(archive.resolve("index.pdf"), "index")
        Files.writeString(archive.resolve(".DS_Store"), "x")
        Files.writeString(archive.resolve("Letters/a.txt"), "a")
        folders = ServerFolders.of("$archive${java.io.File.pathSeparator}${directory.resolve("missing")}")
    }

    @AfterTest
    fun remove() {
        directory.toFile().deleteRecursively()
    }

    @Test
    fun `the configured folders that exist are the roots, named by their folder`() {
        assertEquals(listOf(ServerFolderRoot("0", "Archive")), folders.roots())
        assertEquals(emptyList(), ServerFolders.of(null).roots())
        assertEquals(emptyList(), ServerFolders.of("relative/path").roots(), "only absolute paths are roots")
    }

    @Test
    fun `a folder lists its visible subfolders and counts its visible files`() {
        val top = folders.list("0", "")
        assertEquals(listOf(ServerFolderEntry("Letters", "Letters"), ServerFolderEntry("Reports", "Reports")), top.folders)
        assertEquals(1, top.files)
        val letters = folders.list("0", "Letters")
        assertEquals(listOf(ServerFolderEntry("1950", "Letters/1950")), letters.folders)
        assertEquals(1, letters.files)
    }

    @Test
    fun `a folder resolves to its real path inside its root`() {
        assertEquals(archive.resolve("Letters").toRealPath(), folders.resolve("0", "Letters"))
        assertEquals(archive.toRealPath(), folders.resolve("0", ""))
        assertEquals("Archive/Letters/a.txt", folders.displayPath(archive.resolve("Letters/a.txt").toRealPath()))
    }

    @Test
    fun `nothing outside a root can be named`() {
        val outside = Files.createDirectories(directory.resolve("Private"))
        Files.createSymbolicLink(archive.resolve("Link"), outside)
        for ((root, path) in listOf("0" to "..", "0" to "../Private", "0" to "Link", "1" to "", "x" to "", "0" to "Missing", "0" to "/etc", "0" to "index.pdf")) {
            assertFailsWith<ServerFolderNotFoundException>("$root:$path") { folders.resolve(root, path) }
        }
        assertTrue(folders.list("0", "").folders.none { it.name == "Link" }, "a link is not listed as a folder")
    }

    @Test
    fun `an import path is allowed only inside a root`() {
        folders.requireAllowed(listOf(archive.resolve("Letters").toString()))
        assertFailsWith<ImportPathNotAllowedException> { folders.requireAllowed(listOf(directory.toString())) }
        assertFailsWith<ImportPathNotAllowedException> { ServerFolders.of(null).requireAllowed(listOf(archive.toString())) }
    }
}
