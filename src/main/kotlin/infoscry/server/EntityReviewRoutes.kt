package infoscry.server

import infoscry.AppContext
import infoscry.entity.ClaimDecision
import infoscry.entity.EntityId
import infoscry.entity.EntityType
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

@Serializable
data class ClaimReviewRequest(val version: Long, val decision: String, val fields: JsonObject? = null)

@Serializable
data class ProposalReviewRequest(val entityA: String, val entityB: String, val version: Long, val accept: Boolean)

@Serializable
data class AcceptNameRequest(val type: String, val matchKey: String)

@Serializable
data class AcceptNameResponse(val merged: Int)

@Serializable
data class SplitEntityRequest(val mentionIds: List<String>, val version: Long)

@Serializable
data class SplitEntityResponse(val entityId: String)

@Serializable
data class OutdatedDecisionRequest(val version: Long)

private fun ClaimReviewRequest.toDecision(): ClaimDecision = when (decision) {
    "confirm" -> ClaimDecision.Confirm
    "reject" -> ClaimDecision.Reject
    "correct" -> ClaimDecision.Correct(fields ?: throw BadRequestException("a correction names the fields it changes"))
    else -> throw BadRequestException("decision is confirm, reject or correct")
}

/** Reviewing extracted people, places and events; mounted under `/api/collections/{id}`. */
fun Route.entityReviewRoutes(context: AppContext) {
    suspend fun <T> reviewing(collectionId: infoscry.domain.CollectionId, block: () -> T): T {
        context.collectionService.requireActive(collectionId)
        return context.mutations.withMutation { block() }
    }

    post("/entities/mentions/{mentionId}/review") {
        call.handle {
            val request = call.receiveJson<ClaimReviewRequest>()
            val id = call.collectionId()
            val decision = request.toDecision()
            val view = reviewing(id) { context.entityReviewService.reviewMention(id, call.parameters["mentionId"]!!, request.version, decision) }
            call.respondJson(HttpStatusCode.OK, view)
        }
    }

    post("/entities/relations/{relationId}/review") {
        call.handle {
            val request = call.receiveJson<ClaimReviewRequest>()
            val id = call.collectionId()
            val decision = request.toDecision()
            val view = reviewing(id) { context.entityReviewService.reviewRelation(id, call.parameters["relationId"]!!, request.version, decision) }
            call.respondJson(HttpStatusCode.OK, view)
        }
    }

    post("/entities/proposals/review") {
        call.handle {
            val request = call.receiveJson<ProposalReviewRequest>()
            val id = call.collectionId()
            val view = reviewing(id) {
                context.entityReviewService.decideProposal(id, EntityId(request.entityA), EntityId(request.entityB), request.version, request.accept)
            }
            call.respondJson(HttpStatusCode.OK, view)
        }
    }

    post("/entities/proposals/accept-name") {
        call.handle {
            val request = call.receiveJson<AcceptNameRequest>()
            val id = call.collectionId()
            val type = runCatching { EntityType.valueOf(request.type) }.getOrNull()
                ?.takeIf { context.entityStore.knowsType(id, it) } ?: throw BadRequestException("unknown type")
            val merged = reviewing(id) { context.entityReviewService.acceptAllForName(id, type, request.matchKey) }
            call.respondJson(HttpStatusCode.OK, AcceptNameResponse(merged))
        }
    }

    post("/entities/{entityId}/split") {
        call.handle {
            val request = call.receiveJson<SplitEntityRequest>()
            val id = call.collectionId()
            val created = reviewing(id) {
                context.entityReviewService.split(id, EntityId(call.parameters["entityId"]!!), request.mentionIds, request.version)
            }
            call.respondJson(HttpStatusCode.OK, SplitEntityResponse(created.value))
        }
    }

    post("/entities/outdated/{claimId}/keep") {
        call.handle {
            val request = call.receiveJson<OutdatedDecisionRequest>()
            val id = call.collectionId()
            reviewing(id) { context.entityReviewService.keepOutdated(id, call.parameters["claimId"]!!, request.version) }
            call.respondJson(HttpStatusCode.OK, mapOf("kept" to true))
        }
    }

    post("/entities/outdated/{claimId}/discard") {
        call.handle {
            val request = call.receiveJson<OutdatedDecisionRequest>()
            val id = call.collectionId()
            reviewing(id) { context.entityReviewService.discardOutdated(id, call.parameters["claimId"]!!, request.version) }
            call.respondJson(HttpStatusCode.OK, mapOf("discarded" to true))
        }
    }
}
