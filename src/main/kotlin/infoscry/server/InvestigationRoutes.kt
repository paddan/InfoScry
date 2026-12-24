package infoscry.server

import infoscry.investigate.EffortLevel
import infoscry.investigate.EffortResolver
import infoscry.AppContext
import infoscry.ask.StructuredEvidenceSource
import infoscry.domain.CollectionId
import infoscry.domain.DocumentId
import infoscry.domain.SourceLocation
import infoscry.investigate.InvestigateEvent
import infoscry.investigate.InvestigatePersistence
import infoscry.investigate.InvestigateRequest
import infoscry.investigate.InvestigateTurnSnapshot
import infoscry.investigate.InvestigationLimits
import infoscry.investigate.InvestigationService
import infoscry.investigate.InvestigationTools
import infoscry.llm.AnthropicClient
import infoscry.llm.ConversationTitler
import infoscry.llm.LlmProfile
import infoscry.llm.LlmPromptRole
import infoscry.llm.LlmProvider
import infoscry.llm.OpenAiCompatibleClient
import infoscry.llm.PromptService
import infoscry.llm.ResolvedPrompt
import infoscry.llm.ShippedPrompts
import infoscry.llm.requireDispatchable
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.response.respondOutputStream
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString

/** The per-turn effort choice; numeric caps are resolved from the active profile. */
@Serializable
data class InvestigationLimitsRequest(val effortLevel: EffortLevel = EffortLevel.MEDIUM)

/** The request both create and continue accept; continue ignores collection/profile in favour of the locked snapshot. */
@Serializable
data class InvestigationApiRequest(
    val collection: String,
    val question: String,
    val profile: String,
    val limits: InvestigationLimitsRequest = InvestigationLimitsRequest(),
    /** A collection prompt by id or name; omitted uses the collection default. A continue ignores it. */
    val prompt: String? = null,
)

@Serializable
data class CancelInvestigationResponse(val cancelled: Boolean = true)

@Serializable
data class InvestigationSummaryResponse(
    val id: String,
    val createdAt: String,
    val question: String,
    val title: String,
    /** The prompt's name as it was when the investigation started. */
    val promptName: String,
)

@Serializable
data class InvestigationMessageResponse(val role: String, val text: String, val eligibleIds: List<String>? = null)

@Serializable
data class InvestigationActivityResponse(val name: String, val resultCode: String, val durationMs: Long)

@Serializable
data class InvestigationHistoryResponse(
    val id: String,
    val messages: List<InvestigationMessageResponse>,
    val evidence: List<EvidenceWire>,
    val inputTokens: Long,
    val outputTokens: Long,
    val costUsd: Double,
    val activity: List<InvestigationActivityResponse>,
)

fun Routing.configureInvestigationRoutes(context: AppContext) {
    // Running turns by conversation id, so POST .../cancel can stop the collecting coroutine. A turn
    // registers itself when Started carries its id and unregisters when the stream ends.
    val runningTurns = ConcurrentHashMap<String, Job>()
    val activeTurnIds = ConcurrentHashMap.newKeySet<String>()

    get("/api/collections/{id}/investigations") {
        call.handle {
            val collection = context.collectionService.requireActiveByNameOrId(call.collectionId().value)
            val investigations = context.database.read { connection ->
                connection.prepareStatement(
                    "SELECT c.id, c.created_at, c.title, c.prompt_name, COALESCE((SELECT m.content FROM messages m WHERE m.conversation_id = c.id AND m.role = 'user' ORDER BY m.seq LIMIT 1), '') AS question " +
                        "FROM conversations c WHERE c.collection_id = ? AND c.owner_id = ? AND c.mode = 'INVESTIGATE' ORDER BY c.created_at DESC LIMIT 50",
                ).use { statement ->
                    statement.setString(1, collection.id.value)
                    statement.setString(2, call.principal.user.id.value)
                    statement.executeQuery().use { rows ->
                        buildList {
                            while (rows.next()) {
                                val question = rows.getString("question").take(180)
                                add(
                                    InvestigationSummaryResponse(
                                        id = rows.getString("id"),
                                        createdAt = rows.getString("created_at"),
                                        question = question,
                                        // The title falls back server-side, so the reader never handles an empty value.
                                        title = rows.getString("title")?.takeIf { it.isNotBlank() } ?: question,
                                        promptName = rows.getString("prompt_name"),
                                    ),
                                )
                            }
                        }
                    }
                }
            }
            call.respondJson(HttpStatusCode.OK, mapOf("investigations" to investigations))
        }
    }

    get("/api/collections/{id}/investigations/{conversationId}") {
        call.handle {
            val collection = context.collectionService.requireActiveByNameOrId(call.collectionId().value)
            val conversationId = call.parameters["conversationId"]?.takeIf(String::isNotBlank)
                ?: throw BadRequestException("a conversation id is required in the path")
            val belongsToCollection = context.database.read { connection ->
                connection.prepareStatement(
                    "SELECT 1 FROM conversations WHERE id = ? AND collection_id = ? AND owner_id = ? AND mode = 'INVESTIGATE'",
                ).use { statement ->
                    statement.setString(1, conversationId)
                    statement.setString(2, collection.id.value)
                    statement.setString(3, call.principal.user.id.value)
                    statement.executeQuery().use { it.next() }
                }
            }
            if (!belongsToCollection) throw NoSuchElementException("no investigation with id $conversationId exists in this collection")

            val messages = context.database.read { connection ->
                connection.prepareStatement(
                    // appendTurn writes all messages before its model calls. Bound each answer by the
                    // next user message so another turn cannot grant it access to additional sources.
                    // Only the final, tool-free request (or its correction) can supply an answer.
                    """
                    WITH visible AS (
                        SELECT role, content, seq, created_at, lead(created_at) OVER (ORDER BY seq) AS next_at
                        FROM messages WHERE conversation_id = ? AND role IN ('user', 'assistant')
                        AND (role = 'user' OR (content <> '' AND superseded = 0))
                    )
                    SELECT role, content, ARRAY(
                        SELECT DISTINCT r.evidence_id FROM model_calls c
                        JOIN request_eligibility r ON r.model_call_id = c.id
                        WHERE visible.role = 'assistant' AND c.conversation_id = ? AND c.status = 'SUCCEEDED'
                        AND c.requested_at >= visible.created_at
                        AND (visible.next_at IS NULL OR c.requested_at < visible.next_at)
                        AND NOT EXISTS (SELECT 1 FROM tool_calls t WHERE t.model_call_id = c.id)
                        ORDER BY r.evidence_id
                    ) AS eligible_ids FROM visible ORDER BY seq
                    """.trimIndent(),
                ).use { statement ->
                    statement.setString(1, conversationId)
                    statement.setString(2, conversationId)
                    statement.executeQuery().use { rows ->
                        buildList {
                            while (rows.next()) {
                                val role = rows.getString("role")
                                val ids = if (role == "assistant") {
                                    (rows.getArray("eligible_ids").array as Array<*>).map { it as String }
                                } else null
                                add(InvestigationMessageResponse(role, rows.getString("content"), ids))
                            }
                        }
                    }
                }
            }
            val evidence = context.database.read { connection ->
                connection.prepareStatement(
                    "SELECT e.evidence_id, e.source_unit_id, e.locator_json, e.excerpt, r.id AS placed_revision_id, d.id AS document_id, " +
                        "d.title AS document_title, d.original_filename " +
                        "FROM evidence_ledger e " +
                        // The excerpt and revision come from the ledger entry itself, so the unit is only needed to
                        // find the document, and an entry whose unit a replacement removed must not drop out. A
                        // revision that still names the entry's document, or the one that once held the unit, places
                        // it in that case; nothing here ever reads the unit's text.
                        "LEFT JOIN content_units u ON u.id = e.source_unit_id " +
                        "LEFT JOIN document_revisions r ON r.id = e.revision_id " +
                        "JOIN documents d ON d.id = COALESCE(u.document_id, r.document_id, (" +
                        "SELECT h.document_id FROM page_text_revisions p " +
                        "JOIN document_revisions h ON h.id = p.revision_id " +
                        "WHERE p.unit_id = e.source_unit_id LIMIT 1)) " +
                        "WHERE e.conversation_id = ? AND d.collection_id = ? ORDER BY e.evidence_id",
                ).use { statement ->
                    statement.setString(1, conversationId)
                    statement.setString(2, collection.id.value)
                    statement.executeQuery().use { rows ->
                        buildList {
                            while (rows.next()) {
                                val locator = ApiJson.decodeFromString<SourceLocation>(rows.getString("locator_json"))
                                add(
                                    EvidenceWire(
                                        id = rows.getString("evidence_id"),
                                        documentId = rows.getString("document_id"),
                                        unitId = rows.getString("source_unit_id"),
                                        locator = locator,
                                        locatorLabel = locator.describe(),
                                        // Absent when nobody recorded one: revision unknown, never a guess.
                                        revisionId = rows.getString("placed_revision_id"),
                                        excerpt = rows.getString("excerpt"),
                                        documentTitle = documentDisplayTitle(
                                            rows.getString("document_title"),
                                            rows.getString("original_filename"),
                                            rows.getString("document_id"),
                                        ),
                                    ),
                                )
                            }
                        }
                    }
                }
            }
            val usageAndCost = context.database.read { connection ->
                connection.prepareStatement(
                    "SELECT COALESCE(SUM(input_tokens), 0), COALESCE(SUM(output_tokens), 0), COALESCE(SUM(cost_usd), 0) FROM model_calls WHERE conversation_id = ?",
                ).use { statement ->
                    statement.setString(1, conversationId)
                    statement.executeQuery().use { rows ->
                        rows.next()
                        Triple(rows.getLong(1), rows.getLong(2), rows.getDouble(3))
                    }
                }
            }
            val activity = context.database.read { connection ->
                connection.prepareStatement(
                    "SELECT tool_name, result_code, duration_ms FROM tool_calls WHERE conversation_id = ? ORDER BY insert_order LIMIT 200",
                ).use { statement ->
                    statement.setString(1, conversationId)
                    statement.executeQuery().use { rows ->
                        buildList {
                            while (rows.next()) add(
                                InvestigationActivityResponse(rows.getString("tool_name"), rows.getString("result_code"), rows.getLong("duration_ms")),
                            )
                        }
                    }
                }
            }
            val history = InvestigationHistoryResponse(
                id = conversationId,
                messages = messages,
                evidence = evidence,
                inputTokens = usageAndCost.first,
                outputTokens = usageAndCost.second,
                costUsd = usageAndCost.third,
                activity = activity,
            )
            call.respondJson(HttpStatusCode.OK, mapOf("investigation" to history))
        }
    }

    post("/api/investigations") {
        call.handle {
            val body = call.receiveJsonRejectingUnknownFields<InvestigationApiRequest>()
            call.requireCollectionRole(body.collection, infoscry.account.CollectionRole.READER)
            val collection = context.collectionService.requireActiveByNameOrId(body.collection)
            val profile = context.llm.findByName(body.profile) ?: throw NoSuchElementException("no such LLM profile")
            // A switched-off profile is refused before the capability gate, the conversation or the SSE
            // stream: retired by a person, or because its address carried a credential.
            val preset = EffortResolver.resolve(profile, body.limits.effortLevel)
            profile.requireDispatchable()
            val collectionId = CollectionId(collection.id.value)
            val prompt = context.collectionPrompts.resolve(collectionId, LlmPromptRole.INVESTIGATE, body.prompt)
            if (!profile.toolCallingSupported) {
                // The gate fires before the service is built, so no provider call and no conversation
                // row can exist for a profile whose tool capability was never measured as true.
                call.respondJson(
                    HttpStatusCode.UnprocessableEntity,
                    ApiErrorResponse(
                        ApiError(
                            code = "TOOL_CALLING_UNSUPPORTED",
                            message = "the profile '${profile.name}' has not been measured for tool calling",
                        ),
                    ),
                )
            } else {
                val titler = ConversationTitler(
                    prompt = PromptService(),
                    persist = context.conversations::setConversationTitle,
                )
                call.streamInvestigation(
                    investigationService(context, collectionId, profile, call.principal.user.id),
                    InvestigateRequest(collectionId, body.question, profile, prompt = prompt, limits = preset.limits, reasoning = preset.reasoning),
                    runningTurns,
                    activeTurnIds,
                    context::documentTitleOf,
                    // Titled once, from the opening question, when the first turn has finished and
                    // been persisted. Continue never re-titles, and a failed title call is silent.
                    onFinished = { conversationId -> titler.title(conversationId, body.question, profile) },
                )
            }
        }
    }

    post("/api/investigations/{id}/continue") {
        call.handle {
            val conversationId = call.conversationId()
            val body = call.receiveJsonRejectingUnknownFields<InvestigationApiRequest>()
            call.requireCollectionRole(body.collection, infoscry.account.CollectionRole.READER)
            val collection = context.collectionService.requireActiveByNameOrId(body.collection)
            val profile = context.llm.findByName(body.profile) ?: throw NoSuchElementException("no such LLM profile")
            profile.requireDispatchable()
            // Tools stay scoped to the conversation's locked collection even when the request names a
            // different one; an unknown conversation still streams the service's CONVERSATION_NOT_FOUND.
            // Only the user who started the conversation continues it; for anyone else it does not exist.
            context.conversations.ownership(conversationId)?.let { (conversationCollection, owner) ->
                if (owner != call.principal.user.id) throw NoSuchElementException("no investigation with id $conversationId")
                call.requireCollectionRole(conversationCollection.value, infoscry.account.CollectionRole.READER)
            }
            val history = context.investigationLedger.loadInvestigateHistory(conversationId)
            // The turn dispatches through the profile the conversation *locked*, not the one this request
            // names, so the locked snapshot passes the same gate: a conversation whose profile was switched
            // off after it was created must not keep dispatching through the address that was retired.
            history?.profile?.requireDispatchable()
            val preset = EffortResolver.resolve(history?.profile ?: profile, body.limits.effortLevel)
            val lockedCollectionId = history?.collectionId ?: CollectionId(collection.id.value)
            if (!activeTurnIds.add(conversationId)) {
                call.respondJson(
                    HttpStatusCode.Conflict,
                    ApiErrorResponse(ApiError(code = "INVESTIGATION_ALREADY_RUNNING", message = "an investigation turn is already running")),
                )
                return@handle
            }
            try {
                call.streamInvestigation(
                    investigationService(context, lockedCollectionId, profile, call.principal.user.id),
                    InvestigateRequest(
                        CollectionId(collection.id.value),
                        body.question,
                        profile,
                        prompt = history?.prompt ?: shippedPromptFallback(lockedCollectionId),
                        conversationId = conversationId,
                        limits = preset.limits,
                        reasoning = preset.reasoning,
                    ),
                    runningTurns,
                    activeTurnIds,
                    context::documentTitleOf,
                    reservedId = conversationId,
                )
            } catch (failure: Exception) {
                activeTurnIds.remove(conversationId)
                throw failure
            }
        }
    }

    post("/api/investigations/{id}/cancel") {
        call.handle {
            val conversationId = call.conversationId()
            val ownedByCaller = context.conversations.ownership(conversationId)?.second == call.principal.user.id
            val job = runningTurns[conversationId]?.takeIf { ownedByCaller }
            if (job == null) {
                call.respondJson(
                    HttpStatusCode.NotFound,
                    ApiErrorResponse(ApiError(code = "NOT_FOUND", message = "no running investigation turn with id $conversationId")),
                )
            } else {
                job.cancel()
                call.respondJson(HttpStatusCode.OK, CancelInvestigationResponse())
            }
        }
    }
}

private fun ApplicationCall.conversationId(): String =
    parameters["id"]?.takeIf { it.isNotBlank() }
        ?: throw BadRequestException("a conversation id is required in the path")

private fun investigationService(
    context: AppContext,
    collectionId: CollectionId,
    profile: LlmProfile,
    ownerId: infoscry.account.UserId,
): InvestigationService {
    val persistence = object : InvestigatePersistence {
        override fun createConversation(
            collectionId: CollectionId,
            profile: LlmProfile,
            prompt: ResolvedPrompt,
            retrievalSnapshot: String,
        ): String = context.investigationLedger.persistInvestigateConversation(
            collectionId = collectionId,
            ownerId = ownerId,
            profile = profile,
            prompt = prompt,
            retrievalSnapshot = retrievalSnapshot,
        )

        override fun appendTurn(conversationId: String, snapshot: InvestigateTurnSnapshot) {
            snapshot.messages.forEach { (seq, message) ->
                context.investigationLedger.persistInvestigateMessage(conversationId, seq, message, superseded = seq in snapshot.supersededSeqs)
            }
            snapshot.modelCalls.forEach { call ->
                val modelCallId = context.investigationLedger.persistInvestigateModelCall(
                    conversationId = conversationId,
                    provider = call.provider,
                    endpoint = call.endpoint,
                    model = call.model,
                    profileName = call.profileName,
                    promptVersion = call.promptVersion,
                    status = call.status,
                    inputTokens = call.inputTokens,
                    outputTokens = call.outputTokens,
                    cacheReadTokens = call.cacheReadTokens,
                    costUsd = call.costUsd,
                    errorCode = call.errorCode,
                    correctionOf = call.correctionOf,
                )
                call.toolCalls.forEach { tool ->
                    context.investigationLedger.persistInvestigateToolCall(
                        conversationId = conversationId,
                        modelCallId = modelCallId,
                        toolName = tool.toolName,
                        argumentsJson = tool.argumentsJson,
                        resultCode = tool.resultCode,
                        durationMs = tool.durationMs,
                    )
                }
                context.investigationLedger.persistRequestEligibility(modelCallId, conversationId, call.eligibilityEvidenceIds)
                context.investigationLedger.persistRequestOmissions(modelCallId, conversationId, call.omissionGroupLabels)
            }
            snapshot.evidenceEntries.forEach { entry ->
                context.investigationLedger.persistEvidenceLedgerEntry(
                    conversationId, entry.evidenceId, entry.sourceUnitId, entry.locatorJson, entry.excerpt, entry.messageSeq,
                    entry.revisionId,
                )
            }
            snapshot.limitEvents.forEach { event ->
                context.investigationLedger.persistLimitEvent(conversationId, event.eventType, event.message)
            }
            // The turn's calls and cost land in the profile's accumulated counters exactly as
            // persistAsk does, so a price change cannot rewrite history: totals only grow.
            context.investigationLedger.updateUsageTotals(
                profileId = snapshot.profile.id,
                calls = snapshot.modelCalls.size,
                inputTokens = snapshot.modelCalls.sumOf { it.inputTokens ?: 0L },
                outputTokens = snapshot.modelCalls.sumOf { it.outputTokens ?: 0L },
                cacheReadTokens = snapshot.modelCalls.sumOf { it.cacheReadTokens ?: 0L },
                costUsd = snapshot.modelCalls.sumOf { it.costUsd },
            )
        }

        override fun loadHistory(conversationId: String) = context.investigationLedger.loadInvestigateHistory(conversationId)
    }
    return InvestigationService(
        tools = InvestigationTools(
            collectionId, context.search, context.content, context.documents,
            activeRevisionId = context.revisions::activeRevisionId,
            structured = StructuredEvidenceSource(context.content, context.paths),
            entities = context.entityReadService,
        ),
        prompt = PromptService(),
        streamingClient = { selected ->
            when (selected.provider) {
                LlmProvider.OPENAI_COMPATIBLE -> OpenAiCompatibleClient(selected, System::getenv)
                LlmProvider.ANTHROPIC -> AnthropicClient(selected, System::getenv)
            }
        },
        persistence = persistence,
        glossary = context.glossaryService::snapshot,
    )
}

/**
 * Streams one turn as SSE: the collecting coroutine registers in [runningTurns] under the
 * conversation id once `started` arrives and unregisters when the stream ends, so `cancel` can
 * stop the turn at any point and a finished turn does not linger in the registry.
 */
private suspend fun ApplicationCall.streamInvestigation(
    service: InvestigationService,
    request: InvestigateRequest,
    runningTurns: ConcurrentHashMap<String, Job>,
    activeTurnIds: MutableSet<String>,
    /** The display name of a cited document, for the evidence the done event carries. */
    documentTitle: (documentId: String) -> String,
    reservedId: String? = null,
    /** Runs once the stream has ended and been persisted, with the conversation id, for new conversations only. */
    onFinished: (suspend (conversationId: String) -> Unit)? = null,
) {
    respondOutputStream(ContentType.Text.EventStream, HttpStatusCode.OK) {
        var registeredId: String? = reservedId
        // The turn runs in a child job, so `cancel` stops the turn without cancelling the response: a
        // cancelled response is aborted, and the reader would see a broken connection instead of an end.
        val cancelled = coroutineScope {
            val turn = launch {
                val job = coroutineContext.job
                try {
                    service.investigate(request).collect { event ->
                        if (event is InvestigateEvent.Started) {
                            if (registeredId == null) {
                                check(activeTurnIds.add(event.conversationId)) { "an investigation turn is already running" }
                            }
                            registeredId = event.conversationId
                            runningTurns[event.conversationId] = job
                        }
                        write("data: ${ApiJson.encodeToString(event.toWire(documentTitle))}\n\n".toByteArray(StandardCharsets.UTF_8)); flush()
                    }
                } finally {
                    registeredId?.let {
                        runningTurns.remove(it, job)
                        activeTurnIds.remove(it)
                    }
                }
            }
            turn.join()
            turn.isCancelled
        }
        if (cancelled) return@respondOutputStream
        // The turn's events are already flushed, so the reader never waits on the title; the stream
        // stays open until the title exists, which is what makes it appear on the next list read.
        val finishedId = registeredId
        if (finishedId != null) onFinished?.invoke(finishedId)
    }
}

/**
 * A citation a `done` event can resolve: the stable evidence id, the unit that holds the source, and
 * the location inside it. A live citation carries no excerpt — the viewer fetches content by unit id —
 * while stored evidence (an Ask citation or an Investigate ledger entry) carries the excerpt it saved,
 * which is the only copy of that text left once a replacement has removed the unit the excerpt names.
 */
@Serializable
data class EvidenceWire(
    val id: String,
    val documentId: String,
    val unitId: String,
    val locator: SourceLocation,
    val locatorLabel: String,
    /**
     * The revision this excerpt was taken from, or absent when the citation cannot be placed in one.
     *
     * Absent is the honest answer for an old citation: its excerpt belongs to a reading nobody recorded,
     * and a viewer that opened it against the text published now would attribute new text to old evidence.
     * The viewer reads what this field says, and shows the omission as "revision unknown".
     */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val revisionId: String? = null,
    /** The excerpt as the citation saved it; absent on a live citation, which never had one to save. */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val excerpt: String? = null,
    /** The name the reader knows the cited document by, so a citation says which document and not only which page. */
    val documentTitle: String,
)

/** A document's display name: its title when it has one, else its file name, else its id. */
internal fun documentDisplayTitle(title: String?, originalFilename: String?, documentId: String): String =
    title?.takeIf(String::isNotBlank) ?: originalFilename?.takeIf(String::isNotBlank) ?: documentId

/** Looks up the display name of each document a live citation names. */
internal fun AppContext.documentTitleOf(documentId: String): String {
    val document = documents.get(DocumentId(documentId))
    return documentDisplayTitle(document?.title, document?.originalFilename, documentId)
}

@Serializable
internal data class InvestigateWire(
    val type: String,
    val id: String? = null,
    val text: String? = null,
    val callId: String? = null,
    val name: String? = null,
    val arguments: String? = null,
    val resultCode: String? = null,
    val durationMs: Long? = null,
    val inputTokens: Long? = null,
    val outputTokens: Long? = null,
    val valid: Boolean? = null,
    val code: String? = null,
    val message: String? = null,
    // Optional and empty by default so delta/usage/citation/started/tool/error keep their exact
    // shapes; NEVER keeps even `done` unchanged while no evidence exists.
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val evidence: List<EvidenceWire> = emptyList(),
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val resolvedLimits: InvestigationLimits? = null,
)

internal fun InvestigateEvent.toWire(documentTitle: (documentId: String) -> String = { it }) = when (this) {
    is InvestigateEvent.Started -> InvestigateWire("started", id = conversationId, resolvedLimits = resolvedLimits)
    is InvestigateEvent.Delta -> InvestigateWire("delta", text = text)
    is InvestigateEvent.ToolCall -> InvestigateWire("tool", callId = callId, name = name, arguments = arguments)
    is InvestigateEvent.ToolResult -> InvestigateWire("tool", callId = callId, name = name, resultCode = resultCode, durationMs = durationMs)
    is InvestigateEvent.Usage -> InvestigateWire("usage", inputTokens = inputTokens, outputTokens = outputTokens)
    is InvestigateEvent.Citation -> InvestigateWire("citation", id = evidenceId, valid = valid)
    is InvestigateEvent.Done -> InvestigateWire("done", text = answer, evidence = evidence.map {
        EvidenceWire(
            id = it.id,
            documentId = it.documentId,
            unitId = it.unitId,
            locator = it.locator,
            locatorLabel = it.locatorLabel,
            revisionId = it.revisionId,
            documentTitle = documentTitle(it.documentId),
        )
    })
    is InvestigateEvent.Error -> InvestigateWire("error", code = code, message = message)
    is InvestigateEvent.Limit -> InvestigateWire("limit", code = code, message = message)
    is InvestigateEvent.AnswerStart -> InvestigateWire("answer-start")
}

/**
 * The prompt handed to a continue whose conversation is unknown. The service answers
 * CONVERSATION_NOT_FOUND before it reads the prompt, so this builds the shipped Default without
 * touching the collection's prompt rows.
 */
private fun shippedPromptFallback(collectionId: CollectionId): ResolvedPrompt {
    val shipped = ShippedPrompts.prompt(collectionId, LlmPromptRole.INVESTIGATE)
    return ResolvedPrompt(id = null, name = shipped.name, version = shipped.version, body = shipped.body)
}
