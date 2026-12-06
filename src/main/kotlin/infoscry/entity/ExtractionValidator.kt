package infoscry.entity

import infoscry.glossary.GlossaryRules
import java.text.Normalizer
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeParseException
import java.util.Locale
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
)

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

    fun validate(answer: ExtractionAnswer, unitText: String): ValidatedAnswer {
        val text = normalize(unitText)
        var dropped = 0
        val kept = linkedMapOf<Int, ValidMention>()
        answer.mentions.forEachIndexed { position, mention ->
            val valid = if (kept.size < MAX_MENTIONS) mentionOf(position, mention, text) else null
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

    private fun mentionOf(position: Int, mention: AnswerMention, text: String): ValidMention? {
        val type = runCatching { EntityType.valueOf(mention.type.trim().uppercase(Locale.ROOT)) }.getOrNull() ?: return null
        val name = GlossaryRules.clean(mention.name)
        val excerpt = GlossaryRules.clean(mention.excerpt)
        if (name.isEmpty() || name.length > MAX_NAME || excerpt.isEmpty() || excerpt.length > MAX_EXCERPT) return null
        if (!text.contains(normalize(excerpt)) || !normalize(excerpt).contains(normalize(name))) return null
        val redacted = RedactionMarkers.isRedacted(name)
        val key = if (redacted) null else GlossaryRules.key(name).takeIf(String::isNotEmpty) ?: return null
        val time = mention.time?.let { timeOf(it) ?: return null }
        val description = mention.description?.let(GlossaryRules::clean)?.takeIf(String::isNotEmpty)?.take(MAX_DESCRIPTION)
        return ValidMention(position, type, name, key, redacted, description, excerpt, time, mention.place)
    }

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
        Normalizer.normalize(text, Normalizer.Form.NFC).lowercase(Locale.ROOT).replace(WHITESPACE, " ").trim()
}
