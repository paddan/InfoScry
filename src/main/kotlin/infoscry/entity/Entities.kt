package infoscry.entity

import java.time.LocalDate
import java.time.LocalTime
import java.util.Locale
import kotlinx.serialization.Serializable

/** A collection-defined type. Core names extend the corresponding built-in extraction type. */
@Serializable
data class OntologyType(val name: String, val description: String, val properties: List<OntologyProperty>)

@Serializable
data class OntologyProperty(
    val name: String,
    val kind: String,
    val unit: String? = null,
    val options: List<String> = emptyList(),
)

/** Validates canonical identifiers and unambiguous property definitions before persistence. */
fun validateOntology(types: List<OntologyType>) {
    val typeIdentifier = Regex("[A-Z][A-Z0-9_]*")
    val propertyIdentifier = Regex("[A-Za-z][A-Za-z0-9_]*")
    types.groupBy { it.name }.filterValues { it.size > 1 }.keys.firstOrNull()?.let { throw IllegalArgumentException("The type $it is defined twice.") }
    types.forEach { type ->
        require(typeIdentifier.matches(type.name)) { "The type name '${type.name}' must start with a letter and use only uppercase letters, digits and underscores." }
        require(type.description.isNotBlank()) { "Describe what counts as ${type.name}." }
        // Values are matched against the text without regard to case, so names and choices must differ beyond case.
        type.properties.groupBy { it.name.lowercase(Locale.ROOT) }.filterValues { it.size > 1 }.values.firstOrNull()?.let {
            throw IllegalArgumentException("${type.name} has the property ${it.first().name} twice.")
        }
        type.properties.forEach { property ->
            val where = "${type.name}.${property.name}"
            require(propertyIdentifier.matches(property.name)) {
                "The property name '${property.name}' of ${type.name} must start with a letter and use only letters, digits and underscores."
            }
            require(property.kind in setOf("TEXT", "NUMBER", "DATE", "CHOICE")) { "$where has an unknown kind." }
            require(if (property.kind == "NUMBER") !property.unit.isNullOrBlank() else property.unit == null) {
                if (property.kind == "NUMBER") "$where needs a unit, such as kg." else "Only a number property of ${type.name} has a unit: remove the unit of ${property.name}."
            }
            require((property.kind == "CHOICE") == property.options.isNotEmpty()) {
                if (property.kind == "CHOICE") "$where needs at least one option." else "Only a choice property has options: remove the options of $where."
            }
            val optionKeys = property.options.map { ExtractionValidator.normalize(it) }
            require(optionKeys.none(String::isEmpty)) { "$where has an empty option." }
            require(optionKeys.toSet().size == optionKeys.size) { "$where has options that differ only in case or spacing." }
        }
    }
}

/** Stable definition ordering for schema fingerprints and equality checks. */
fun canonicalOntology(types: List<OntologyType>): List<OntologyType> = types
    .map { type -> type.copy(properties = type.properties.map { it.copy(options = it.options.sorted()) }.sortedBy { it.name }) }
    .sortedBy { it.name }

/** Core and collection-defined type identifiers use the same string representation on the wire. */
@Serializable
@JvmInline
value class EntityType private constructor(val name: String) {
    companion object {
        val PERSON = EntityType("PERSON")
        val ORGANIZATION = EntityType("ORGANIZATION")
        val PLACE = EntityType("PLACE")
        val EVENT = EntityType("EVENT")
        val core = setOf(PERSON, ORGANIZATION, PLACE, EVENT)
        private val identifier = Regex("[A-Z][A-Z0-9_]*")

        fun valueOf(name: String): EntityType {
            require(identifier.matches(name)) { "unknown entity type" }
            return EntityType(name)
        }
    }
}

/** A mention's or relation's review state; a reviewed claim never returns to [UNREVIEWED]. */
enum class ClaimStatus { UNREVIEWED, CONFIRMED, CORRECTED, REJECTED, OUTDATED }

enum class ProposalStatus { PROPOSED, ACCEPTED, REJECTED }

enum class ProposalReason { SAME_NAME, GLOSSARY }

enum class TimePrecision { DAY, MONTH, YEAR, UNKNOWN }

/** A time as written ([text]) and, when the unit states or anchors it, the window it bounds. */
data class ClaimTime(
    val text: String,
    val dateFrom: LocalDate?,
    val dateTo: LocalDate?,
    val precision: TimePrecision,
    val clockFrom: LocalTime?,
    val clockTo: LocalTime?,
)

@JvmInline
value class EntityId(val value: String)

/** The version of the extraction answer schema and prompt; a new version re-reads only on request. */
const val ENTITY_SCHEMA_VERSION = "1"
