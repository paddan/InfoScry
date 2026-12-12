package infoscry.jobs

import infoscry.domain.ApiFaultException
import infoscry.domain.ApiStatus
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import kotlinx.serialization.Serializable

/** A folder the server's administrator made available for importing, by its position in the list and its name. */
@Serializable
data class ServerFolderRoot(val id: String, val name: String)

/** A subfolder: [path] is relative to its root, with `/` between names. */
@Serializable
data class ServerFolderEntry(val name: String, val path: String)

/** What one server folder holds: its visible subfolders, and how many visible files lie directly in it. */
data class ServerFolderListing(val folders: List<ServerFolderEntry>, val files: Int)

/** A server folder that is not configured, does not exist, or lies outside its root; all look the same. */
class ServerFolderNotFoundException : ApiFaultException(
    ApiStatus.NOT_FOUND,
    "SERVER_FOLDER_NOT_FOUND",
    "no such server folder",
)

/**
 * The folders on the server that imports may read in place of uploads, named by `INFOSCRY_SERVER_FOLDERS`.
 *
 * Only the administrator who sets the variable decides what is readable; a person importing picks a root and a
 * folder below it, never a server path. Every path is judged by its real path with links resolved, so nothing
 * outside a root can be named, also not through a link. The files are only read: the import keeps its own managed
 * copy, cloned when the library is on the same APFS volume.
 */
class ServerFolders private constructor(private val roots: List<Path>) {

    fun roots(): List<ServerFolderRoot> = roots.mapIndexed { index, root -> ServerFolderRoot(index.toString(), root.fileName.toString()) }

    /** The visible subfolders of [path] in root [rootId], and the number of visible files directly in it. */
    fun list(rootId: String, path: String): ServerFolderListing {
        val root = rootOf(rootId)
        val folder = resolve(rootId, path)
        val folders = mutableListOf<ServerFolderEntry>()
        var files = 0
        Files.list(folder).use { entries ->
            entries.forEach { entry ->
                val name = entry.fileName.toString()
                if (name.startsWith(".")) return@forEach
                when {
                    Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS) ->
                        folders += ServerFolderEntry(name, root.relativize(entry).joinToString("/"))
                    Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS) -> files++
                }
            }
        }
        return ServerFolderListing(folders.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name }), files)
    }

    /** The real path of folder [path] in root [rootId]; anything else is [ServerFolderNotFoundException]. */
    fun resolve(rootId: String, path: String): Path {
        val root = rootOf(rootId)
        if (path.startsWith("/") || path.startsWith("\\")) throw ServerFolderNotFoundException()
        val named = runCatching { root.resolve(path).normalize() }.getOrNull() ?: throw ServerFolderNotFoundException()
        val real = runCatching { named.toRealPath() }.getOrNull() ?: throw ServerFolderNotFoundException()
        if (!real.startsWith(root) || !Files.isDirectory(real)) throw ServerFolderNotFoundException()
        return real
    }

    /** Refuses unless every one of [paths] lies inside a root. */
    fun requireAllowed(paths: List<String>) {
        paths.forEach { raw -> if (rootContaining(raw) == null) throw ImportPathNotAllowedException() }
    }

    /** Whether [raw] lies inside a root. */
    fun contains(raw: String): Boolean = rootContaining(raw) != null

    /** [path] as a person knows it: the root's name, then the path below it. */
    fun displayPath(path: Path): String? {
        val root = roots.firstOrNull { path.startsWith(it) } ?: return null
        return (listOf(root.fileName.toString()) + root.relativize(path).map { it.toString() }).filter { it.isNotEmpty() }.joinToString("/")
    }

    private fun rootContaining(raw: String): Path? {
        val path = runCatching { Path.of(raw) }.getOrNull()?.takeIf { it.isAbsolute } ?: return null
        val real = runCatching { path.toRealPath() }.getOrNull() ?: return null
        return roots.firstOrNull { real.startsWith(it) }
    }

    private fun rootOf(rootId: String): Path = rootId.toIntOrNull()?.let { roots.getOrNull(it) } ?: throw ServerFolderNotFoundException()

    companion object {
        const val VARIABLE = "INFOSCRY_SERVER_FOLDERS"

        /** Where `INFOSCRY_SERVER_FOLDERS` comes from; tests replace it. */
        @Volatile
        var fromEnvironment: () -> String? = { System.getenv(VARIABLE) }

        fun configured(): ServerFolders = of(fromEnvironment())

        /**
         * The folders [value] names, separated by `:`. A folder that is not absolute or does not exist is left out,
         * so a disconnected disk makes its folder disappear rather than stopping the server.
         */
        fun of(value: String?): ServerFolders = ServerFolders(
            value.orEmpty().split(File.pathSeparator).map { it.trim() }.filter { it.isNotEmpty() }.mapNotNull { raw ->
                val path = runCatching { Path.of(raw) }.getOrNull()?.takeIf { it.isAbsolute } ?: return@mapNotNull null
                runCatching { path.toRealPath() }.getOrNull()?.takeIf { Files.isDirectory(it) }
            }.distinct(),
        )
    }
}
