package infoscry.entity

import infoscry.collection.CollectionService
import infoscry.domain.CollectionId
import infoscry.domain.ContentUnit
import infoscry.domain.Document
import infoscry.domain.DocumentId
import infoscry.domain.DocumentStatus
import infoscry.domain.Job
import infoscry.domain.JobId
import infoscry.domain.JobState
import infoscry.domain.JobType
import infoscry.image.ImageIdentity
import infoscry.llm.LlmClients
import infoscry.llm.LlmProfile
import infoscry.storage.ContentStore
import infoscry.storage.DocumentStore
import infoscry.storage.EntityStore
import infoscry.storage.JobStore
import infoscry.storage.MutationCoordinator
import infoscry.storage.OcrOperationStore
import infoscry.storage.StartRequestStore
import infoscry.storage.UnitKey
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory

/** What one extraction run was started with; [documentIds] null means every document of the collection. */
@Serializable
data class EntityExtractionJobPayload(
    val profileId: String,
    val documentIds: List<String>? = null,
    val again: Boolean = false,
    val maxUnits: Int,
    val ontology: List<OntologyType> = emptyList(),
) {
    init {
        require(profileId.isNotBlank()) { "an entity extraction needs a profile" }
        require(maxUnits >= 1) { "an entity extraction must be allowed at least one unit" }
    }

    fun encode(): String = JSON.encodeToString(serializer(), this)

    /** Whether a run with this payload reads every unit a run for [other] would. */
    fun covers(other: EntityExtractionJobPayload): Boolean =
        profileId == other.profileId && again == other.again &&
            (documentIds == null || (other.documentIds != null && documentIds.containsAll(other.documentIds)))

    companion object {
        private val JSON = Json { ignoreUnknownKeys = true }

        fun decode(payload: String?): EntityExtractionJobPayload {
            require(!payload.isNullOrBlank()) { "an entity extraction job has no payload to read" }
            return runCatching { JSON.decodeFromString(serializer(), payload) }
                .getOrElse { throw IllegalArgumentException("the entity extraction job's payload could not be read", it) }
        }
    }
}

/** What a run would do now: units to read, units already current, units left out by reason, and a cost estimate. */
data class EntityCensus(
    val toRead: Int,
    val current: Int,
    val skipped: Map<String, Int>,
    val estimatedCostUsd: Double?,
    val job: Job?,
    /** Current passages whose last reading used other type definitions; only Extract again applies the new ones. */
    val earlierDefinitions: Int = 0,
)

data class EntityRun(
    val jobId: String,
    val total: Int,
    val done: Int,
    val active: Boolean,
    val cancelRequested: Boolean,
    val summary: String?,
    val errorCode: String?,
)

/** The text units an extraction reads, and whether another reading is busy with a document. */
interface EntityUnitSource {
    /** The documents of [collectionId] that have a reading to extract from. */
    fun documents(collectionId: CollectionId): List<Document>

    /** The document's current text units in reading order; image units are never returned. */
    fun units(documentId: DocumentId): List<ContentUnit>

    /** Whether an import or rescan is reading the document now; such a document is left for the next run. */
    fun isBusy(documentId: DocumentId): Boolean

    fun exists(documentId: DocumentId): Boolean
}

class StoredEntityUnitSource(
    private val documents: DocumentStore,
    private val content: ContentStore,
    private val operations: OcrOperationStore,
) : EntityUnitSource {
    override fun documents(collectionId: CollectionId): List<Document> {
        val count = documents.countByCollection(collectionId)
        if (count == 0) return emptyList()
        return documents.listByCollection(collectionId, limit = count).filter { it.status in READABLE }.sortedBy { it.createdAt }
    }

    override fun units(documentId: DocumentId): List<ContentUnit> =
        content.listUnits(documentId, afterOrdinal = -1, limit = Int.MAX_VALUE).filterNot { ImageIdentity.isImageOrdinal(it.ordinal) }

    override fun isBusy(documentId: DocumentId): Boolean = operations.activeOperation(documentId) != null

    override fun exists(documentId: DocumentId): Boolean = documents.get(documentId) != null && !documents.isDeletionTarget(documentId)

    private companion object {
        val READABLE = setOf(DocumentStatus.COMPLETE, DocumentStatus.COMPLETE_WITH_WARNINGS, DocumentStatus.NEEDS_REVIEW)
    }
}

/** The profile an extraction run asked for is gone or switched off. */
class EntityProfileUnavailableException : infoscry.domain.ApiFaultException(
    infoscry.domain.ApiStatus.BAD_REQUEST,
    EntityExtractor.PROFILE_UNAVAILABLE,
    "The chosen LLM profile is not available.",
)

/** One unit a run would read: its document, unit, key and text. */
data class PlannedUnit(val document: Document, val unit: ContentUnit, val key: UnitKey)

/** The units of a scope sorted into what to read, what is already current, and what is left out. */
data class ExtractionPlan(
    val toRead: List<PlannedUnit>,
    val reuse: List<PlannedUnit>,
    val current: Int,
    val skipped: Map<String, Int>,
    val retired: List<Pair<CollectionId, infoscry.domain.ContentUnitId>>,
    val earlierDefinitions: Int = 0,
)

/**
 * Starts, follows and stops a collection's people, places and events extraction.
 *
 * A collection has at most one run covering the same scope at a time: starting again — by anyone — answers with the
 * queued or running job that already covers it, and a repeated request id answers with the job it started.
 */
class EntityExtractionService(
    private val collections: CollectionService,
    private val jobs: JobStore,
    private val mutations: MutationCoordinator,
    private val store: EntityStore,
    private val source: EntityUnitSource,
    private val profiles: (String) -> LlmProfile?,
    private val startRequests: StartRequestStore,
    private val cancelJob: suspend (JobId) -> Job,
) {
    private val enqueueLock = Any()

    fun census(collectionId: CollectionId, profileId: String?, again: Boolean, documentIds: List<DocumentId>? = null): EntityCensus {
        collections.requireActive(collectionId)
        val ontology = store.ontology(collectionId).types
        val plan = plan(collectionId, documentIds, again, ontology)
        val profile = profileId?.let(profiles)
        return EntityCensus(
            plan.toRead.size, plan.current, plan.skipped, profile?.let { estimate(it, plan.toRead, ontology) }, latest(collectionId),
            plan.earlierDefinitions,
        )
    }

    fun run(collectionId: CollectionId): EntityRun? {
        collections.requireActive(collectionId)
        return latest(collectionId)?.let(::runOf)
    }

    suspend fun cancel(collectionId: CollectionId): EntityRun? {
        collections.requireActive(collectionId)
        val active = activeJobs(collectionId)
        active.forEach { cancelJob(it.id) }
        return (active.firstOrNull()?.let { jobs.get(it.id) } ?: latest(collectionId))?.let(::runOf)
    }

    /** The queued or running job covering [payload], or a new one; a repeated [requestId] answers with its job. */
    suspend fun start(collectionId: CollectionId, payload: EntityExtractionJobPayload, requestId: String? = null): Job =
        mutations.withMutation {
            collections.requireMutationsAllowed()
            collections.requireActive(collectionId)
            profiles(payload.profileId)?.takeIf { it.enabled } ?: throw EntityProfileUnavailableException()
            synchronized(enqueueLock) {
                val create = {
                    activeJobs(collectionId).firstOrNull { EntityExtractionJobPayload.decode(it.payload).covers(payload) }?.id
                        ?: jobs.enqueue(
                            JobType.ENTITY_EXTRACTION, collectionId,
                            payload.copy(ontology = store.ontology(collectionId).types).encode(), total = 0,
                        ).id
                }
                val id = if (requestId == null) create() else startRequests.claim(requestId, KIND, EntityStore.sha256(payload.encode()), create)
                checkNotNull(jobs.get(id))
            }
        }

    /**
     * Starts the extraction an import or rescan was approved with, for the documents it read: [ownerId] is the
     * import job or rescan operation. The request id `entities:<ownerId>` makes a resumed import or repeated
     * attempt start nothing twice. Work with no approved extraction, or nothing read, starts nothing, and a
     * follow-up that cannot start (its profile was switched off) never fails the work that asked for it.
     */
    suspend fun startFollowup(ownerId: String, collectionId: CollectionId, documentIds: List<DocumentId>): Job? {
        val choice = store.followup(ownerId) ?: return null
        if (documentIds.isEmpty()) return null
        val payload = EntityExtractionJobPayload(
            profileId = choice.profileId,
            documentIds = documentIds.map { it.value }.distinct().sorted(),
            again = false,
            maxUnits = choice.approvedUnits,
        )
        return try {
            start(collectionId, payload, requestId = "$FOLLOWUP_PREFIX$ownerId")
        } catch (refused: infoscry.domain.ApiFaultException) {
            LoggerFactory.getLogger(EntityExtractionService::class.java).atWarn()
                .addKeyValue("code", refused.code)
                .log("the extraction approved with an import or rescan did not start")
            null
        }
    }

    /** Sorts the scope's units: to read, already current, reusable from a stored answer, or left out. */
    fun plan(
        collectionId: CollectionId,
        documentIds: List<DocumentId>?,
        again: Boolean,
        ontology: List<OntologyType> = store.ontology(collectionId).types,
    ): ExtractionPlan {
        val schemaVersion = if (ontology.isEmpty()) ENTITY_SCHEMA_VERSION else "$ENTITY_SCHEMA_VERSION-${EntityStore.sha256(Json.encodeToString(ontology))}"
        val wanted = documentIds?.toSet()
        val toRead = mutableListOf<PlannedUnit>()
        val reuse = mutableListOf<PlannedUnit>()
        val skipped = sortedMapOf<String, Int>()
        val retired = mutableListOf<Pair<CollectionId, infoscry.domain.ContentUnitId>>()
        var current = 0
        var earlierDefinitions = 0
        for (document in source.documents(collectionId)) {
            if (wanted != null && document.id !in wanted) continue
            if (source.isBusy(document.id)) {
                skipped.merge(SKIP_BUSY, 1, Int::plus)
                continue
            }
            val units = source.units(document.id)
            val unitIds = units.map { it.id }.toSet()
            store.unitsWithClaims(document.id).filterNot(unitIds::contains).forEach { retired += collectionId to it }
            for (unit in units) {
                if (unit.extractedText.isBlank() || ImageIdentity.isImageOrdinal(unit.ordinal)) continue
                val key = UnitKey(collectionId, document.id, unit.id, EntityStore.sha256(unit.extractedText), schemaVersion)
                val planned = PlannedUnit(document, unit, key)
                if (again) {
                    toRead += planned
                    continue
                }
                val doneVersion = store.lastDoneVersion(key)
                when {
                    doneVersion != null -> {
                        if (store.claimHashes(unit.id) != setOf(key.textSha256)) reuse += planned.copy(key = key.copy(schemaVersion = doneVersion))
                        current++
                        if (doneVersion != schemaVersion) earlierDefinitions++
                    }
                    (store.extraction(key)?.failureCount ?: 0) >= 2 -> skipped.merge(SKIP_FAILED_TWICE, 1, Int::plus)
                    else -> toRead += planned
                }
            }
        }
        return ExtractionPlan(toRead, reuse, current, skipped, retired, earlierDefinitions)
    }

    private fun estimate(profile: LlmProfile, units: List<PlannedUnit>, ontology: List<OntologyType>): Double {
        val promptBytes = EntityExtractor.systemPrompt("", ontology).toByteArray(Charsets.UTF_8).size
        val inputTokens = units.sumOf { (it.unit.extractedText.toByteArray(Charsets.UTF_8).size + promptBytes) / 4.0 }
        val outputTokens = units.size * TYPICAL_OUTPUT_TOKENS
        return (inputTokens * profile.inputPricePerMillion + outputTokens * profile.outputPricePerMillion) / 1_000_000.0
    }

    private fun activeJobs(collectionId: CollectionId): List<Job> =
        jobs.listActive(limit = 1_000).filter { it.type == JobType.ENTITY_EXTRACTION && it.collectionId == collectionId }

    private fun latest(collectionId: CollectionId): Job? =
        activeJobs(collectionId).firstOrNull() ?: jobs.latestJob(JobType.ENTITY_EXTRACTION, collectionId)

    private fun runOf(job: Job) = EntityRun(
        jobId = job.id.value,
        total = job.total,
        done = job.completed,
        active = job.state == JobState.QUEUED || job.state == JobState.RUNNING,
        cancelRequested = job.cancelRequested,
        summary = job.currentItem,
        errorCode = job.errorCode,
    )

    companion object {
        const val KIND = "ENTITY_EXTRACTION"
        const val FOLLOWUP_PREFIX = "entities:"
        const val SKIP_BUSY = "BUSY"
        const val SKIP_FAILED_TWICE = "FAILED_TWICE"

        /** A typical answer's output tokens, measured in the Palme archive's ontology runs. */
        const val TYPICAL_OUTPUT_TOKENS = 2_400

        fun extractorFor(profile: LlmProfile): EntityExtractor {
            val output = minOf(EntityExtractor.DEFAULT_MAX_OUTPUT_TOKENS, profile.maxOutputTokens)
            val prompt = EntityExtractor.systemPrompt("").toByteArray(Charsets.UTF_8).size
            val input = (profile.contextWindow - output - prompt - INPUT_MARGIN).coerceAtLeast(MIN_INPUT_BYTES)
            return EntityExtractor(LlmClients.completion(profile), maxInputBytes = input, maxOutputTokens = output, contextWindow = profile.contextWindow, profile = profile)
        }

        private const val INPUT_MARGIN = 1_024
        private const val MIN_INPUT_BYTES = 2_000
    }
}
