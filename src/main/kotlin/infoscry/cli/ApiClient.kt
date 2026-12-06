package infoscry.cli

import io.ktor.http.encodeURLPathPart
import infoscry.server.PutCorrectionRequest
import infoscry.server.PreviewCorrectionRequest
import infoscry.server.CorrectionRuleWire
import infoscry.server.CorrectionPreviewWire
import infoscry.server.CorrectionListWire
import infoscry.server.GlossaryGroupWire
import infoscry.server.GlossaryListWire
import infoscry.server.GlossaryTermWire
import infoscry.server.PutGlossaryGroupRequest
import infoscry.correction.CorrectionRuleInput
import infoscry.collection.CollectionPrompts
import infoscry.collection.RolePrompts
import infoscry.domain.CollectionId
import infoscry.domain.Collection
import infoscry.domain.Job
import infoscry.domain.JobId
import infoscry.llm.CollectionPrompt
import infoscry.llm.LlmPromptRole
import infoscry.server.ApiErrorResponse
import infoscry.server.ApiJson
import infoscry.server.CollectionResponse
import infoscry.server.CollectionPromptsWire
import infoscry.server.CollectionsResponse
import infoscry.server.CreatePromptRequest
import infoscry.server.PromptDefaultWire
import infoscry.server.PromptWire
import infoscry.server.RolePromptsWire
import infoscry.server.SetPromptDefaultRequest
import infoscry.server.UpdatePromptRequest
import infoscry.server.CreateCollectionRequest
import infoscry.server.IgnorePatternsBody
import infoscry.server.ImportAcceptedResponse
import infoscry.server.ImportRequest
import infoscry.server.JobResponse
import infoscry.server.ReindexAcceptedResponse
import infoscry.server.SearchResponse
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.timeout
import io.ktor.client.request.preparePost
import io.ktor.client.statement.bodyAsChannel
import io.ktor.utils.io.readUTF8Line
import io.ktor.utils.io.writeFully
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.client.request.url

/**
 * A failure the server reported, in the words it used.
 *
 * The CLI does not invent its own error text for a server-side failure: the status the API returned is
 * the contract (423 means retry later, 409 means the name is taken), and its message already names what
 * the caller should do.
 */
class RemoteApiFailure(val code: String, override val message: String) : IllegalStateException(message)

/**
 * Where the CLI finds the server and how it proves who it is: `INFOSCRY_URL` (default
 * `http://127.0.0.1:8080`) and the personal access token in `INFOSCRY_TOKEN`.
 *
 * The token is a credential, so [toString] never shows it.
 */
class ServerAddress(val url: String, internal val token: String) {
    override fun toString(): String = "ServerAddress(url=$url)"

    companion object {
        const val DEFAULT_URL = "http://127.0.0.1:8080"

        /** The address in [environment], or a [CliFailure] that says how to get a token when there is none. */
        fun fromEnvironment(environment: Map<String, String> = System.getenv()): ServerAddress {
            val url = environment["INFOSCRY_URL"]?.trim()?.trimEnd('/')?.takeIf { it.isNotEmpty() } ?: DEFAULT_URL
            require(url.startsWith("http://") || url.startsWith("https://")) { "INFOSCRY_URL must be an http or https URL, was '$url'" }
            val token = environment["INFOSCRY_TOKEN"]?.trim()?.takeIf { it.isNotEmpty() }
                ?: throw CliFailure(
                    "INFOSCRY_TOKEN is not set. Sign in to InfoScry at $url, create a personal access token " +
                        "under Account, and export it as INFOSCRY_TOKEN.",
                )
            return ServerAddress(url, token)
        }
    }
}

/**
 * The CLI's HTTP client of the InfoScry server. Every request carries the personal access token.
 */
class ApiClient(
    address: ServerAddress,
    private val client: HttpClient = HttpClient(CIO) {
        install(HttpTimeout)
        defaultRequest { headers.append(HttpHeaders.Authorization, "Bearer ${address.token}") }
    },
) : AutoCloseable {

    private val base: String = address.url

    suspend fun listCollections(): List<Collection> =
        ApiJson.decodeFromString<CollectionsResponse>(expect(client.get("$base/api/collections"))).collections

    suspend fun createCollection(
        name: String,
        description: String? = null,
        ocrLanguages: String? = null,
    ): Collection {
        val request = CreateCollectionRequest(name = name, description = description, ocrLanguages = ocrLanguages)
        val response = client.post("$base/api/collections") {
            contentType(ContentType.Application.Json)
            setBody(ApiJson.encodeToString(request))
        }
        return ApiJson.decodeFromString<CollectionResponse>(expect(response)).collection
    }

    /** The ignore patterns of the collection named or identified by [collection]. */
    suspend fun ignorePatterns(collection: String): List<String> {
        val id = resolveCollectionId(collection)
        val response = client.get("$base/api/collections/$id/ignore-patterns")
        return ApiJson.decodeFromString<IgnorePatternsBody>(expect(response)).patterns
    }

    /** Replaces the collection's ignore patterns; the server validates them and answers with the saved list. */
    suspend fun setIgnorePatterns(collection: String, patterns: List<String>): List<String> {
        val id = resolveCollectionId(collection)
        val response = client.put("$base/api/collections/$id/ignore-patterns") {
            contentType(ContentType.Application.Json)
            setBody(ApiJson.encodeToString(IgnorePatternsBody(patterns)))
        }
        return ApiJson.decodeFromString<IgnorePatternsBody>(expect(response)).patterns
    }

    /** The prompts of the collection named or identified by [collection], the shipped Default first in each role. */
    suspend fun listPrompts(collection: String): CollectionPrompts {
        val id = resolveCollectionId(collection)
        val response = client.get("$base/api/collections/$id/prompts")
        val wire = ApiJson.decodeFromString<CollectionPromptsWire>(expect(response))
        val collectionId = CollectionId(id)
        return CollectionPrompts(
            coreRules = wire.coreRules,
            ask = wire.ask.toDomain(collectionId, LlmPromptRole.ASK),
            investigate = wire.investigate.toDomain(collectionId, LlmPromptRole.INVESTIGATE),
        )
    }

    suspend fun createPrompt(collection: String, role: LlmPromptRole, name: String, body: String): CollectionPrompt {
        val id = resolveCollectionId(collection)
        val response = client.post("$base/api/collections/$id/prompts") {
            contentType(ContentType.Application.Json)
            setBody(ApiJson.encodeToString(CreatePromptRequest(role = role, name = name, body = body)))
        }
        return ApiJson.decodeFromString<PromptWire>(expect(response)).toDomain(CollectionId(id), role)
    }

    suspend fun updatePrompt(
        collection: String,
        role: LlmPromptRole,
        promptId: String,
        name: String,
        body: String,
    ): CollectionPrompt {
        val id = resolveCollectionId(collection)
        val response = client.put("$base/api/collections/$id/prompts/$promptId") {
            contentType(ContentType.Application.Json)
            setBody(ApiJson.encodeToString(UpdatePromptRequest(name = name, body = body)))
        }
        return ApiJson.decodeFromString<PromptWire>(expect(response)).toDomain(CollectionId(id), role)
    }

    suspend fun deletePrompt(collection: String, promptId: String) {
        val id = resolveCollectionId(collection)
        expect(client.delete("$base/api/collections/$id/prompts/$promptId"))
    }

    /** Selects the default for [role]; the server answers with the id it now holds. */
    suspend fun setPromptDefault(collection: String, role: LlmPromptRole, promptId: String): String {
        val id = resolveCollectionId(collection)
        val response = client.put("$base/api/collections/$id/prompt-defaults/${role.name.lowercase()}") {
            contentType(ContentType.Application.Json)
            setBody(ApiJson.encodeToString(SetPromptDefaultRequest(promptId = promptId)))
        }
        return ApiJson.decodeFromString<PromptDefaultWire>(expect(response)).defaultId
    }

    suspend fun listCorrections(collection: String): CorrectionListWire {
        val id = resolveCollectionId(collection)
        return ApiJson.decodeFromString(expect(client.get("$base/api/collections/$id/corrections")))
    }

    suspend fun putCorrection(collection: String, ruleId: String, input: CorrectionRuleInput): CorrectionRuleWire {
        val id = resolveCollectionId(collection)
        val response = client.put("$base/api/collections/$id/corrections/${ruleId.encodeURLPathPart()}") {
            contentType(ContentType.Application.Json)
            setBody(ApiJson.encodeToString(PutCorrectionRequest(input.find, input.replace, input.exactCase)))
        }
        return ApiJson.decodeFromString(expect(response))
    }

    suspend fun deleteCorrection(collection: String, ruleId: String) {
        val id = resolveCollectionId(collection)
        expect(client.delete("$base/api/collections/$id/corrections/${ruleId.encodeURLPathPart()}"))
    }

    suspend fun previewCorrection(collection: String, input: CorrectionRuleInput): CorrectionPreviewWire {
        val id = resolveCollectionId(collection)
        val response = client.post("$base/api/collections/$id/corrections/preview") {
            contentType(ContentType.Application.Json)
            setBody(ApiJson.encodeToString(PreviewCorrectionRequest(input.find, input.replace, input.exactCase)))
        }
        return ApiJson.decodeFromString(expect(response))
    }

    suspend fun listGlossary(collection: String): GlossaryListWire {
        val id = resolveCollectionId(collection)
        return ApiJson.decodeFromString(expect(client.get("$base/api/collections/$id/glossary")))
    }

    suspend fun putGlossaryGroup(collection: String, groupId: String, terms: List<GlossaryTermWire>): GlossaryGroupWire {
        val id = resolveCollectionId(collection)
        val response = client.put("$base/api/collections/$id/glossary/${groupId.encodeURLPathPart()}") {
            contentType(ContentType.Application.Json)
            setBody(ApiJson.encodeToString(PutGlossaryGroupRequest(terms)))
        }
        return ApiJson.decodeFromString(expect(response))
    }

    suspend fun entityCensus(collection: String, profileId: String?, again: Boolean): infoscry.server.EntityCensusWire {
        val id = resolveCollectionId(collection)
        val query = buildList {
            profileId?.let { add("profileId=${it.encodeURLPathPart()}") }
            if (again) add("again=true")
        }.joinToString("&").let { if (it.isEmpty()) "" else "?$it" }
        return ApiJson.decodeFromString(expect(client.get("$base/api/collections/$id/entities/extraction$query")))
    }

    suspend fun startEntityExtraction(collection: String, request: infoscry.server.StartEntityExtractionRequest): Job {
        val id = resolveCollectionId(collection)
        val response = client.post("$base/api/collections/$id/entities/extraction") {
            contentType(ContentType.Application.Json)
            setBody(ApiJson.encodeToString(request))
        }
        return ApiJson.decodeFromString<JobResponse>(expect(response)).job.toDomain()
    }

    suspend fun entitySettings(collection: String): infoscry.server.EntitySettingsWire {
        val id = resolveCollectionId(collection)
        return ApiJson.decodeFromString(expect(client.get("$base/api/collections/$id/entities/settings")))
    }

    suspend fun listEntities(collection: String, type: String?, name: String?, limit: Int): infoscry.entity.EntityPage {
        val id = resolveCollectionId(collection)
        val query = buildList {
            type?.let { add("type=${it.encodeURLPathPart()}") }
            name?.let { add("name=${it.encodeURLPathPart()}") }
            add("limit=$limit")
        }.joinToString("&")
        return ApiJson.decodeFromString(expect(client.get("$base/api/collections/$id/entities?$query")))
    }

    suspend fun deleteGlossaryGroup(collection: String, groupId: String) {
        val id = resolveCollectionId(collection)
        expect(client.delete("$base/api/collections/$id/glossary/${groupId.encodeURLPathPart()}"))
    }

    private fun RolePromptsWire.toDomain(collectionId: CollectionId, role: LlmPromptRole) = RolePrompts(
        defaultId = defaultId,
        prompts = prompts.map { it.toDomain(collectionId, role) },
    )

    private fun PromptWire.toDomain(collectionId: CollectionId, role: LlmPromptRole) = CollectionPrompt(
        id = id,
        collectionId = collectionId,
        role = role,
        name = name,
        body = body,
        version = version,
        builtIn = builtIn,
    )

    private suspend fun resolveCollectionId(reference: String): String {
        val all = listCollections()
        return (all.firstOrNull { it.id.value == reference } ?: all.firstOrNull { it.name.equals(reference, ignoreCase = true) })
            ?.id?.value
            ?: throw NoSuchElementException("no usable collection named or identified by '$reference'")
    }

    suspend fun listJobs(limit: Int): List<Job> =
        ApiJson.decodeFromString<infoscry.server.JobsResponse>(
            expect(client.get("$base/api/jobs?limit=$limit")),
        ).jobs.map { it.toDomain() }

    /** Uploads one local file to [collectionId] for import, streamed from disk. */
    suspend fun upload(collectionId: String, file: java.nio.file.Path): infoscry.server.UploadResponse {
        val response = client.post("$base/api/collections/${collectionId.encodeURLPathPart()}/uploads") {
            headers.append(infoscry.server.UPLOAD_FILENAME_HEADER, file.fileName.toString().encodeURLPathPart())
            setBody(object : io.ktor.http.content.OutgoingContent.WriteChannelContent() {
                override val contentType: ContentType = ContentType.Application.OctetStream
                override val contentLength: Long = java.nio.file.Files.size(file)
                override suspend fun writeTo(channel: io.ktor.utils.io.ByteWriteChannel) {
                    java.nio.file.Files.newInputStream(file).use { input ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            channel.writeFully(buffer, 0, read)
                        }
                    }
                }
            })
            timeout { requestTimeoutMillis = io.ktor.client.plugins.HttpTimeoutConfig.INFINITE_TIMEOUT_MS }
        }
        return ApiJson.decodeFromString(expect(response))
    }

    suspend fun previewImport(request: infoscry.server.ImportPreviewRouteRequest): infoscry.jobs.ImportPreview {
        val response = client.post("$base/api/imports/preview") {
            contentType(ContentType.Application.Json)
            setBody(ApiJson.encodeToString(request))
        }
        return ApiJson.decodeFromString(expect(response))
    }

    suspend fun enqueueImport(request: ImportRequest): ImportAcceptedResponse {
        val response = client.post("$base/api/imports") {
            contentType(ContentType.Application.Json)
            setBody(ApiJson.encodeToString(request))
        }
        return ApiJson.decodeFromString<ImportAcceptedResponse>(expect(response))
    }

    /**
     * Searches the collection the server serves.
     *
     * This is a read, so a CLI asks the server rather than contending for the data directory's lock;
     * the filters travel as query parameters because that is what `GET /api/search` takes, and the
     * server resolves the collection the same way the collection commands do, by name or id.
     */
    suspend fun search(
        collection: String,
        query: String,
        mode: String?,
        filters: infoscry.search.SearchFilters,
        limit: Int,
    ): infoscry.search.SearchOutcome {
        val response = client.get("$base/api/search") {
            url {
                parameters.append("collection", collection)
                parameters.append("q", query)
                mode?.let { parameters.append("mode", it) }
                filters.mediaTypes.forEach { parameters.append("mediaType", it) }
                filters.filenameOrPathContains?.let { parameters.append("path", it) }
                filters.titleAuthorOrLanguageContains?.let { parameters.append("text", it) }
                filters.importedFrom?.let { parameters.append("from", it) }
                filters.importedUntil?.let { parameters.append("until", it) }
                filters.statuses.forEach { parameters.append("status", it.name) }
                if (filters.ocrOnly) parameters.append("ocrOnly", "true")
                parameters.append("limit", limit.toString())
            }
        }
        val body = ApiJson.decodeFromString<SearchResponse>(expect(response))
        return infoscry.search.SearchOutcome(
            hits = body.hits.map { hit ->
                infoscry.search.SearchHit(
                    collectionId = infoscry.domain.CollectionId(hit.collectionId),
                    documentId = infoscry.domain.DocumentId(hit.documentId),
                    unitId = infoscry.domain.ContentUnitId(hit.unitId),
                    chunkOrdinal = hit.chunkOrdinal,
                    text = hit.text,
                    highlighted = hit.highlighted,
                    locator = hit.locator,
                    locatorLabel = hit.locatorLabel,
                    matchedBy = hit.matchedBy.map { infoscry.search.SearchMode.valueOf(it) }.toSet(),
                )
            },
            staleFiltered = body.staleFiltered,
        )
    }

    /** Hands a rebuild to the server that owns the data directory. */
    suspend fun enqueueReindex(collection: String?): ReindexAcceptedResponse {
        val request = infoscry.server.ReindexApiRequest(collection = collection)
        val response = client.post("$base/api/reindex") {
            contentType(ContentType.Application.Json)
            setBody(ApiJson.encodeToString(request))
        }
        return ApiJson.decodeFromString<ReindexAcceptedResponse>(expect(response))
    }

    /** One job's current state, which is what `import --wait` polls. */
    suspend fun getJob(id: JobId): Job =
        ApiJson.decodeFromString<JobResponse>(expect(client.get("$base/api/jobs/${id.value}"))).job.toDomain()

    /** One job's per-document results. */
    suspend fun importItems(id: JobId): List<infoscry.storage.ImportItem> =
        ApiJson.decodeFromString<infoscry.server.ImportItemsResponse>(
            expect(client.get("$base/api/jobs/${id.value}/items")),
        ).items.map { it.toDomain() }

    suspend fun cancelJob(id: JobId): Job {
        val response = client.post("$base/api/jobs/${id.value}/cancel") {
        }
        return ApiJson.decodeFromString<JobResponse>(expect(response)).job.toDomain()
    }

    override fun close() {
        client.close()
    }


    private fun infoscry.server.JobApiView.toDomain() = Job(
        id = id,
        type = type,
        state = state,
        createdAt = createdAt,
        updatedAt = updatedAt,
        collectionId = collectionId,
        stage = stage,
        completed = completed,
        total = total,
        errorCode = errorCode,
        cancelRequested = cancelRequested,
    )

    /**
     * One item as the server describes it.
     *
     * The server's row carries the file's own name and a message it derived from the failure code, so both
     * are taken as they come: a server-attached import now reports the same per-file detail a local one does.
     * The item key and the source path stay empty -- the key identifies a row inside the import's own table,
     * and the absolute path a file was selected from is the archive's own bookkeeping rather than part of
     * this read, so an item from the server is named by its [sourceName].
     */
    private fun infoscry.server.ImportItemApiView.toDomain() = infoscry.storage.ImportItem(
        id = id,
        jobId = jobId,
        itemKey = "",
        documentId = documentId,
        sourcePath = "",
        sourceName = sourceName,
        outcome = outcome,
        errorCode = errorCode,
        errorMessage = errorMessage,
        createdAt = createdAt,
        updatedAt = updatedAt,
    )

    /**
     * Asks a question and hands each streamed event to [onEvent] as it arrives. A refusal before the stream
     * starts (an unknown profile, a disabled one, an unknown prompt) is a [RemoteApiFailure].
     */
    internal suspend fun ask(request: infoscry.server.AskApiRequest, onEvent: (infoscry.server.AskWire) -> Unit) {
        client.preparePost("$base/api/ask") {
            contentType(ContentType.Application.Json)
            setBody(ApiJson.encodeToString(request))
            timeout { requestTimeoutMillis = io.ktor.client.plugins.HttpTimeoutConfig.INFINITE_TIMEOUT_MS }
        }.execute { response ->
            if (!response.status.isSuccess()) {
                expect(response)
                return@execute
            }
            val channel = response.bodyAsChannel()
            while (true) {
                val line = channel.readUTF8Line() ?: break
                if (!line.startsWith("data: ")) continue
                onEvent(ApiJson.decodeFromString<infoscry.server.AskWire>(line.removePrefix("data: ")))
            }
        }
    }

    // ---- LLM profiles ----

    suspend fun listLlmProfiles(): infoscry.server.LlmProfilesResponse =
        ApiJson.decodeFromString(expect(client.get("$base/api/llm/profiles")))

    suspend fun createLlmProfile(request: infoscry.server.LlmProfileRequest): infoscry.server.LlmProfileApiView =
        ApiJson.decodeFromString<infoscry.server.LlmProfileResponse>(
            expect(
                client.post("$base/api/llm/profiles") {
                    contentType(ContentType.Application.Json)
                    setBody(ApiJson.encodeToString(request))
                },
            ),
        ).profile

    suspend fun setLlmDefault(role: LlmPromptRole, profileId: String): infoscry.server.LlmDefaultResponse =
        ApiJson.decodeFromString(
            expect(
                client.put("$base/api/llm/defaults/${role.name}") {
                    contentType(ContentType.Application.Json)
                    setBody(ApiJson.encodeToString(infoscry.server.LlmDefaultRequest(profileId)))
                },
            ),
        )

    suspend fun probeLlmProfile(profileId: String): infoscry.server.LlmProfileProbeResponse =
        ApiJson.decodeFromString(
            expect(
                client.post("$base/api/llm/profiles/${profileId.encodeURLPathPart()}/probe") {
                    timeout { requestTimeoutMillis = io.ktor.client.plugins.HttpTimeoutConfig.INFINITE_TIMEOUT_MS }
                },
            ),
        )

    private suspend fun expect(response: HttpResponse): String {
        val body = response.bodyAsText()
        if (response.status.isSuccess()) return body
        val error = runCatching { ApiJson.decodeFromString<ApiErrorResponse>(body).error }.getOrNull()
        throw RemoteApiFailure(
            code = error?.code ?: "HTTP_${response.status.value}",
            message = error?.message ?: "the server answered ${response.status} without a message",
        )
    }
}
