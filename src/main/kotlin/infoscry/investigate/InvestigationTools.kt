package infoscry.investigate

import infoscry.ask.ContextPacker
import infoscry.ask.StructuredEvidenceSource
import infoscry.domain.CollectionId
import infoscry.domain.ContentUnit
import infoscry.domain.ContentUnitId
import infoscry.image.ImageIdentity
import infoscry.domain.Document
import infoscry.domain.DocumentId
import infoscry.domain.DocumentStatus
import infoscry.domain.SourceLocation
import infoscry.entity.EntityGoneException
import infoscry.entity.EntityId
import infoscry.entity.EntityLine
import infoscry.entity.EntityReadService
import infoscry.entity.EntityType
import infoscry.llm.ToolDefinition
import infoscry.search.SearchFilters
import infoscry.search.SearchMode
import infoscry.search.SearchOutcome
import infoscry.search.SearchService
import infoscry.search.SearchUnavailableException
import infoscry.storage.ContentStore
import infoscry.storage.ContentUnitSummary
import infoscry.storage.DocumentStore
import java.nio.charset.StandardCharsets
import java.util.Locale
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Transient
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Bounded evidence read from one collection. IDs are opaque; no path ever appears. */
@Serializable
data class ToolEvidence(
    val evidenceId: String,
    val sourceUnitId: String,
    val locator: SourceLocation,
    val locatorLabel: String,
    val text: String,
    val truncated: Boolean,
    /**
     * The revision this text was read from, or null when that cannot be proven. Never serialized: the tool
     * result the model receives is its own payload, and provenance belongs to the evidence ledger.
     */
    @Transient val revisionId: String? = null,
    /** Owning document for the source unit, retained for citation routing but never sent to the model. */
    @Transient val documentId: String = "",
)

/** The outcome of one tool call: either the exact JSON [payloadJson] the model receives, or a typed failure. */
sealed interface ToolResult {
    data class Success(val payloadJson: String, val evidence: List<ToolEvidence>) : ToolResult
    data class Failure(val code: String, val message: String) : ToolResult
}

/** The retrieval boundary the tools read through; kept separable so the tools are testable without an index. */
fun interface InvestigationSearch {
    fun search(queryText: String, mode: SearchMode, filters: SearchFilters): SearchOutcome
}

/**
 * The five bounded Investigate tools, all fixed to one [collectionId].
 *
 * The model may only pass opaque ids and safe filters: every tool re-checks the stored collection of the
 * document or unit it names, `search_collection` forces its own collection scope, and no schema or payload
 * ever carries a path. Each encoded result — payload JSON plus evidence text, both measured as UTF-8 bytes —
 * is capped at [maxResultBytes]; excerpts are shortened at line or word boundaries before anything is
 * dropped, and a result whose bare metadata cannot fit fails with `CONTEXT_BUDGET_EXCEEDED` instead of
 * emitting broken JSON.
 */
class InvestigationTools(
    private val collectionId: CollectionId,
    private val search: InvestigationSearch,
    private val content: ContentStore,
    private val documents: DocumentStore,
    private val maxResultBytes: Int = DEFAULT_MAX_RESULT_BYTES,
    /**
     * The revision a document publishes now. A unit read directly is the live reading, so this is the
     * revision its text belongs to; null for a document with no published revision.
     */
    private val activeRevisionId: (DocumentId) -> String? = { null },
    /**
     * Renders units whose page has a structure as Markdown; null sends every unit's own text, as before.
     */
    private val structured: StructuredEvidenceSource? = null,
    /**
     * Extracted people, places and events. Its three tools are offered only when the collection has a finished
     * extraction, and their results are pointers: they never carry evidence, so nothing they say can be cited.
     */
    private val entities: EntityReadService? = null,
) {
    constructor(
        collectionId: CollectionId,
        search: SearchService,
        content: ContentStore,
        documents: DocumentStore,
        maxResultBytes: Int = DEFAULT_MAX_RESULT_BYTES,
        activeRevisionId: (DocumentId) -> String? = { null },
        structured: StructuredEvidenceSource? = null,
        entities: EntityReadService? = null,
    ) : this(collectionId, InvestigationSearch(search::search), content, documents, maxResultBytes, activeRevisionId, structured, entities)

    init {
        require(maxResultBytes > 0) { "maxResultBytes must be positive, was $maxResultBytes" }
    }

    /** The five tool definitions exactly as the model sees them; no path or scope parameter among them. */
    val definitions: List<ToolDefinition> = listOf(
        ToolDefinition(TOOL_SEARCH, SEARCH_DESCRIPTION, SEARCH_SCHEMA),
        ToolDefinition(TOOL_DOCUMENT_METADATA, DOCUMENT_METADATA_DESCRIPTION, DOCUMENT_ID_SCHEMA),
        ToolDefinition(TOOL_DOCUMENT_STRUCTURE, DOCUMENT_STRUCTURE_DESCRIPTION, DOCUMENT_ID_SCHEMA),
        ToolDefinition(TOOL_READ_UNIT, READ_UNIT_DESCRIPTION, UNIT_ID_SCHEMA),
        ToolDefinition(TOOL_READ_ADJACENT, READ_ADJACENT_DESCRIPTION, ADJACENT_SCHEMA),
    ) + if (entities?.available(collectionId) == true) {
        listOf(
            ToolDefinition(TOOL_FIND_ENTITIES, FIND_ENTITIES_DESCRIPTION, FIND_ENTITIES_SCHEMA),
            ToolDefinition(TOOL_ENTITY_PROFILE, ENTITY_PROFILE_DESCRIPTION, ENTITY_PROFILE_SCHEMA),
            ToolDefinition(TOOL_ENTITY_CONNECTIONS, ENTITY_CONNECTIONS_DESCRIPTION, ENTITY_CONNECTIONS_SCHEMA),
        )
    } else {
        emptyList()
    }

    fun execute(name: String, argumentsJson: String): ToolResult {
        var nextId = 0
        return execute(name, argumentsJson) { "S${++nextId}" }
    }

    fun execute(name: String, argumentsJson: String, nextEvidenceId: () -> String): ToolResult = when (name) {
        TOOL_SEARCH -> searchCollection(argumentsJson, nextEvidenceId)
        TOOL_DOCUMENT_METADATA -> documentMetadata(argumentsJson)
        TOOL_DOCUMENT_STRUCTURE -> documentStructure(argumentsJson)
        TOOL_READ_UNIT -> readUnit(argumentsJson, nextEvidenceId)
        TOOL_READ_ADJACENT -> readAdjacent(argumentsJson, nextEvidenceId)
        TOOL_FIND_ENTITIES, TOOL_ENTITY_PROFILE, TOOL_ENTITY_CONNECTIONS -> {
            val graph = entities?.takeIf { it.available(collectionId) }
            when {
                graph == null -> ToolResult.Failure(CODE_UNKNOWN_TOOL, "no tool named '$name'")
                name == TOOL_FIND_ENTITIES -> findEntities(graph, argumentsJson)
                name == TOOL_ENTITY_PROFILE -> entityProfile(graph, argumentsJson)
                else -> entityConnections(graph, argumentsJson)
            }
        }
        else -> ToolResult.Failure(CODE_UNKNOWN_TOOL, "no tool named '$name'")
    }

    private fun findEntities(graph: EntityReadService, argumentsJson: String): ToolResult = parse<FindEntitiesArgs>(argumentsJson) { args ->
        val type = args.type?.takeUnless(String::isBlank)?.let { EntityType.valueOf(it.uppercase(Locale.ROOT)) }
        val limit = (args.limit ?: DEFAULT_ENTITY_LIMIT).coerceIn(1, MAX_ENTITY_LIMIT)
        val rows = graph.list(collectionId, type, args.name, args.reviewedOnly ?: false, 0, limit).rows
            .map { FoundEntity(it.id, it.type.name, it.displayName, it.mentions, it.documents, it.toReview) }
            .toMutableList()
        boundedGraph(listOf(rows)) { JSON.encodeToString(rows) }
    }

    private fun entityProfile(graph: EntityReadService, argumentsJson: String): ToolResult = parse<EntityProfileArgs>(argumentsJson) { args ->
        val profile = lookup { graph.entity(collectionId, EntityId(args.entityId), args.reviewedOnly ?: false) }
            ?: return ToolResult.Failure(CODE_NOT_FOUND, "the requested entity is not in this collection")
        val limit = (args.limit ?: DEFAULT_LINE_LIMIT).coerceIn(1, MAX_LINE_LIMIT)
        val lines = (profile.timeline + profile.mentions.flatMap { it.lines }).take(limit).map(::graphLine).toMutableList()
        val connections = profile.connections.take(MAX_CONNECTIONS)
            .map { ConnectionPayload(it.entityId, escape(it.name), it.labels.map(::escape), it.sources) }
            .toMutableList()
        boundedGraph(listOf(lines, connections)) {
            JSON.encodeToString(
                ProfilePayload(
                    profile.id, profile.type.name, escape(profile.displayName), profile.names.map(::escape),
                    profile.mentionCount, profile.documentCount, connections, lines,
                ),
            )
        }
    }

    private fun entityConnections(graph: EntityReadService, argumentsJson: String): ToolResult = parse<EntityConnectionsArgs>(argumentsJson) { args ->
        val found = lookup { graph.connections(collectionId, EntityId(args.entityId), EntityId(args.otherEntityId), args.reviewedOnly ?: false) }
            ?: return ToolResult.Failure(CODE_NOT_FOUND, "one of the requested entities is not in this collection")
        val shared = found.sharedUnits.map(::graphLine).toMutableList()
        val relations = found.relations.map(::graphLine).toMutableList()
        val via = found.via.map { ViaPayload(it.entityId, escape(it.name)) }.toMutableList()
        boundedGraph(listOf(shared, relations, via)) {
            JSON.encodeToString(ConnectionsPayload(found.entityId, found.otherEntityId, shared, relations, via))
        }
    }

    /** A lookup that names nothing (never seen, or removed with its last text) answers null. */
    private inline fun <T> lookup(block: () -> T?): T? = try {
        block()
    } catch (_: EntityGoneException) {
        null
    }

    private fun graphLine(line: EntityLine): GraphLine = GraphLine(
        contentUnitId = line.unitId,
        documentId = line.documentId,
        locatorLabel = line.locatorLabel,
        excerpt = escape(line.excerpt),
        status = line.status.name,
        relation = line.label?.let(::escape),
        other = line.otherName?.let(::escape),
        otherEntityId = line.otherEntityId,
        date = line.dateFrom?.let { date -> line.clockFrom?.let { "$date ${it.take(5)}" } ?: date } ?: line.timeText?.let(::escape),
        textChanged = line.textChanged,
    )

    /**
     * Fits a graph result under [maxResultBytes]: excerpts are shortened step by step first, then rows are dropped
     * from the end of the last non-empty list in [rowLists], and a result that cannot fit even empty fails. A graph
     * result never carries evidence.
     */
    private fun boundedGraph(rowLists: List<MutableList<out Any>>, encode: () -> String): ToolResult {
        val lines = rowLists.flatten().filterIsInstance<GraphLine>()
        val originals = lines.map { it.excerpt } // by position: a line's equality changes as its excerpt shrinks
        for (cap in EXCERPT_CAPS) {
            lines.forEachIndexed { index, line -> line.excerpt = shorten(originals[index], cap) }
            val payload = encode()
            if (payload.utf8Bytes() <= maxResultBytes) return ToolResult.Success(payload, emptyList())
        }
        while (rowLists.any { it.isNotEmpty() }) {
            rowLists.last { it.isNotEmpty() }.let { it.removeAt(it.size - 1) }
            val payload = encode()
            if (payload.utf8Bytes() <= maxResultBytes) return ToolResult.Success(payload, emptyList())
        }
        return ToolResult.Failure(CODE_BUDGET_EXCEEDED, "this result exceeds the ${maxResultBytes}-byte tool cap even without excerpt text")
    }

    private fun shorten(text: String, maxChars: Int): String =
        if (text.length <= maxChars) text else prefixWithinUtf8(text, maxChars).trimEnd() + "…"

    private fun searchCollection(argumentsJson: String, nextEvidenceId: () -> String): ToolResult = parse<SearchArgs>(argumentsJson) { args ->
        val session = structured?.session(collectionId)
        val outcome = try {
            search.search(args.query, modeOf(args.searchMode), filtersOf(args.filters))
        } catch (unavailable: SearchUnavailableException) {
            return ToolResult.Failure(CODE_SEARCH_UNAVAILABLE, "${unavailable.code}: ${unavailable.remedy}")
        }
        val limit = (args.limit ?: DEFAULT_SEARCH_LIMIT).coerceIn(1, MAX_SEARCH_LIMIT)
        val items = outcome.hits.asSequence()
            .filter { it.collectionId == collectionId } // never trust a hit to name our scope
            .take(limit)
            .map { hit ->
                EvidenceItem(
                    hit.unitId.value,
                    hit.locator,
                    hit.locatorLabel,
                    escape(session?.textOf(hit) ?: hit.text),
                    revisionId = hit.revisionId,
                    documentId = hit.documentId.value,
                )
            }
            .toMutableList()
        bounded(items, { size -> size - 1 }, nextEvidenceId) // drop the lowest-ranked hit only as a last resort
    }

    private fun documentMetadata(argumentsJson: String): ToolResult = parse<DocumentIdArg>(argumentsJson) { args ->
        val document = scopedDocument(DocumentId(args.documentId))
            ?: return ToolResult.Failure(CODE_NOT_FOUND, "the requested document is not readable here")
        val payload = JSON.encodeToString(
            DocumentMetadataPayload(
                documentId = document.id.value,
                mediaType = document.mediaType,
                originalFilename = document.originalFilename,
                sizeBytes = document.sizeBytes,
                status = document.status.name,
                title = document.title,
                author = document.author,
                language = document.language,
                createdAt = document.createdAt,
                updatedAt = document.updatedAt,
                errorCode = document.errorCode,
                errorMessage = document.errorMessage,
            ),
        )
        bound(payload, emptyList())
    }

    private fun documentStructure(argumentsJson: String): ToolResult = parse<DocumentIdArg>(argumentsJson) { args ->
        val document = scopedDocument(DocumentId(args.documentId))
            ?: return ToolResult.Failure(CODE_NOT_FOUND, "the requested document is not readable here")
        val entries = content.listStructure(document.id).map { StructurePayload(it.id.value, it.ordinal, it.locator) }
        // Keep the leading entries: the listing is capped like every other result, and the ordinals
        // themselves tell the model how much of the document it is seeing.
        var low = 0
        var high = entries.size
        while (low < high) {
            val mid = (low + high + 1) / 2
            if (JSON.encodeToString(entries.take(mid)).utf8Bytes() <= maxResultBytes) low = mid else high = mid - 1
        }
        if (low == 0) {
            return ToolResult.Failure(
                CODE_BUDGET_EXCEEDED,
                "this result exceeds the ${maxResultBytes}-byte tool cap even without excerpt text",
            )
        }
        val payload = JSON.encodeToString(entries.take(low))
        ToolResult.Success(payload, emptyList())
    }

    private fun readUnit(argumentsJson: String, nextEvidenceId: () -> String): ToolResult = parse<UnitIdArg>(argumentsJson) { args ->
        val unit = scopedUnit(ContentUnitId(args.contentUnitId))
            ?: return ToolResult.Failure(CODE_NOT_FOUND, "the requested content unit is not readable here")
        val revisionId = provableRevision(unit.documentId, listOf(unit))
        val session = structured?.session(collectionId)
        bounded(mutableListOf(itemOf(unit, revisionId, session)), { 0 }, nextEvidenceId)
    }

    private fun readAdjacent(argumentsJson: String, nextEvidenceId: () -> String): ToolResult = parse<AdjacentArgs>(argumentsJson) { args ->
        val unit = scopedUnit(ContentUnitId(args.contentUnitId))
            ?: return ToolResult.Failure(CODE_NOT_FOUND, "the requested content unit is not readable here")
        val before = (args.before ?: 0).coerceIn(0, MAX_ADJACENT)
        val after = (args.after ?: 0).coerceIn(0, MAX_ADJACENT)
        val beforeUnits = if (before == 0) emptyList() else content
            .listUnits(unit.documentId, afterOrdinal = maxOf(-1, unit.ordinal - before - 1), limit = before)
            .filter { it.ordinal < unit.ordinal } // the requested unit itself is not a neighbour
            .filterNot { ImageIdentity.isImageOrdinal(it.ordinal) } // an image is a figure, not the text around a page
        val afterUnits = if (after == 0) emptyList() else content
            .listUnits(unit.documentId, afterOrdinal = unit.ordinal, limit = after)
            .filterNot { ImageIdentity.isImageOrdinal(it.ordinal) }

        val revisionId = provableRevision(unit.documentId, beforeUnits + unit + afterUnits)
        val session = structured?.session(collectionId)
        val items = ArrayList<EvidenceItem>(before + 1 + after)
        beforeUnits.forEach { items += itemOf(it, revisionId, session) }
        items += itemOf(unit, revisionId, session)
        afterUnits.forEach { items += itemOf(it, revisionId, session) }
        val sides = FarthestNeighbour(beforeRemaining = items.size - 1 - afterUnits.size)
        bounded(items, { size -> sides.dropIndex(size) }, nextEvidenceId)
    }

    private fun scopedDocument(id: DocumentId): Document? =
        documents.get(id)?.takeIf { it.collectionId == collectionId }

    private fun scopedUnit(id: ContentUnitId): ContentUnit? {
        val unit = content.readUnit(id) ?: return null
        val document = documents.get(unit.documentId) ?: return null
        return if (document.collectionId == collectionId) unit else null
    }

    private fun itemOf(unit: ContentUnit, revisionId: String?, session: StructuredEvidenceSource.Session?): EvidenceItem =
        EvidenceItem(
            unit.id.value,
            unit.locator,
            unit.locator.describe(),
            escape(session?.unitText(unit) ?: unit.extractedText),
            revisionId = revisionId,
            documentId = unit.documentId.value,
        )

    /**
     * The revision [units] were read from, or null when that cannot be proven.
     *
     * A unit read directly is the live reading, so its revision is the one the document publishes. A
     * publication can switch between the read and this lookup, which would label old text with the new
     * revision; so the lookup runs before and after a re-read of the units, and any disagreement in the
     * revision or in a unit's text leaves the evidence without one ("revision unknown") instead of with a
     * revision that might not be its own.
     */
    private fun provableRevision(documentId: DocumentId, units: List<ContentUnit>): String? {
        val before = activeRevisionId(documentId) ?: return null
        val unchanged = units.all { content.readUnit(it.id)?.extractedText == it.extractedText }
        return before.takeIf { unchanged && activeRevisionId(documentId) == before }
    }

    private fun filtersOf(arg: SearchFiltersArg?): SearchFilters = SearchFilters(
        collectionId = collectionId,
        mediaTypes = arg?.mediaTypes.orEmpty(),
        titleAuthorOrLanguageContains = arg?.titleAuthorOrLanguageContains?.takeUnless(String::isBlank),
        importedFrom = arg?.importedFrom?.takeUnless(String::isBlank),
        importedUntil = arg?.importedUntil?.takeUnless(String::isBlank),
        statuses = arg?.statuses.orEmpty().mapTo(HashSet()) { DocumentStatus.valueOf(it) },
        ocrOnly = arg?.ocrOnly ?: false,
    )

    private fun modeOf(argument: String?): SearchMode = when (argument?.uppercase(Locale.ROOT)) {
        null -> SearchMode.HYBRID
        "KEYWORD" -> SearchMode.KEYWORD
        "SEMANTIC" -> SearchMode.SEMANTIC
        "HYBRID" -> SearchMode.HYBRID
        else -> throw IllegalArgumentException("unknown search mode '$argument'")
    }

    /** Parses and validates one tool call; anything a model can pass is untrusted. */
    private inline fun <reified T : Any> parse(argumentsJson: String, block: (T) -> ToolResult): ToolResult = try {
        block(JSON.decodeFromString<T>(argumentsJson))
    } catch (_: SerializationException) {
        ToolResult.Failure(CODE_INVALID_ARGUMENTS, "the tool arguments are not valid JSON for this tool")
    } catch (_: IllegalArgumentException) {
        ToolResult.Failure(CODE_INVALID_ARGUMENTS, "the tool arguments are not valid JSON for this tool")
    }

    /**
     * Fits [items] under [maxResultBytes]: the payload JSON plus each evidence text, all as UTF-8 bytes.
     * Texts are shortened at line or word boundaries first, whole results are dropped only when no text
     * can shrink, and a single result that cannot fit even without its text fails the call.
     */
    private fun bounded(items: MutableList<EvidenceItem>, dropIndex: (Int) -> Int, nextEvidenceId: () -> String): ToolResult {
        items.forEach { it.evidenceId = nextEvidenceId() }
        while (true) {
            if (totalBytes(items) <= maxResultBytes) {
                return ToolResult.Success(JSON.encodeToString(items.map { it.entry }), items.map { it.entry })
            }
            if (shortenToFit(items)) continue // a shrink that fits resolves the result on the next pass
            if (items.size > 1) {
                items.removeAt(dropIndex(items.size))
            } else {
                return ToolResult.Failure(
                    CODE_BUDGET_EXCEEDED,
                    "this result exceeds the ${maxResultBytes}-byte tool cap even without excerpt text",
                )
            }
        }
    }

    /** The exact cap measure: the encoded payload JSON plus every evidence text, in UTF-8 bytes. */
    private fun totalBytes(items: List<EvidenceItem>): Int =
        JSON.encodeToString(items.map { it.entry }).utf8Bytes() + items.sumOf { it.text.utf8Bytes() }

    /**
     * Shortens the largest text to the longest line- or word-boundary prefix bringing the whole result
     * under the cap. The payload embeds each text, so a leftover-bytes estimate goes negative on a large
     * unit; instead the budget is searched against the real encoded total, which is monotone in the
     * prefix. False when even an empty largest text cannot fit.
     */
    private fun shortenToFit(items: MutableList<EvidenceItem>): Boolean {
        val largest = items.maxByOrNull { it.text.utf8Bytes() } ?: return false
        val original = largest.text
        if (original.isEmpty()) return false
        fun fits(budget: Int): Boolean {
            largest.text = prefixWithinUtf8(original, budget)
            return totalBytes(items) <= maxResultBytes
        }
        if (!fits(0)) {
            largest.text = original
            return false
        }
        var low = 0
        var high = original.utf8Bytes()
        while (low < high) {
            val mid = (low + high + 1) / 2
            if (fits(mid)) low = mid else high = mid - 1
        }
        fits(low)
        if (largest.text != original) largest.truncated = true
        return true
    }

    /** The longest prefix fitting [maxBytes], refined to a line or word boundary when one lies inside it. */
    private fun prefixWithinUtf8(text: String, maxBytes: Int): String {
        var bytes = 0
        var end = 0
        while (end < text.length) {
            val nextBytes = bytes + text.substring(end, end + 1).toByteArray(StandardCharsets.UTF_8).size
            if (nextBytes > maxBytes) break
            bytes = nextBytes
            end += 1
        }
        if (end == text.length) return text
        val boundary = maxOf(text.lastIndexOf('\n', end - 1), text.lastIndexOf(' ', end - 1))
        if (boundary > 0) return text.substring(0, boundary)
        return text.substring(0, end)
    }

    private fun bound(payload: String, evidence: List<ToolEvidence>): ToolResult {
        val size = payload.utf8Bytes() + evidence.sumOf { it.text.utf8Bytes() }
        return if (size <= maxResultBytes) {
            ToolResult.Success(payload, evidence)
        } else {
            ToolResult.Failure(
                CODE_BUDGET_EXCEEDED,
                "this result exceeds the ${maxResultBytes}-byte tool cap even without excerpt text",
            )
        }
    }

    /** Delivers text with the evidence-frame delimiters neutralized exactly as the Ask packer does. */
    private fun escape(text: String): String = ContextPacker.escapeEvidence(text)

    private fun String.utf8Bytes(): Int = toByteArray(StandardCharsets.UTF_8).size

    /** One bounded evidence row being reduced; a whole row is a unit of truncation, never half of one. */
    private class EvidenceItem(
        val sourceUnitId: String,
        val locator: SourceLocation,
        val locatorLabel: String,
        var text: String,
        var truncated: Boolean = false,
        var evidenceId: String = "",
        val revisionId: String? = null,
        val documentId: String = "",
    ) {
        val entry: ToolEvidence get() = ToolEvidence(evidenceId, sourceUnitId, locator, locatorLabel, text, truncated, revisionId, documentId)
    }

    /** Drops the farther of the two outer neighbours first, so the requested unit keeps its context. */
    private class FarthestNeighbour(private var beforeRemaining: Int) {
        fun dropIndex(size: Int): Int {
            val afterRemaining = size - 1 - beforeRemaining
            return if (beforeRemaining > afterRemaining) {
                beforeRemaining -= 1
                0
            } else {
                size - 1
            }
        }
    }

    @Serializable
    private data class SearchArgs(
        val query: String,
        val searchMode: String? = null,
        val filters: SearchFiltersArg? = null,
        val limit: Int? = null,
    )

    /** Only the collection-safe criteria; a caller can neither name a scope nor probe paths. */
    @Serializable
    private data class SearchFiltersArg(
        val mediaTypes: Set<String>? = null,
        val titleAuthorOrLanguageContains: String? = null,
        val importedFrom: String? = null,
        val importedUntil: String? = null,
        val statuses: Set<String>? = null,
        val ocrOnly: Boolean? = null,
    )

    @Serializable
    private data class DocumentIdArg(val documentId: String)

    @Serializable
    private data class FindEntitiesArgs(val name: String? = null, val type: String? = null, val reviewedOnly: Boolean? = null, val limit: Int? = null)

    @Serializable
    private data class EntityProfileArgs(val entityId: String, val reviewedOnly: Boolean? = null, val limit: Int? = null)

    @Serializable
    private data class EntityConnectionsArgs(val entityId: String, val otherEntityId: String, val reviewedOnly: Boolean? = null)

    @Serializable
    private data class FoundEntity(val entityId: String, val type: String, val name: String, val mentions: Int, val documents: Int, val unreviewed: Int)

    /** One pointer into the collection; `status` says whether anybody reviewed it. */
    @Serializable
    private data class GraphLine(
        val contentUnitId: String,
        val documentId: String,
        val locatorLabel: String,
        var excerpt: String,
        val status: String,
        val relation: String? = null,
        val other: String? = null,
        val otherEntityId: String? = null,
        val date: String? = null,
        val textChanged: Boolean = false,
    )

    @Serializable
    private data class ConnectionPayload(val entityId: String, val name: String, val labels: List<String>, val sources: Int)

    @Serializable
    private data class ProfilePayload(
        val entityId: String,
        val type: String,
        val name: String,
        val otherNames: List<String>,
        val mentionCount: Int,
        val documentCount: Int,
        val connections: List<ConnectionPayload>,
        val lines: List<GraphLine>,
    )

    @Serializable
    private data class ViaPayload(val entityId: String, val name: String)

    @Serializable
    private data class ConnectionsPayload(
        val entityId: String,
        val otherEntityId: String,
        val sharedUnits: List<GraphLine>,
        val relations: List<GraphLine>,
        val via: List<ViaPayload>,
    )

    @Serializable
    private data class UnitIdArg(val contentUnitId: String)

    @Serializable
    private data class AdjacentArgs(
        val contentUnitId: String,
        val before: Int? = null,
        val after: Int? = null,
    )

    @Serializable
    private data class DocumentMetadataPayload(
        val documentId: String,
        val mediaType: String,
        val originalFilename: String,
        val sizeBytes: Long,
        val status: String,
        val title: String?,
        val author: String?,
        val language: String?,
        val createdAt: String,
        val updatedAt: String,
        val errorCode: String?,
        val errorMessage: String?,
    )

    @Serializable
    private data class StructurePayload(
        val contentUnitId: String,
        val ordinal: Int,
        val locator: SourceLocation,
    )

    private companion object {
        const val DEFAULT_MAX_RESULT_BYTES = 2_048
        const val MAX_SEARCH_LIMIT = 10
        const val DEFAULT_SEARCH_LIMIT = 10
        const val MAX_ADJACENT = 5
        const val DEFAULT_ENTITY_LIMIT = 10
        const val MAX_ENTITY_LIMIT = 25
        const val DEFAULT_LINE_LIMIT = 20
        const val MAX_LINE_LIMIT = 50
        const val MAX_CONNECTIONS = 10
        val EXCERPT_CAPS = listOf(Int.MAX_VALUE, 240, 120, 60, 0)

        const val TOOL_FIND_ENTITIES = "find_entities"
        const val TOOL_ENTITY_PROFILE = "entity_profile"
        const val TOOL_ENTITY_CONNECTIONS = "entity_connections"
        const val NOT_CITABLE = "Results point to units; read them with read_content_unit before citing."
        const val FIND_ENTITIES_DESCRIPTION = "Find people, organizations, places and events extracted from this collection by name and type, with how often they are mentioned. $NOT_CITABLE"
        const val ENTITY_PROFILE_DESCRIPTION = "List one entity's timeline, relations and mentions, each with the content unit it comes from and whether it was reviewed. $NOT_CITABLE"
        const val ENTITY_CONNECTIONS_DESCRIPTION = "Show how two entities connect: units mentioning both, relations between them, and up to five entities linked to both. $NOT_CITABLE"
        const val FIND_ENTITIES_SCHEMA = """{"type":"object","properties":{"name":{"type":"string"},"type":{"type":"string","enum":["PERSON","ORGANIZATION","PLACE","EVENT"]},"reviewedOnly":{"type":"boolean"},"limit":{"type":"integer"}}}"""
        const val ENTITY_PROFILE_SCHEMA = """{"type":"object","properties":{"entityId":{"type":"string"},"reviewedOnly":{"type":"boolean"},"limit":{"type":"integer"}},"required":["entityId"]}"""
        const val ENTITY_CONNECTIONS_SCHEMA = """{"type":"object","properties":{"entityId":{"type":"string"},"otherEntityId":{"type":"string"},"reviewedOnly":{"type":"boolean"}},"required":["entityId","otherEntityId"]}"""

        const val TOOL_SEARCH = "search_collection"
        const val TOOL_DOCUMENT_METADATA = "get_document_metadata"
        const val TOOL_DOCUMENT_STRUCTURE = "list_document_structure"
        const val TOOL_READ_UNIT = "read_content_unit"
        const val TOOL_READ_ADJACENT = "read_adjacent_units"

        const val CODE_UNKNOWN_TOOL = "UNKNOWN_TOOL"
        const val CODE_INVALID_ARGUMENTS = "INVALID_ARGUMENTS"
        const val CODE_NOT_FOUND = "NOT_FOUND"
        const val CODE_BUDGET_EXCEEDED = "CONTEXT_BUDGET_EXCEEDED"
        const val CODE_SEARCH_UNAVAILABLE = "SEARCH_UNAVAILABLE"

        const val SEARCH_DESCRIPTION = "Search this conversation's documents by keyword, semantic, or hybrid mode; returns the top matching reading units with their source locations."
        const val DOCUMENT_METADATA_DESCRIPTION = "Return metadata about one document: media type, size, status, title, author, language, and timestamps."
        const val DOCUMENT_STRUCTURE_DESCRIPTION = "List a document's reading units in order with their source locations."
        const val READ_UNIT_DESCRIPTION = "Read one content unit's extracted text, bounded to the allowed excerpt size."
        const val READ_ADJACENT_DESCRIPTION = "Read neighboring content units around one unit, within the same document, bounded by the excerpt cap."

        const val DOCUMENT_ID_SCHEMA = """{"type":"object","properties":{"documentId":{"type":"string"}},"required":["documentId"]}"""
        const val UNIT_ID_SCHEMA = """{"type":"object","properties":{"contentUnitId":{"type":"string"}},"required":["contentUnitId"]}"""
        const val ADJACENT_SCHEMA = """{"type":"object","properties":{"contentUnitId":{"type":"string"},"before":{"type":"integer"},"after":{"type":"integer"}},"required":["contentUnitId"]}"""
        const val SEARCH_SCHEMA = """{"type":"object","properties":{"query":{"type":"string"},"searchMode":{"type":"string","enum":["KEYWORD","SEMANTIC","HYBRID"]},"filters":{"type":"object","properties":{"mediaTypes":{"type":"array","items":{"type":"string"}},"titleAuthorOrLanguageContains":{"type":"string"},"importedFrom":{"type":"string"},"importedUntil":{"type":"string"},"statuses":{"type":"array","items":{"type":"string"}},"ocrOnly":{"type":"boolean"}}},"limit":{"type":"integer"}},"required":["query"]}"""

        val JSON: Json = Json
    }
}
