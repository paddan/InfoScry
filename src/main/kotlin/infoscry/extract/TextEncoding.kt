package infoscry.extract

import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.Path

/**
 * How a text file's bytes become characters.
 *
 * Old archives are full of text written before UTF-8 was the default, and nothing in such a file says so. The
 * order is from certain to assumed: a byte order mark, then UTF-8 if every byte is valid UTF-8 (text in
 * another encoding practically never is), then the encoding markup declares about itself, then Windows-1252,
 * which also covers Latin-1. An encoding other than UTF-8 is recorded in the document's metadata, because
 * the last step is an assumption a reader must be able to see.
 *
 * Decoding is always strict. Bytes the chosen encoding cannot produce fail the document instead of becoming
 * replacement characters that look like evidence.
 */
internal class TextEncoding private constructor(private val charset: Charset, private val markBytes: Int) {

    /** What the finished document says about its encoding: nothing for UTF-8, the name for anything else. */
    val metadata: Map<String, String> =
        if (charset == Charsets.UTF_8) emptyMap() else mapOf(CHARSET_METADATA to charset.name())

    /** A strict reader over [path], positioned after the byte order mark. */
    fun newReader(path: Path): BufferedReader = open(path, charset, markBytes)

    /** The whole of [path] as text, without its byte order mark. */
    fun read(path: Path): String = newReader(path).use { it.readText() }

    companion object {

        const val CHARSET_METADATA: String = "charset"

        /** Longest first: the UTF-32 little-endian mark begins with the UTF-16 one. */
        private val BYTE_ORDER_MARKS: List<Pair<ByteArray, Charset>> = listOf(
            byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0, 0) to Charset.forName("UTF-32LE"),
            byteArrayOf(0, 0, 0xFE.toByte(), 0xFF.toByte()) to Charset.forName("UTF-32BE"),
            byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) to Charsets.UTF_8,
            byteArrayOf(0xFF.toByte(), 0xFE.toByte()) to Charsets.UTF_16LE,
            byteArrayOf(0xFE.toByte(), 0xFF.toByte()) to Charsets.UTF_16BE,
        )

        private val WINDOWS_1252: Charset = Charset.forName("windows-1252")

        /** Where markup may name its encoding: `<meta charset>`, a `content-type` meta, or an XML declaration. */
        private val DECLARATION = Regex("""(?:charset|encoding)\s*=\s*["']?\s*([A-Za-z0-9_.:-]+)""", RegexOption.IGNORE_CASE)
        private const val DECLARATION_BYTES: Int = 4096

        /**
         * The encoding of [path]. With [declared], a declaration in the file's own markup is considered too.
         *
         * The file is read through once to check it, in constant memory.
         */
        fun of(path: Path, declared: Boolean = false): TextEncoding {
            val head = Files.newInputStream(path).use { it.readNBytes(DECLARATION_BYTES) }
            BYTE_ORDER_MARKS.firstOrNull { (mark, _) -> head.startsWith(mark) }
                ?.let { (mark, charset) -> return TextEncoding(charset, mark.size) }
            if (decodes(path, Charsets.UTF_8)) return TextEncoding(Charsets.UTF_8, 0)
            val named = if (declared) declaredCharset(head) else null
            if (named != null && decodes(path, named)) return TextEncoding(named, 0)
            return TextEncoding(WINDOWS_1252, 0)
        }

        private fun declaredCharset(head: ByteArray): Charset? {
            val name = DECLARATION.find(head.toString(Charsets.ISO_8859_1))?.groupValues?.get(1) ?: return null
            val charset = runCatching { Charset.forName(name) }.getOrNull() ?: return null
            // The web reads both labels as Windows-1252, and pages that say Latin-1 rely on it.
            return if (charset == Charsets.ISO_8859_1 || charset == Charsets.US_ASCII) WINDOWS_1252 else charset
        }

        private fun decodes(path: Path, charset: Charset): Boolean = try {
            open(path, charset, 0).use { reader ->
                val buffer = CharArray(DEFAULT_BUFFER_SIZE)
                while (reader.read(buffer) >= 0) continue
            }
            true
        } catch (invalid: CharacterCodingException) {
            false
        }

        private fun open(path: Path, charset: Charset, skip: Int): BufferedReader {
            val decoder = charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            val stream: InputStream = Files.newInputStream(path)
            return try {
                stream.skipNBytes(skip.toLong())
                BufferedReader(InputStreamReader(stream, decoder))
            } catch (failure: Throwable) {
                stream.close()
                throw failure
            }
        }

        private fun ByteArray.startsWith(prefix: ByteArray): Boolean =
            size >= prefix.size && prefix.indices.all { this[it] == prefix[it] }
    }
}
