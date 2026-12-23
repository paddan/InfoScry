package infoscry.ask

data class CitationValidation(val valid: List<String>, val invalid: List<String>)

/** Validates only citation ids that were supplied in the request that generated the answer. */
class CitationValidator {
    private val pattern = Regex("\\[(S[0-9]+)]")

    private val prosePattern = Regex("""\[(S[0-9]+)]|(?<![\p{L}\p{N}_])S[0-9]+(?![\p{L}\p{N}_])""")

    fun validate(answer: String, supplied: Collection<Evidence>, allowBareIds: Boolean = false): CitationValidation {
        val allowed = supplied.map { it.id }.toSet()
        val matcher = if (allowBareIds) prosePattern else pattern
        // A bare identifier can also be ordinary prose. Only explicit brackets can trigger correction.
        val ids = matcher.findAll(answer).mapNotNull { match ->
            match.groups[1]?.value ?: match.value.takeIf { it in allowed }
        }.distinct().toList()
        return CitationValidation(ids.filter { it in allowed }, ids.filter { it !in allowed })
    }
}
