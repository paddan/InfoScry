package infoscry.server

import infoscry.AppContext
import infoscry.domain.DocumentId
import infoscry.entity.EntityExtractionJobPayload
import infoscry.entity.EntityRun
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import kotlinx.serialization.Serializable
import infoscry.entity.OntologyType

@Serializable
data class EntityRunWire(
    val jobId: String,
    val total: Int,
    val done: Int,
    val active: Boolean,
    val cancelRequested: Boolean,
    val summary: String? = null,
    val errorCode: String? = null,
)

@Serializable
data class EntityRunResponse(val run: EntityRunWire?)

@Serializable
data class EntityCensusWire(
    val toRead: Int,
    val current: Int,
    val skipped: Map<String, Int>,
    val estimatedCostUsd: Double? = null,
    val job: JobApiView? = null,
    val earlierDefinitions: Int = 0,
)

@Serializable
data class StartEntityExtractionRequest(
    val profileId: String,
    val again: Boolean = false,
    val approvedUnits: Int,
    val documentIds: List<String>? = null,
)

@Serializable
data class EntitySettingsWire(val defaultProfileId: String?, val version: Long)

@Serializable
data class UpdateEntitySettingsRequest(val defaultProfileId: String? = null, val version: Long? = null)

@Serializable
data class EntityOntologyWire(val version: Long, val types: List<OntologyType>)

@Serializable
data class UpdateEntityOntologyRequest(val version: Long, val types: List<OntologyType>)

/** People, places and events extraction approved in an import or rescan start dialog. */
@Serializable
data class EntityChoice(val profileId: String, val approvedUnits: Int)

/** Refuses a choice that could never start: no units approved, or a profile that is unknown or switched off. */
internal fun AppContext.requireEntityChoice(choice: EntityChoice?) {
    if (choice == null) return
    if (choice.approvedUnits < 1) throw BadRequestException("approve at least one unit to read")
    llm.findById(choice.profileId)?.takeIf { it.enabled } ?: throw BadRequestException("unknown or disabled LLM profile")
}

/**
 * Saves the extraction an import was started with. The import may already have finished before this write (its
 * own end found no choice and started nothing), so a finished import is followed up here; the follow-up's request
 * id makes the two paths start one job between them.
 */
internal suspend fun AppContext.recordImportFollowup(jobId: infoscry.domain.JobId, collectionId: infoscry.domain.CollectionId, choice: EntityChoice) {
    entityStore.recordFollowup(jobId.value, collectionId, choice.profileId, choice.approvedUnits)
    if (jobs.get(jobId)?.state == infoscry.domain.JobState.COMPLETE) {
        entityExtractionService.startFollowup(jobId.value, collectionId, infoscry.jobs.importedDocuments(importItems, documents, jobId))
    }
}

/** As [recordImportFollowup], for a rescan operation that may already be complete. */
internal suspend fun AppContext.recordRescanFollowup(
    operationId: String,
    collectionId: infoscry.domain.CollectionId,
    documentId: DocumentId,
    choice: EntityChoice,
) {
    entityStore.recordFollowup(operationId, collectionId, choice.profileId, choice.approvedUnits)
    if (ocrOperations.operation(operationId)?.stage == infoscry.ocr.OcrOperationStage.COMPLETE) {
        entityExtractionService.startFollowup(operationId, collectionId, listOf(documentId))
    }
}

internal fun EntityRun.toWire() = EntityRunWire(jobId, total, done, active, cancelRequested, summary, errorCode)

/** Extracting people, places and events from a collection; mounted under `/api/collections/{id}`. */
fun Route.entityExtractionRoutes(context: AppContext) {
    get("/entities/ontology") {
        call.handle {
            val settings = context.entityStore.ontology(call.collectionId())
            call.respondJson(HttpStatusCode.OK, EntityOntologyWire(settings.version, settings.types))
        }
    }

    put("/entities/ontology") {
        call.handle {
            val request = call.receiveJson<UpdateEntityOntologyRequest>()
            val collectionId = call.collectionId()
            context.collectionService.requireActive(collectionId)
            val settings = try {
                context.mutations.withMutation {
                    context.entityStore.setOntology(collectionId, request.types, request.version)
                }
            } catch (invalid: IllegalArgumentException) {
                // The message names only the editor's own type and property names, never document text.
                throw BadRequestException(invalid.message ?: "The type definitions are invalid.")
            }
            call.respondJson(HttpStatusCode.OK, EntityOntologyWire(settings.version, settings.types))
        }
    }

    get("/entities/settings") {
        call.handle {
            val settings = context.entityStore.settings(call.collectionId())
            call.respondJson(HttpStatusCode.OK, EntitySettingsWire(settings.defaultProfileId, settings.version))
        }
    }

    put("/entities/settings") {
        call.handle {
            val request = call.receiveJson<UpdateEntitySettingsRequest>()
            val collectionId = call.collectionId()
            context.collectionService.requireActive(collectionId)
            request.defaultProfileId?.let { id -> context.llm.findById(id) ?: throw BadRequestException("unknown LLM profile") }
            val settings = context.mutations.withMutation {
                context.entityStore.setDefaultProfile(collectionId, request.defaultProfileId, request.version)
            }
            call.respondJson(HttpStatusCode.OK, EntitySettingsWire(settings.defaultProfileId, settings.version))
        }
    }

    get("/entities/extraction") {
        call.handle {
            val collectionId = call.collectionId()
            val profileId = call.request.queryParameters["profileId"]?.takeIf(String::isNotBlank)
            val again = call.request.queryParameters["again"] == "true"
            val census = context.entityExtractionService.census(collectionId, profileId, again)
            call.respondJson(
                HttpStatusCode.OK,
                EntityCensusWire(census.toRead, census.current, census.skipped, census.estimatedCostUsd, census.job?.toApiView(context), census.earlierDefinitions),
            )
        }
    }

    post("/entities/extraction") {
        call.handle {
            val request = call.receiveJson<StartEntityExtractionRequest>()
            if (request.approvedUnits < 1) throw BadRequestException("approve at least one unit to read")
            val payload = EntityExtractionJobPayload(
                profileId = request.profileId,
                documentIds = request.documentIds?.map { DocumentId(it).value },
                again = request.again,
                maxUnits = request.approvedUnits,
            )
            val job = context.entityExtractionService.start(call.collectionId(), payload)
            call.respondJson(HttpStatusCode.OK, JobResponse(job.toApiView(context)))
        }
    }

    get("/entities/extraction/run") {
        call.handle {
            call.respondJson(HttpStatusCode.OK, EntityRunResponse(context.entityExtractionService.run(call.collectionId())?.toWire()))
        }
    }

    post("/entities/extraction/cancel") {
        call.handle {
            call.respondJson(HttpStatusCode.OK, EntityRunResponse(context.entityExtractionService.cancel(call.collectionId())?.toWire()))
        }
    }
}
