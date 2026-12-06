package infoscry.entity

/** Names that stand for something hidden: they never become an identity and are never proposed as the same. */
object RedactionMarkers {

    private val PATTERNS = listOf(
        Regex("""^\[(maskad|maskerad|redacted|censurerad)[^\]]*\]$""", RegexOption.IGNORE_CASE),
        Regex("""^x{2,}$""", RegexOption.IGNORE_CASE),
        Regex("""^[█■▇]+$"""),
        Regex("""^\*{3,}$"""),
        Regex("""^(nn|n\.n\.)$""", RegexOption.IGNORE_CASE),
    )

    fun isRedacted(name: String): Boolean {
        val trimmed = name.trim()
        return PATTERNS.any { it.matches(trimmed) }
    }
}
