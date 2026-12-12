package infoscry.server

import infoscry.AppContext
import infoscry.entity.EntityId
import infoscry.entity.EntityType
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.Route
import io.ktor.server.routing.get

/** Reading a collection's people, places and events; mounted under `/api/collections/{id}`. */
fun Route.entityReadRoutes(context: AppContext) {
    get("/entities") {
        call.handle {
            val query = call.request.queryParameters
            val type = query["type"]?.takeIf(String::isNotBlank)?.let {
                runCatching { EntityType.valueOf(it) }.getOrNull()?.takeIf { type -> context.entityStore.knowsType(call.collectionId(), type) }
                    ?: throw BadRequestException("unknown type")
            }
            val page = context.entityReadService.list(
                call.collectionId(),
                type,
                query["name"],
                reviewedOnly = query["reviewedOnly"] == "true",
                offset = query["offset"]?.toIntOrNull() ?: 0,
                limit = query["limit"]?.toIntOrNull() ?: 50,
            )
            call.respondJson(HttpStatusCode.OK, page)
        }
    }

    get("/entities/review") {
        call.handle {
            call.respondJson(HttpStatusCode.OK, context.entityReadService.reviewQueue(call.collectionId()))
        }
    }

    get("/entities/{entityId}") {
        call.handle {
            val profile = context.entityReadService.entity(
                call.collectionId(),
                EntityId(call.parameters["entityId"]!!),
                reviewedOnly = call.request.queryParameters["reviewedOnly"] == "true",
            ) ?: throw infoscry.storage.EntityClaimNotFoundException()
            call.respondJson(HttpStatusCode.OK, profile)
        }
    }
}
