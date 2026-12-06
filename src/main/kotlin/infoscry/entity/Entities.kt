package infoscry.entity

import java.time.LocalDate
import java.time.LocalTime

/** The core kinds of thing a text unit can name. Extension types come with phase 2. */
enum class EntityType { PERSON, ORGANIZATION, PLACE, EVENT }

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
const val ENTITY_SCHEMA_VERSION = 1
