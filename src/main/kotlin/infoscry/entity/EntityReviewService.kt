package infoscry.entity

import infoscry.domain.CollectionId
import infoscry.domain.ContentUnitId
import infoscry.storage.EntityReviewStore
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

/** What a reviewer decides about one claim. [Correct] carries the changed fields by name. */
sealed interface ClaimDecision {
    data object Confirm : ClaimDecision
    data object Reject : ClaimDecision
    data class Correct(val fields: Map<String, JsonElement>) : ClaimDecision
}

@Serializable
data class MentionView(
    val id: String,
    val entityId: String,
    val unitId: String,
    val documentId: String,
    val type: EntityType,
    val name: String,
    val matchKey: String?,
    val description: String?,
    val excerpt: String,
    val timeText: String?,
    val dateFrom: String?,
    val dateTo: String?,
    val status: ClaimStatus,
    val version: Long,
    val originalJson: String? = null,
)

@Serializable
data class RelationView(
    val id: String,
    val unitId: String,
    val label: String,
    val excerpt: String,
    val status: ClaimStatus,
    val version: Long,
    val originalJson: String? = null,
    val subjectMentionId: String,
    val objectMentionId: String,
)

@Serializable
data class ProposalView(val entityA: String, val entityB: String, val reason: ProposalReason, val status: ProposalStatus, val version: Long)

/**
 * Review of extracted claims and of identities across documents. Every decision is idempotent, versioned and
 * attributed; see [EntityReviewStore]. [currentText] answers a unit's current text, which decides whether an
 * outdated claim's passage is still there.
 */
class EntityReviewService(
    private val store: EntityReviewStore,
    private val currentText: (ContentUnitId) -> String?,
) {
    fun reviewMention(collectionId: CollectionId, mentionId: String, version: Long, decision: ClaimDecision): MentionView =
        store.reviewMention(collectionId, mentionId, version, decision)

    fun reviewRelation(collectionId: CollectionId, relationId: String, version: Long, decision: ClaimDecision): RelationView =
        store.reviewRelation(collectionId, relationId, version, decision)

    fun decideProposal(collectionId: CollectionId, entityA: EntityId, entityB: EntityId, version: Long, accept: Boolean): ProposalView =
        store.decideProposal(collectionId, entityA, entityB, version, accept)

    fun acceptAllForName(collectionId: CollectionId, type: EntityType, matchKey: String): Int =
        store.acceptAllForName(collectionId, type, matchKey)

    fun split(collectionId: CollectionId, entityId: EntityId, mentionIds: List<String>, version: Long): EntityId =
        store.split(collectionId, entityId, mentionIds, version)

    fun keepOutdated(collectionId: CollectionId, claimId: String, version: Long) =
        store.keepOutdated(collectionId, claimId, version, currentText)

    fun discardOutdated(collectionId: CollectionId, claimId: String, version: Long) =
        store.discardOutdated(collectionId, claimId, version)

    fun applyGlossary(collectionId: CollectionId) = store.applyGlossary(collectionId)
}
