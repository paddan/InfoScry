package infoscry.library

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/**
 * Copy-on-write copies through macOS `clonefile(2)`.
 *
 * A clone on APFS shares the source's blocks until either file is written, so a managed copy of a file on the same
 * volume as the library takes no extra space and no time to write; it is still a file of its own that changes to the
 * source never reach. Where cloning is not possible — another volume, another file system, another platform — [clone]
 * answers `false` and the caller copies the bytes instead.
 */
object FileCloner {

    /** `CLONE_NOFOLLOW | CLONE_NOOWNERCOPY`: a link is not followed, and the clone belongs to whoever makes it. */
    private const val FLAGS = 0x0001 or 0x0002

    private val clonefile: MethodHandle? = runCatching {
        if (!System.getProperty("os.name").orEmpty().startsWith("Mac")) return@runCatching null
        val linker = Linker.nativeLinker()
        linker.defaultLookup().find("clonefile").map { address ->
            linker.downcallHandle(
                address,
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT),
            )
        }.orElse(null)
    }.getOrNull()

    /**
     * Clones the regular file [source] to [target], which must not exist yet. `false` when nothing was cloned, in
     * which case [target] was not created by this call.
     */
    fun clone(source: Path, target: Path): Boolean {
        val handle = clonefile ?: return false
        if (!Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)) return false
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) return false
        return try {
            Arena.ofConfined().use { arena ->
                val from = arena.allocateFrom(source.toAbsolutePath().toString())
                val to = arena.allocateFrom(target.toAbsolutePath().toString())
                (handle.invokeWithArguments(from, to, FLAGS) as Int) == 0
            }
        } catch (_: Throwable) {
            false
        }
    }
}
