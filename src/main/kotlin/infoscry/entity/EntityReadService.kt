package infoscry.entity

import infoscry.domain.ApiFaultException
import infoscry.domain.ApiStatus
import infoscry.domain.CollectionId
import infoscry.storage.EntityLookup
import infoscry.storage.EntityReadStore
import kotlinx.serialization.Serializable

/** The id named an entity that was removed with the last text that mentioned it. */
class EntityGoneException : ApiFaultException(ApiStatus.NOT_FOUND, "ENTITY_GONE", "This entity is no longer in the collection.")

@Serializable
data class EntityListRow(
    val id: String,
    val type: EntityType,
    val displayName: String,
    val mentions: Int,
    val documents: Int,
    val toReview: Int,
)

@Serializable
data class EntityPage(val rows: List<EntityListRow>, val total: Int)

/** One line of a profile: a mention or a relation, with its source and review state. */
@Serializable
data class EntityLine(
    val kind: String,
    val claimId: String,
    val version: Long,
    val documentId: String,
    val documentTitle: String,
    val unitId: String,
    val locatorLabel: String,
    val excerpt: String,
    val status: ClaimStatus,
    val textChanged: Boolean,
    val revisionId: String? = null,
    val label: String? = null,
    val otherEntityId: String? = null,
    val otherName: String? = null,
    val timeText: String? = null,
    val dateFrom: String? = null,
    val dateTo: String? = null,
    val clockFrom: String? = null,
    val properties: List<ValidPropertyValue> = emptyList(),
)

@Serializable
data class EntityConnection(val entityId: String, val name: String, val labels: List<String>, val sources: Int)

@Serializable
data class CoOccurrence(val entityId: String, val name: String, val units: Int)

@Serializable
data class DocumentMentions(val documentId: String, val documentTitle: String, val lines: List<EntityLine>)

@Serializable
data class EntityProfile(
    val id: String,
    val type: EntityType,
    val displayName: String,
    val version: Long,
    val names: List<String>,
    val mentionCount: Int,
    val documentCount: Int,
    val toReview: Int,
    val timeline: List<EntityLine>,
    val connections: List<EntityConnection>,
    val coOccurring: List<CoOccurrence>,
    val mentions: List<DocumentMentions>,
)

@Serializable
data class ProposalLine(
    val entityA: String,
    val nameA: String,
    val documentsA: Int,
    val entityB: String,
    val nameB: String,
    val documentsB: Int,
    val version: Long,
)

@Serializable
data class NameProposals(val type: EntityType, val matchKey: String, val name: String, val proposals: List<ProposalLine>)

@Serializable
data class OutdatedClaim(val claim: EntityLine, val newClaims: List<EntityLine>)

@Serializable
data class ReviewQueue(val names: List<NameProposals>, val outdated: List<OutdatedClaim>)

@Serializable
data class ViaEntity(val entityId: String, val name: String)

/** How two entities connect: the units both occur in, the relations between them, and entities linking them. */
@Serializable
data class EntityConnections(
    val entityId: String,
    val otherEntityId: String,
    val sharedUnits: List<EntityLine>,
    val relations: List<EntityLine>,
    val via: List<ViaEntity>,
)

/**
 * Lists, profiles and review queues of a collection's extracted people, places and events. [hasDoneExtraction]
 * answers whether a collection has anything extracted at all, which decides whether Investigate offers its tools.
 */
class EntityReadService(
    private val store: EntityReadStore,
    private val hasDoneExtraction: (CollectionId) -> Boolean = { false },
) {

    fun available(collectionId: CollectionId): Boolean = hasDoneExtraction(collectionId)

    /** Null when either id names nothing in the collection (a merged id follows its merge). */
    fun connections(collectionId: CollectionId, a: EntityId, b: EntityId, reviewedOnly: Boolean): EntityConnections? =
        store.connections(collectionId, a, b, statuses(reviewedOnly))

    fun list(collectionId: CollectionId, type: EntityType?, name: String?, reviewedOnly: Boolean, offset: Int, limit: Int): EntityPage {
        val page = store.list(collectionId, type, name, statuses(reviewedOnly), offset.coerceAtLeast(0), limit.coerceIn(1, MAX_LIMIT))
        return EntityPage(page.rows, page.total)
    }

    /** The entity [id] names now (following merges), null for an id never seen; throws [EntityGoneException] for a removed one. */
    fun entity(collectionId: CollectionId, id: EntityId, reviewedOnly: Boolean): EntityProfile? =
        when (val found = store.lookup(collectionId, id, statuses(reviewedOnly))) {
            EntityLookup.Unknown -> null
            EntityLookup.Gone -> throw EntityGoneException()
            is EntityLookup.Found -> profileOf(found.facts)
        }

    fun reviewQueue(collectionId: CollectionId): ReviewQueue {
        val names = store.pendingProposals(collectionId)
            .groupBy { it.type to it.matchKey }
            .map { (key, rows) ->
                NameProposals(key.first, key.second, rows.first().nameA, rows.map { ProposalLine(it.entityA, it.nameA, it.documentsA, it.entityB, it.nameB, it.documentsB, it.version) })
            }
        val outdated = store.outdated(collectionId).map { (claim, fresh) -> OutdatedClaim(claim, fresh) }
        return ReviewQueue(names, outdated)
    }

    private fun profileOf(facts: infoscry.storage.EntityFacts): EntityProfile {
        val ownTimes = if (facts.type == EntityType.EVENT) facts.mentions.filter { it.timeText != null } else emptyList()
        val timeline = (facts.relations + ownTimes).sortedWith(
            compareBy<EntityLine, String?>(nullsLast()) { it.dateFrom }.thenBy(nullsLast()) { it.clockFrom }.thenBy { it.documentTitle },
        )
        val connections = facts.relations.filter { it.otherEntityId != null }.groupBy { it.otherEntityId!! }.map { (other, lines) ->
            EntityConnection(other, lines.first().otherName ?: "", lines.mapNotNull { it.label }.distinct(), lines.map { it.unitId }.distinct().size)
        }.sortedByDescending { it.sources }
        val names = (facts.mentions.map { it.otherName ?: "" } + facts.glossaryNames).filter(String::isNotBlank).distinct().filter { it != facts.displayName }
        return EntityProfile(
            id = facts.id,
            type = facts.type,
            displayName = facts.displayName,
            version = facts.version,
            names = names,
            mentionCount = facts.mentions.size,
            documentCount = facts.mentions.map { it.documentId }.distinct().size,
            toReview = (facts.mentions + facts.relations).count { it.status == ClaimStatus.UNREVIEWED },
            timeline = timeline,
            connections = connections,
            coOccurring = facts.coOccurring.map { (id, name, units) -> CoOccurrence(id, name, units) },
            mentions = facts.mentions.groupBy { it.documentId }.map { (document, lines) -> DocumentMentions(document, lines.first().documentTitle, lines) },
        )
    }

    companion object {
        const val MAX_LIMIT = 200

        fun statuses(reviewedOnly: Boolean): Set<ClaimStatus> =
            if (reviewedOnly) setOf(ClaimStatus.CONFIRMED, ClaimStatus.CORRECTED) else setOf(ClaimStatus.UNREVIEWED, ClaimStatus.CONFIRMED, ClaimStatus.CORRECTED)
    }
}
