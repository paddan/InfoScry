package infoscry.entity

import infoscry.glossary.GlossaryRules
import java.text.Normalizer
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeParseException
import java.util.Locale
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/** The model's answer is not valid JSON for the extraction schema. Carries no answer text. */
class ExtractionInvalidException(message: String, cause: Throwable? = null) : IllegalArgumentException(message, cause) {
    val code: String get() = CODE

    companion object {
        const val CODE = "ENTITY_EXTRACTION_INVALID"
    }
}

data class ValidMention(
    val position: Int,
    val type: EntityType,
    val name: String,
    val matchKey: String?,
    val redacted: Boolean,
    val description: String?,
    val excerpt: String,
    val time: ClaimTime?,
    val placePosition: Int?,
    val propertyValues: List<ValidPropertyValue> = emptyList(),
)

@Serializable
data class ValidPropertyValue(val name: String, val kind: String, val unit: String?, val value: String)

data class ValidRelation(
    val position: Int,
    val subject: Int,
    val obj: Int,
    val label: String,
    val excerpt: String,
    val time: ClaimTime?,
)

/** The claims that passed validation, in answer order, and how many were dropped. */
data class ValidatedAnswer(val mentions: List<ValidMention>, val relations: List<ValidRelation>, val dropped: Int)

/**
 * Turns a model answer into claims that are anchored in the unit's own text.
 *
 * Every excerpt must occur in the text and every name in its excerpt, compared after composing, lower-casing
 * and collapsing whitespace, so a claim always points at words the unit really contains. A claim that fails
 * any rule is dropped on its own; the rest of the answer stands.
 */
object ExtractionValidator {

    const val MAX_MENTIONS = 80
    const val MAX_RELATIONS = 80
    const val MAX_NAME = 200
    const val MAX_EXCERPT = 400
    const val MAX_LABEL = 60
    const val MAX_DESCRIPTION = 400

    private val JSON = Json { ignoreUnknownKeys = true }
    private val WHITESPACE = Regex("\\s+")
    private val NUMBER_TOKEN = Regex("(?<![\\p{L}\\p{N}.,])[+-]?(?:[0-9]+(?:[.,][0-9]+)?|[.,][0-9]+)(?:[eE][+-]?[0-9]+)?(?![\\p{L}\\p{N}.,])")
    private val FENCE = Regex("^```[a-zA-Z]*\\s*|\\s*```$")

    fun parse(json: String): ExtractionAnswer {
        val body = json.trim().replace(FENCE, "").trim()
        return try {
            JSON.decodeFromString(ExtractionAnswer.serializer(), body)
        } catch (failure: SerializationException) {
            throw ExtractionInvalidException("the answer is not valid JSON for the extraction schema", failure)
        } catch (failure: IllegalArgumentException) {
            throw ExtractionInvalidException("the answer is not valid JSON for the extraction schema", failure)
        }
    }

    fun validate(answer: ExtractionAnswer, unitText: String, types: List<OntologyType> = emptyList()): ValidatedAnswer {
        val source = normalizeSpacing(unitText)
        val text = source.lowercase(Locale.ROOT)
        var dropped = 0
        val kept = linkedMapOf<Int, ValidMention>()
        answer.mentions.forEachIndexed { position, mention ->
            val valid = if (kept.size < MAX_MENTIONS) mentionOf(position, mention, text, source, types) else null
            if (valid == null) dropped++ else kept[position] = valid
        }
        val mentions = kept.values.map { mention ->
            val place = mention.placePosition?.let(kept::get)
            if (place?.type == EntityType.PLACE && place.position != mention.position) mention else mention.copy(placePosition = null)
        }
        val relations = mutableListOf<ValidRelation>()
        answer.relations.forEachIndexed { position, relation ->
            val valid = if (relations.size < MAX_RELATIONS) relationOf(position, relation, text, kept.keys) else null
            if (valid == null) dropped++ else relations += valid
        }
        return ValidatedAnswer(mentions, relations, dropped)
    }

    private fun mentionOf(position: Int, mention: AnswerMention, text: String, source: String, types: List<OntologyType>): ValidMention? {
        val type = runCatching { EntityType.valueOf(mention.type.trim().uppercase(Locale.ROOT)) }.getOrNull() ?: return null
        if (type !in EntityType.core && types.none { it.name == type.name }) return null
        val name = GlossaryRules.clean(mention.name)
        val excerpt = GlossaryRules.clean(mention.excerpt)
        if (name.isEmpty() || name.length > MAX_NAME || excerpt.isEmpty() || excerpt.length > MAX_EXCERPT) return null
        if (!text.contains(normalize(excerpt)) || !normalize(excerpt).contains(normalize(name))) return null
        val redacted = RedactionMarkers.isRedacted(name)
        val key = if (redacted) null else GlossaryRules.key(name).takeIf(String::isNotEmpty) ?: return null
        val time = mention.time?.let { timeOf(it) ?: return null }
        val description = mention.description?.let(GlossaryRules::clean)?.takeIf(String::isNotEmpty)?.take(MAX_DESCRIPTION)
        val definitions = types.firstOrNull { it.name == type.name }?.properties.orEmpty().associateBy { it.name }
        val values = if (mention.properties.isEmpty() || !source.contains(normalizeSpacing(excerpt))) emptyList() else {
            mention.properties.mapNotNull { (propertyName, raw) ->
                val definition = definitions[propertyName] ?: return@mapNotNull null
                val value = GlossaryRules.clean(raw)
                if (value.isEmpty() || !validPropertyValue(definition, value, excerpt)) return@mapNotNull null
                ValidPropertyValue(definition.name, definition.kind, definition.unit, canonicalValue(definition, value))
            }.sortedBy { it.name }
        }
        return ValidMention(position, type, name, key, redacted, description, excerpt, time, mention.place, values)
    }

    private fun validPropertyValue(property: OntologyProperty, value: String, excerpt: String): Boolean {
        val normalizedExcerpt = normalize(excerpt)
        return when (property.kind) {
            "TEXT" -> containsWholeValue(normalizedExcerpt, normalize(value))
            "NUMBER" -> {
                val requiredUnit = property.unit ?: return false
                val excerptWithCase = normalizeSpacing(excerpt)
                val expected = value.toBigDecimalOrNull() ?: return false
                NUMBER_TOKEN.findAll(excerptWithCase).any { match ->
                    val tokenNumber = match.value.replace(',', '.').toBigDecimalOrNull() ?: return@any false
                    if (tokenNumber.compareTo(expected) != 0) return@any false
                    val suffix = excerptWithCase.substring(match.range.last + 1).trimStart()
                    suffix.startsWith(requiredUnit) && (suffix.length == requiredUnit.length || !suffix[requiredUnit.length].isLetterOrDigit() && suffix[requiredUnit.length] != '/')
                }
            }
            "DATE" -> runCatching { LocalDate.parse(value) }.isSuccess && containsWholeValue(normalizedExcerpt, normalize(value))
            "CHOICE" -> value in property.options && containsWholeValue(normalizedExcerpt, normalize(value))
            else -> false
        }
    }

    private fun containsWholeValue(text: String, value: String): Boolean {
        if (value.isEmpty()) return false
        val pattern = Regex("(?<![\\p{L}\\p{N}])${Regex.escape(value)}(?![\\p{L}\\p{N}])")
        return pattern.containsMatchIn(text)
    }

    private fun canonicalValue(property: OntologyProperty, value: String): String =
        if (property.kind == "NUMBER") value.toBigDecimal().stripTrailingZeros().toString() else value

    private fun relationOf(position: Int, relation: AnswerRelation, text: String, mentions: Set<Int>): ValidRelation? {
        if (relation.subject == relation.obj || relation.subject !in mentions || relation.obj !in mentions) return null
        val label = GlossaryRules.clean(relation.label)
        val excerpt = GlossaryRules.clean(relation.excerpt)
        if (label.isEmpty() || label.length > MAX_LABEL || excerpt.isEmpty() || excerpt.length > MAX_EXCERPT) return null
        if (!text.contains(normalize(excerpt))) return null
        val time = relation.time?.let { timeOf(it) ?: return null }
        return ValidRelation(position, relation.subject, relation.obj, label, excerpt, time)
    }

    /** A time, or null when any of its values is malformed or its window runs backwards. */
    private fun timeOf(time: AnswerTime): ClaimTime? = try {
        val text = GlossaryRules.clean(time.text)
        val from = time.dateFrom?.let(LocalDate::parse)
        val to = time.dateTo?.let(LocalDate::parse)
        val clockFrom = time.clockFrom?.let(LocalTime::parse)
        val clockTo = time.clockTo?.let(LocalTime::parse)
        val precision = TimePrecision.valueOf(time.precision.trim().uppercase(Locale.ROOT))
        when {
            text.isEmpty() -> null
            from != null && to != null && from.isAfter(to) -> null
            from == to && clockFrom != null && clockTo != null && clockFrom.isAfter(clockTo) -> null
            else -> ClaimTime(text, from, to ?: from, precision, clockFrom, clockTo)
        }
    } catch (_: DateTimeParseException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    /** Composed, lower-cased, whitespace collapsed: how excerpts and names are compared with the text. */
    fun normalize(text: String): String =
        normalizeSpacing(text).lowercase(Locale.ROOT)

    private fun normalizeSpacing(text: String): String =
        Normalizer.normalize(text, Normalizer.Form.NFC).replace(WHITESPACE, " ").trim()
}
