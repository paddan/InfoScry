package infoscry.jobs

import infoscry.chunk.Chunker
import infoscry.config.AppPaths
import infoscry.correction.CandidateCorrector
import infoscry.document.RevisionPublicationService
import infoscry.domain.Collection
import infoscry.domain.CollectionId
import infoscry.domain.CollectionLifecycle
import infoscry.domain.Document
import infoscry.domain.DocumentId
import infoscry.domain.DocumentStatus
import infoscry.embedding.DocumentEmbedder
import infoscry.embedding.EmbeddingException
import infoscry.embedding.GpuRuntime
import infoscry.embedding.GpuUnavailableException
import infoscry.embedding.ModelManager
import infoscry.extract.ExtractionEvent
import infoscry.extract.ExtractionFingerprint
import infoscry.extract.ExtractionInput
import infoscry.extract.ExtractionSettings
import infoscry.extract.ExtractionSink
import infoscry.extract.PAGES_WITHOUT_TEXT_METADATA
import infoscry.extract.PdfExtractor
import infoscry.extract.UnitBoundary
import infoscry.extract.UnsupportedMediaTypeException
import infoscry.image.ImageExtractionMode
import infoscry.image.ImageIdentity
import infoscry.image.ImageStage
import infoscry.image.ImageWarnings
import infoscry.image.ParentUnit
import infoscry.image.ParentUnitContext
import infoscry.ocr.CandidateRevisionPhases
import infoscry.ocr.ExternalPageAllowanceExceededException
import infoscry.ocr.OcrSettingsSnapshot
import infoscry.ocr.PageImage
import infoscry.ocr.PageImageRenderer
import infoscry.ocr.PageStructureStore
import infoscry.search.DocumentRow
import infoscry.search.SearchIndex
import infoscry.storage.CollectionNotActiveException
import infoscry.storage.CollectionStore
import infoscry.storage.ContentStore
import infoscry.storage.DocumentBeingDeletedException
import infoscry.storage.DocumentRevisionStore
import infoscry.storage.DocumentStore
import infoscry.storage.PageApproval
import infoscry.storage.PublicationPhase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.apache.pdfbox.Loader
import org.apache.pdfbox.io.IOUtils

/**
 * How one existing managed copy's reading ended.
 *
 * The caller decides what a result means to *it* — an import records a file outcome, a retry records the
 * document's own status — which is why this is a result and not a side effect.
 */
internal sealed interface IngestResult {

    /** Every unit was delivered, and the document is chunked, embedded and published. */
    data object Complete : IngestResult

    /**
     * The pipeline has nowhere durable to put units, so extraction was not run at all. The caller decides
     * what the document's status is, because only the caller knows what it was before.
     */
    data object NoUnitStore : IngestResult

    /** The attempt failed, and [DocumentIngest.ingest]'s reporter has already recorded why. */
    data object Failed : IngestResult
}

/**
 * Reads one *existing* managed copy into committed, searchable content.
 *
 * This is the half of ingestion that both attempts share and neither owns: an import reached its
 * document by copying a source file, a retry reached the same document through an identifier it already
 * had. What they have in common is what happens next — select an extractor for the managed bytes, commit
 * the units an earlier attempt has not already committed, chunk them, embed them, and publish them. That
 * is this class, so the two paths cannot drift apart about what "read again" means.
 *
 * What deliberately is *not* here:
 *
 * - **Copying or classifying bytes.** A retry must never be routed through the import path's duplicate
 *   detection, so the classification belongs to the caller that has new bytes to classify.
 * - **Deciding the document's outcome.** The caller has its own record to keep (an import item, a
 *   document status) and supplies [ingest]'s failure reporter, which runs while the attempt's own permit
 *   is held.
 * - **Skipping failed units.** [ingest] is told whether this attempt resumes (skip what was committed,
 *   failed ones included) or retries (revisit what failed). See [ExtractionSink.retryKeys].
 */
internal class DocumentIngest(
    private val paths: AppPaths,
    private val collections: CollectionStore,
    private val documents: DocumentStore,
    private val pipeline: ImportPipeline,
    private val content: ContentStore,
    private val chunker: Chunker,
    private val index: () -> SearchIndex,
    private val documentEmbedder: () -> DocumentEmbedder?,
    private val maxChunksPerDocument: Int,
    /**
     * Where a published reading becomes a revision.
     *
     * An import's text is already the document's published content, so it is recorded as a published
     * revision rather than staged as one: the reading a later replacement has to name as its base is a
     * revision from the moment the import finishes, and the text it replaced stays readable after it.
     */
    private val revisions: DocumentRevisionStore,
    /**
     * Where a staged reading's approved pages are published.
     *
     * An import in check-and-improve mode stages its reading as a candidate rather than committing it, so
     * the reading reaches the archive through the publication service like any other revision: the pages
     * nobody owes a decision about become the document's text, and the pages that do still owe one are left
     * out of it.
     */
    private val publication: RevisionPublicationService,
    /** Applies the collection's corrections to a staged reading and records them on a plain import's revision. */
    private val corrector: CandidateCorrector? = null,
    /** Starts the collection's correction job, for a published import that does not follow today's list. */
    private val requestCorrections: (CollectionId) -> Unit = {},
) {

    /** What a staged reading becomes: its passages, their vectors, and the publication of its pages. */
    private val phases = CandidateRevisionPhases(
        revisions = revisions,
        chunker = chunker,
        publication = publication,
    )

    /** The documents being read or waited for, each with how many attempts hold or await its lock. */
    private val readings = mutableMapOf<DocumentId, Reading>()

    private class Reading {
        val lock = Mutex()
        var attempts = 0
    }

    /**
     * Runs [block] as the only attempt that reads this document.
     *
     * Two jobs can reach one document at once — the same bytes in two imports, or an import of a document that
     * is being retried — and two readings of it would do the work twice and write over each other. The second
     * waits here, holding no mutation permit, and has to look at the document again once it is let in.
     */
    suspend fun <T> readingAlone(documentId: DocumentId, block: suspend () -> T): T {
        val reading = synchronized(readings) { readings.getOrPut(documentId, ::Reading).also { it.attempts++ } }
        try {
            return reading.lock.withLock { block() }
        } finally {
            synchronized(readings) { if (--reading.attempts == 0) readings.remove(documentId) }
        }
    }

    /**
     * Reads [document]'s bytes at [managedPath] under [settings] and publishes the result.
     *
     * [revisitFailedUnits] is the one thing that separates an explicit retry from a crash resume: a retry
     * is handed only the units an earlier attempt committed *successfully*, so the ones that failed are
     * read again, while a resume skips them as known results.
     *
     * Every failure is handed to [onFailure] — which the caller runs under its own record permit — and
     * reported as [IngestResult.Failed]; a deletion or a tombstoned collection is not a failure of this
     * document and travels as the exception it is.
     */
    suspend fun ingest(
        collection: Collection,
        settings: ExtractionSettings,
        document: Document,
        managedPath: java.nio.file.Path,
        stage: JobStage,
        revisitFailedUnits: Boolean,
        onFailure: suspend (code: String, message: String) -> Unit,
        /**
         * The attempt's authority for sending this document's pages off this machine, or null when it has
         * none. It is the caller's because only the caller knows what the allowance belongs to — an import
         * job's twenty files share one, an operation's one document has its own.
         */
        dispatch: infoscry.ocr.OcrDispatchAuthority? = null,
        /**
         * The OCR selection this attempt was admitted with, recorded on the revision the reading becomes so
         * the history can say how it was read. Null for an attempt that recorded none.
         */
        reading: OcrSettingsSnapshot? = null,
    ): IngestResult {
        // The bytes are classified under the boundary that refuses a document the deletion removed. The
        // deletion parks the managed copy of a document it owns, and it can do that between this file's attach
        // and this read: bytes that are gone because of that are this file's cancellation, not an unreadable
        // document, and the two cannot be told apart after the fact. Inside one permit the guard and the read
        // are decided together, so the deletion can only be seen before them — never in between.
        val mediaType = stage.run(STAGE_RECORD) {
            if (documents.isDeletionTarget(document.id)) throw DocumentBeingDeletedException(document.id)
            pipeline.detector.detect(managedPath)
        }
        // The reader is selected once and asked about its runtime, rather than selected again per event: what
        // an attempt's fingerprint records has to be the runtime its *own* reader will read the pages with.
        val extractor = try {
            pipeline.registry.select(mediaType.value)
        } catch (unsupported: UnsupportedMediaTypeException) {
            onFailure(unsupported.code, "the pipeline has no extractor for ${mediaType.value}")
            return IngestResult.Failed
        }

        // Which sink this document's units go to is decided per document, because a check-and-improve
        // attempt's reading is a candidate revision of the document it read — a revision that has to name its
        // own document, which the pipeline cannot know when it is built. It is decided from the extractor
        // selected for this document's format as well as from the mode: a format that reports no page images
        // has nothing check-and-improve could read again, so its units commit as the ordinary published text
        // they have always been rather than as a proposal nobody could act on.
        val sink = pipeline.sinkFor(document.id, settings.ocrMode, extractor.pageImageSupport, reading)

        if (!sink.storesUnits) {
            // No durable unit store exists, so the extraction phase is an explicit no-op: extraction is not
            // run, because the committed text would be thrown away as soon as it was produced.
            return IngestResult.NoUnitStore
        }

        stage.run(STAGE_RECORD) { documents.updateStatus(document.id, DocumentStatus.EXTRACTING) }

        // What this attempt reads under is the runtime admission recorded, when it recorded one: the
        // identity travels in the settings, and nothing here asks the reader what it is *now*, so a restart
        // resumes the runtime it was admitted with rather than discovering a newly installed one and
        // adopting it. The one case that still has to ask is an attempt whose settings record no runtime at
        // all — a payload written before admission probed, or an engine that could not describe itself —
        // because then there is no identity for the fingerprint to be computed from, and the reader's own
        // answer is the only identity those pages can be keyed by. An absent identity is never treated as
        // though it were a discovered one: it is a value of its own, so nothing recorded is ever confused
        // with something that was discovered later.
        val settings = if (settings.ocrAttempt?.runtimeIdentity == null) {
            settings.withRuntimeIdentity(extractor::runtimeIdentity)
        } else {
            settings
        }
        val fingerprint = ExtractionFingerprint.of(document.sha256, settings)

        val input = ExtractionInput(
            documentId = document.id,
            managedPath = managedPath,
            artifactRoot = paths.artifactsDir(collection.id, document.id),
            settings = settings,
            fingerprint = fingerprint,
            // Which keys may be skipped is the whole difference between a resume and a retry.
            committedUnitKeys = if (revisitFailedUnits) {
                sink.retryKeys(document.id, fingerprint)
            } else {
                sink.committedKeys(document.id, fingerprint)
            },
            boundary = StageBoundary(stage),
            originalFilename = document.originalFilename,
            dispatch = dispatch,
            // A candidate's pages name the images they were read from, so those renders outlive the attempt.
            retainsPageImages = sink.stagesForReview,
            keepsEmptyPictures = reading != null && reading.imageExtraction != ImageExtractionMode.OFF,
        )

        var finished = false
        var lastFailureCode: String? = null
        var keptWithoutReading = false
        try {
            // The collector commits inside the boundary's permit: a flow is collected inline, so `emit` does
            // not return until the sink has stored that unit, and the permit is still held while it does.
            // The events are read on the way past because the document's own outcome depends on them: only a
            // flow that reported it delivered everything may be called extracted.
            pipeline.registry.extract(input, mediaType.value).collect { event ->                when (event) {
                    is ExtractionEvent.Finished -> {
                        finished = true
                        keptWithoutReading = event.metadata.containsKey(PdfExtractor.EMPTY_READING_PAGES_METADATA) ||
                            event.metadata.containsKey(PAGES_WITHOUT_TEXT_METADATA)
                    }
                    is ExtractionEvent.UnitFailed -> lastFailureCode = event.code
                    // An announcement changes what the document's progress reads, not what this attempt
                    // decides about it: the sink persists it and the outcome is unaffected.
                    is ExtractionEvent.Progress -> Unit
                    is ExtractionEvent.UnitReady -> Unit
                }
                sink.deliver(document.id, fingerprint, event)
                if (sink.stagesForReview) {
                    when (event) {
                        is ExtractionEvent.Progress -> content.recordProgress(document.id, fingerprint, event.unitKind, event.totalUnits)
                        is ExtractionEvent.UnitReady -> content.recordProgress(document.id, fingerprint, event.unit.locator.unitKind, null)
                        else -> Unit
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (notActive: CollectionNotActiveException) {
            // The collection is being deleted. That is not this document's problem: the attempt is over and
            // the runner records it as such.
            throw notActive
        } catch (deleted: DocumentBeingDeletedException) {
            // One file's document was removed while this attempt was reading it, and the removal outlived
            // the check that noticed it: a failure reporter would try to write the row and its item
            // reference that the deletion has already taken away. The attempt's own record of that is the
            // item's `CANCELLED` disposition, which the caller writes when this exception reaches it.
            throw deleted
        } catch (exhausted: ExternalPageAllowanceExceededException) {
            // The page was refused before dispatch. Persist the named failure on the document and its
            // import item before letting the job runner fail the attempt; committed earlier units remain
            // available for a later retry.
            onFailure("MORE_PAGES_THAN_CONFIRMED", exhausted.message ?: "the run needed more pages than were confirmed")
            throw exhausted
        } catch (failure: Exception) {
            onFailure(codeFor(failure), failure.message ?: "the extractor failed without a message")
            return IngestResult.Failed
        }

        if (!finished) {
            // The extractor stopped without saying it delivered everything: a refusal it recognised before
            // it had a unit to name, or an abort in the middle. What it did commit stays committed — a page
            // read before the abort is still evidence — but the document is reported as failed rather than as
            // extracted with warnings, because nothing about it is complete enough to search.
            val code = lastFailureCode
                ?: content.loadCheckpoints(document.id, fingerprint).lastOrNull { !it.succeeded }?.errorCode
                ?: EXTRACTION_FAILED
            onFailure(code, ImportJobHandler.messageFor(code))
            return IngestResult.Failed
        }

        var warned = lastFailureCode != null || keptWithoutReading
        if (sink.stagesForReview && lastFailureCode != null) {
            // One page that could not be read does not fail the document: the pages that were read are
            // published and the document is complete with a warning. Two cases still fail. A reading with no
            // page at all has nothing to publish. A reading that replaces published text would drop the
            // missing page's current text, so that text is kept instead.
            val candidate = sink.candidateRevisionId
            if (candidate == null) {
                onFailure(lastFailureCode ?: EXTRACTION_FAILED, ImportJobHandler.messageFor(lastFailureCode ?: EXTRACTION_FAILED))
                return IngestResult.Failed
            }
            if (revisions.revision(candidate)?.parentRevisionId != null) {
                onFailure(
                    lastFailureCode ?: EXTRACTION_FAILED,
                    "the reading did not finish every page, so the previously published text was kept",
                )
                return IngestResult.Failed
            }
        }
        // The text is complete, so the images found beside it can be delivered into the same sink, before the
        // passages that make their captions searchable are cut. A warning here is a warning on the document,
        // never a failure of its text.
        val imageWarnings = extractImages(document, mediaType.value, managedPath, fingerprint, sink, stage, reading)
        if (imageWarnings.isNotEmpty()) warned = true
        val imageWarning = ImageWarnings.mostImportant(imageWarnings)

        if (sink.stagesForReview) {
            return publishStagedReading(document, sink, stage, onFailure, warned, imageWarning)
        }

        chunkContent(document, stage)
        if (!embedAndIndex(collection, document, sink, stage, onFailure, reading, warned, imageWarning)) return IngestResult.Failed
        return IngestResult.Complete
    }

    /**
     * Delivers the images of a document whose text this attempt has just completed, one parent unit at a time.
     *
     * The parents are the text units the sink holds for the document, which is what a resumed attempt also
     * finds: an image checkpoint is kept per text fingerprint, so a parent whose images were delivered is not
     * looked at again. Page rasters are rendered only when a region pass needs one, into a directory that is
     * removed afterwards and that an interrupted attempt's next run clears first.
     *
     * @return the distinct warning codes of the stage, which make the document complete with a warning. An
     *   image stage that fails for a reason of its own answers [IMAGE_EXTRACTION_FAILED] rather than failing the
     *   text it was run beside: nothing it left is half a unit, and the next attempt converges from its checkpoints.
     */
    private suspend fun extractImages(
        document: Document,
        mediaType: String,
        managedPath: java.nio.file.Path,
        fingerprint: ExtractionFingerprint,
        sink: ExtractionSink,
        stage: JobStage,
        reading: OcrSettingsSnapshot?,
    ): List<String> {
        val images = pipeline.images ?: return emptyList()
        val snapshot = reading ?: return emptyList()
        val mode = snapshot.imageExtraction
        val artifactRoot = paths.artifactsDir(document.collectionId, document.id)
        val workDirectory = artifactRoot.resolve(ImageParents.PAGES_DIRECTORY)
        try {
            if (mode == ImageExtractionMode.OFF) {
                // An earlier attempt with images on may have left image units beside this attempt's text; with images
                // off the attempt holds none, so a repeat of the same choice converges on the same rows.
                stage.run(STAGE_RECORD) {
                    // The checkpoints go first: a kill between the two steps then leaves units without checkpoints (a
                    // harmless repeat), never checkpoints without units, which would make a later attempt with
                    // images on skip every parent.
                    images.clearCheckpoints(document.id, fingerprint.value)
                    sink.retainImageUnits(document.id, ImageIdentity.ORDINAL_BASE, Int.MAX_VALUE, emptySet())
                }
                return emptyList()
            }
            val parents = stage.run(STAGE_RECORD) {
                ImageParents.clearDirectory(workDirectory)
                parentsOf(document, mediaType, managedPath, sink, mode, artifactRoot, workDirectory, snapshot)
            }
            return images.run(
                document = document,
                managedPath = managedPath,
                artifactRoot = artifactRoot,
                parents = parents,
                mode = mode,
                target = SinkImageTarget(sink, document.id, fingerprint),
                boundary = StageBoundary(stage),
                settings = snapshot,
            ).warnings
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (notActive: CollectionNotActiveException) {
            throw notActive
        } catch (deleted: DocumentBeingDeletedException) {
            throw deleted
        } catch (failure: Exception) {
            LOGGER.atWarn()
                .addKeyValue(COMPONENT_FIELD, INGEST_COMPONENT)
                .addKeyValue(DOCUMENT_FIELD, document.id.value)
                .setCause(failure)
                .log("the images of a document could not be extracted; its text is kept")
            return listOf(IMAGE_EXTRACTION_FAILED)
        } finally {
            runCatching { ImageParents.clearDirectory(workDirectory) }
        }
    }

    /**
     * The text units the sink holds for [document], in reading order, as the units images are found under.
     *
     * An image unit is never a parent. A page's structure is read only when a region pass can use it.
     */
    private fun parentsOf(
        document: Document,
        mediaType: String,
        managedPath: java.nio.file.Path,
        sink: ExtractionSink,
        mode: ImageExtractionMode,
        artifactRoot: java.nio.file.Path,
        workDirectory: java.nio.file.Path,
        snapshot: OcrSettingsSnapshot,
    ): List<ParentUnitContext> {
        fun contextOf(
            unitId: infoscry.domain.ContentUnitId,
            ordinal: Int,
            locator: infoscry.domain.SourceLocation,
            text: String,
            structure: () -> infoscry.ocr.PageStructure?,
        ) = ImageParents.contextOf(
            document, mediaType, managedPath, mode, artifactRoot, workDirectory, snapshot,
            unitId, ordinal, locator, text, structure,
        )
        val candidate = sink.candidateRevisionId
        if (sink.stagesForReview) {
            return candidate?.let { revisions.pages(it) }.orEmpty()
                .filterNot { ImageIdentity.isImageOrdinal(it.ordinal) }
                .map { page ->
                    contextOf(page.unitId, page.ordinal, page.locator, page.extractedText) {
                        page.structureReference?.let { PageStructureStore.read(artifactRoot, it, page.extractedText) }
                    }
                }
        }
        val parents = ArrayList<ParentUnitContext>()
        var afterOrdinal = -1
        while (true) {
            val batch = content.listUnits(document.id, afterOrdinal = afterOrdinal, limit = CHUNK_BATCH)
            if (batch.isEmpty()) break
            batch.forEach { unit ->
                afterOrdinal = unit.ordinal
                if (ImageIdentity.isImageOrdinal(unit.ordinal)) return@forEach
                parents += contextOf(unit.id, unit.ordinal, unit.locator, unit.extractedText) {
                    content.structureOf(unit, artifactRoot)
                }
            }
            if (batch.size < CHUNK_BATCH) break
        }
        return parents
    }

    /**
     * Publishes a complete, approved candidate as one replacement of the document's whole text.
     *
     * The candidate stays separate from the active revision through extraction, chunking and embedding.
     * Publication uses the candidate's recorded parent, so a retry replaces exactly the version it began
     * from and a concurrent publication is refused without dropping the existing text.
     */
    private suspend fun publishStagedReading(
        document: Document,
        sink: ExtractionSink,
        stage: JobStage,
        onFailure: suspend (String, String) -> Unit,
        warned: Boolean,
        imageWarning: String? = null,
    ): IngestResult {
        val candidate = sink.candidateRevisionId
        if (candidate == null) {
            // An empty, finished extraction has no candidate to publish. It is terminal, and it never turns
            // into a request for a person to decide about text that does not exist.
            stage.run(STAGE_RECORD) {
                documents.updateStatus(
                    document.id,
                    DocumentStatus.COMPLETE_WITH_WARNINGS,
                    NO_EXTRACTABLE_CONTENT,
                    "the completed reading produced no pages; the previously published text was kept",
                )
            }
            return IngestResult.Complete
        }
        val embedder = documentEmbedder()
        if (embedder == null) {
            onFailure(ModelManager.MODEL_NOT_INSTALLED_CODE, ModelManager.installRemedy())
            return IngestResult.Failed
        }

        val publicationId = try {
            stage.run(STAGE_CHUNK) {
                documents.updateStatus(document.id, DocumentStatus.CHUNKING)
                corrector?.correct(document.collectionId, document.id, candidate)
            }
            // No operation row: what this reading owes a reader is read from its document's status, which is
            // written below from the publication attempt itself.
            phases.chunkCandidate(
                operationId = null,
                candidate = candidate,
                document = document,
                stage = stage,
                artifactRoot = paths.artifactsDir(document.collectionId, document.id),
            )
            stage.run(STAGE_EMBED) { documents.updateStatus(document.id, DocumentStatus.EMBEDDING) }
            phases.embedCandidate(candidate = candidate, embedder = embedder, stage = stage)
            stage.run(STAGE_INDEX) { documents.updateStatus(document.id, DocumentStatus.INDEXING) }
            // An import's candidate descends from no revision: the document publishes nothing yet, which is
            // exactly what lets the publication service publish the pages it has approved.
            publication.publish(
                documentId = document.id,
                baseRevisionId = revisions.revision(candidate)?.parentRevisionId,
                candidateRevisionId = candidate,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (notActive: CollectionNotActiveException) {
            throw notActive
        } catch (deleted: DocumentBeingDeletedException) {
            throw deleted
        } catch (failure: Exception) {
            onFailure(
                embeddingCodeFor(failure),
                failure.message ?: "the staged reading could not be embedded and published",
            )
            return IngestResult.Failed
        }
        val intent = revisions.intent(publicationId)
        if (intent?.phase != PublicationPhase.PUBLISHED) {
            // A complete reading is either published as a whole or leaves the prior revision active.
            val code = intent?.errorCode
            onFailure(code ?: EMBEDDING_FAILED, intent?.errorMessage ?: "the staged reading could not be published")
            return IngestResult.Failed
        }
        stage.run(STAGE_RECORD) {
            if (warned) {
                documents.updateStatus(
                    document.id, DocumentStatus.COMPLETE_WITH_WARNINGS,
                    imageWarning, imageWarning?.let(ImageWarnings::messageFor),
                )
            } else {
                documents.updateStatus(document.id, DocumentStatus.COMPLETE)
            }
        }
        return IngestResult.Complete
    }

    /**
     * Turns the document's persisted chunks into vectors and publishes them to the search index.
     *
     * This is where ingestion stops being "read this file" and becomes "make it searchable". Embedding
     * runs chunk by chunk inside the mutation permit (the expensive half, and the half that may need the
     * accelerator); the index publication is a single replacement of the document's chunks followed by one
     * commit, done under its own permit after a final lifecycle recheck, and only then is the document
     * marked complete. Cancel before that commit and nothing is durable: a retry replays from the
     * persisted chunks without re-reading the source or re-running OCR.
     */
    private suspend fun embedAndIndex(
        collection: Collection,
        document: Document,
        sink: ExtractionSink,
        stage: JobStage,
        onFailure: suspend (String, String) -> Unit,
        reading: OcrSettingsSnapshot?,
        warned: Boolean,
        imageWarning: String? = null,
    ): Boolean {
        val embedder = documentEmbedder()
        if (embedder == null) {
            onFailure(ModelManager.MODEL_NOT_INSTALLED_CODE, ModelManager.installRemedy())
            return false
        }

        try {
            // The index publishes a single replacement per document, so every row lives in one in-memory
            // list until the commit. A document's rows are bounded by its chunks; the ceiling turns "however
            // large a real archive can get" into a documented limit a later attempt can out-grow. It is
            // checked inside the failure mapping so an over-ceiling document is recorded with an actionable
            // code, and before any embedding work or index publication.
            val chunkCount = content.chunkCount(document.id)
            if (chunkCount > maxChunksPerDocument) {
                throw EmbeddingException(
                    INDEX_TOO_LARGE,
                    "the document has $chunkCount chunks, which exceeds the " +
                        "$maxChunksPerDocument that one attempt may publish in one index transaction",
                )
            }

            stage.run(STAGE_EMBED) { documents.updateStatus(document.id, DocumentStatus.EMBEDDING) }
            val rows = ArrayList<DocumentRow>(chunkCount)
            var afterOrdinal = -1
            while (true) {
                val units = content.listUnits(document.id, afterOrdinal = afterOrdinal, limit = CHUNK_BATCH)
                if (units.isEmpty()) break
                units.forEach { unit ->
                    val chunks = content.chunksOf(unit.id)
                    chunks.chunked(EMBED_BATCH).forEach { batch ->
                        val vectors = stage.run(STAGE_EMBED) {
                            embedder.embedDocuments(batch.map { it.text })
                        }
                        require(vectors.size == batch.size) {
                            "the embedder returned ${vectors.size} vectors for ${batch.size} passages"
                        }
                        batch.forEachIndexed { index, chunk ->
                            rows += DocumentRow(
                                collectionId = collection.id,
                                documentId = document.id,
                                unitId = unit.id,
                                locator = unit.locator,
                                locatorLabel = unit.locator.describe(),
                                chunk = chunk,
                                vector = vectors[index],
                            )
                        }
                    }
                    afterOrdinal = unit.ordinal
                }
                if (units.size < CHUNK_BATCH) break
            }

            // A document whose pictures are its content (a photograph the reading found no words in) has images to
            // show and nothing to search; that is a document with a warning, not an empty replacement.
            val holdsOnlyPictures = rows.isEmpty() && holdsOnlyPictures(document.id)
            if (rows.isEmpty() && !holdsOnlyPictures) {
                // Nothing to index means an extraction pass with no units, which the chunking stage
                // would already have refused as a refusal rather than a finished pass. This guard keeps
                // the record honest instead of silently publishing an empty replacement.
                throw EmbeddingException(EMBEDDING_FAILED, "the document produced no searchable chunks")
            }

            stage.run(STAGE_INDEX) { documents.updateStatus(document.id, DocumentStatus.INDEXING) }
            stage.run(STAGE_INDEX) {
                // Recheck under the permit before publication: the document may have been targeted for
                // deletion while it was being embedded, and publishing it would leave index entries nothing
                // else could account for.
                if (documents.isDeletionTarget(document.id)) throw DocumentBeingDeletedException(document.id)
                // Recheck under the permit before publication: the collection may have been tombstoned
                // while this document was being embedded, and publishing into a deleted collection would
                // leave index entries nothing else could account for.
                val live = collections.get(collection.id)
                    ?: throw CollectionNotActiveException(collection.id)
                if (live.lifecycle != CollectionLifecycle.ACTIVE) {
                    throw CollectionNotActiveException(collection.id)
                }
                // The revision and the rows that make it searchable commit together, so search never serves a
                // reading the document does not publish.
                val revisionId = revisions.transaction {
                    val revisionId = revisions.recordPublishedContent(document.id, PROVENANCE_IMPORT, reading)
                    // The index refuses a document with no passage; a picture-only document has nothing to search, and
                    // whatever an earlier reading made searchable is removed in the same transaction.
                    if (rows.isEmpty()) {
                        index().deleteDocument(document.id)
                    } else {
                        index().replaceDocument(rows.map { it.copy(revisionId = revisionId) })
                    }
                    revisionId
                }
                revisionId?.let {
                    if (corrector?.recordApplied(collection.id, it) == true) requestCorrections(collection.id)
                }
            }
            stage.run(STAGE_RECORD) {
                val failedUnits = content.extractionMarker(document.id)?.failedUnits ?: 0
                val awaiting = sink.awaitingDecision(document.id)
                val status = when {
                    // A page nobody has approved is not "done", however well the embedding worked: the
                    // document owes a person a decision, and no page that awaits one is complete text. It
                    // outranks a failed unit because the question a reader has to answer first is "did
                    // someone accept this reading", not "did every unit come back".
                    awaiting > 0 -> DocumentStatus.NEEDS_REVIEW
                    failedUnits > 0 || warned -> DocumentStatus.COMPLETE_WITH_WARNINGS
                    else -> DocumentStatus.COMPLETE
                }
                if (status == DocumentStatus.COMPLETE_WITH_WARNINGS && imageWarning != null) {
                    documents.updateStatus(document.id, status, imageWarning, ImageWarnings.messageFor(imageWarning))
                } else {
                    documents.updateStatus(document.id, status)
                }
            }
            return true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (notActive: CollectionNotActiveException) {
            throw notActive
        } catch (deleted: DocumentBeingDeletedException) {
            // Same as the extraction loop: a document being removed is the caller's cancellation to record,
            // never this attempt's embedding failure.
            throw deleted
        } catch (failure: Exception) {
            onFailure(embeddingCodeFor(failure), failure.message ?: "the document could not be embedded")
            return false
        }
    }

    /** Whether every unit of [documentId] is a picture or the empty reading kept beside one (R26). */
    private fun holdsOnlyPictures(documentId: DocumentId): Boolean {
        val units = ArrayList<Pair<Int, Boolean>>()
        var afterOrdinal = -1
        while (true) {
            val batch = content.listUnits(documentId, afterOrdinal = afterOrdinal, limit = CHUNK_BATCH)
            batch.forEach { units += it.ordinal to it.extractedText.isBlank() }
            if (batch.size < CHUNK_BATCH) break
            afterOrdinal = batch.last().ordinal
        }
        return ImageIdentity.isPictureOnly(units)
    }

    /**
     * Why embedding and publishing a reading failed, in the code a person can act on.
     *
     * A GPU that is not usable and a passage the model refuses name themselves; everything else is the
     * generic embedding failure, because the archive knows no more about it than that it did not work.
     */
    private fun embeddingCodeFor(failure: Exception): String = when (failure) {
        is GpuUnavailableException -> GpuRuntime.GPU_UNAVAILABLE_CODE
        is EmbeddingException -> failure.code
        else -> EMBEDDING_FAILED
    }

    /**
     * Splits every unit of a finished extraction into embeddable chunks, one bounded unit per stage.
     *
     * The pass reads the units back out of the store rather than chunking them as they are extracted, which
     * is what lets re-chunking happen without re-reading the document: another tokenizer or another passage
     * budget rebuilds the chunks from the text that is already there and touches neither the text nor the OCR
     * checkpoints. That is also why re-embedding a document never invalidates compatible OCR checkpoints.
     *
     * It runs unit by unit on purpose. A document can hold tens of thousands of units, and one list of them
     * would be both a memory cost and a permit held for a whole document — and the exclusive side of the
     * mutation gate has no timeout, so that hold would stop every other writer in the process.
     */
    private suspend fun chunkContent(document: Document, stage: JobStage) {
        val version = chunker.version
        val tokenizerId = chunker.counterId
        val maxSequenceTokens = Chunker.DEFAULT_MAX_SEQUENCE_TOKENS
        val overlapTokens = Chunker.DEFAULT_OVERLAP_TOKENS
        val artifactRoot = paths.artifactsDir(document.collectionId, document.id)
        if (!content.needsChunking(document.id, version, tokenizerId, maxSequenceTokens, overlapTokens)) return

        stage.run(STAGE_CHUNK) { documents.updateStatus(document.id, DocumentStatus.CHUNKING) }
        var afterOrdinal = -1
        var walked = 0
        while (true) {
            val batch = content.listUnits(document.id, afterOrdinal = afterOrdinal, limit = CHUNK_BATCH)
            if (batch.isEmpty()) break
            batch.forEach { unit ->
                val plan = chunker.chunk(unit, maxSequenceTokens, overlapTokens, content.structureOf(unit, artifactRoot))
                stage.run(STAGE_CHUNK) {
                    content.replaceUnitChunks(
                        unitId = unit.id,
                        drafts = plan.drafts,
                        chunkerVersion = version,
                        tokenizerId = tokenizerId,
                        maxSequenceTokens = maxSequenceTokens,
                        overlapTokens = overlapTokens,
                    )
                }
                if (plan.headerDropped) {
                    LOGGER.atWarn()
                        .addKeyValue(COMPONENT_FIELD, INGEST_COMPONENT)
                        .addKeyValue(DOCUMENT_FIELD, document.id.value)
                        .addKeyValue(ORDINAL_FIELD, unit.ordinal)
                        .log("a repeated header left no room for a body, so the unit was chunked without it")
                }
                afterOrdinal = unit.ordinal
                walked++
            }
            if (batch.size < CHUNK_BATCH) break
        }
        // Only now is the document chunked: a marker written per unit would let a pass that died halfway look
        // like a pass that finished.
        stage.run(STAGE_CHUNK) {
            content.finishChunking(
                documentId = document.id,
                chunkerVersion = version,
                tokenizerId = tokenizerId,
                maxSequenceTokens = maxSequenceTokens,
                overlapTokens = overlapTokens,
                unitCount = walked,
            )
        }
    }

    /**
     * One unit of extraction, under the same permit discipline as every other mutation: the stage asserts
     * that the attempt may still continue, and the permit is released when the unit's event has been
     * delivered and committed.
     */
    private class StageBoundary(private val stage: JobStage) : UnitBoundary {

        override suspend fun <T> unit(block: suspend () -> T): T = stage.run(STAGE_EXTRACT) { block() }
    }

    private fun codeFor(failure: Exception): String = when (failure) {
        is UnsupportedMediaTypeException -> failure.code
        else -> EXTRACTION_FAILED
    }

    internal companion object {

        /** The document was refused before embedding because it exceeds the configured ceiling. */
        internal const val INDEX_TOO_LARGE = "INDEX_TOO_LARGE"

        /** What the revision an import publishes records about where it came from. */
        internal const val PROVENANCE_IMPORT = "IMPORT"

        /** The document could not be embedded and published. */
        internal const val EMBEDDING_FAILED = "EMBEDDING_FAILED"

        /** The extractor stopped without delivering every unit. */
        internal const val EXTRACTION_FAILED = "EXTRACTION_FAILED"

        /** The images of a document could not be extracted; its text is complete, so it finishes with this warning. */
        internal const val IMAGE_EXTRACTION_FAILED = infoscry.image.ImageWarnings.INTERNAL_FAILURE_CODE

        /** A completed OCR pass produced no page text, so the existing revision was kept. */
        internal const val NO_EXTRACTABLE_CONTENT = "NO_EXTRACTABLE_CONTENT"

        private const val STAGE_EXTRACT = "extract"
        private const val STAGE_CHUNK = "chunk"
        private const val STAGE_EMBED = "embed"
        private const val STAGE_INDEX = "index"
        private const val STAGE_RECORD = "record"

        /** How many units one read of the chunking walk takes, so a large document stays interruptible. */
        private const val CHUNK_BATCH = 64

        /** How many chunks one embedding step holds at once, so a long document stays interruptible. */
        private const val EMBED_BATCH = 64

        private const val COMPONENT_FIELD = "component"
        private const val DOCUMENT_FIELD = "document_id"
        private const val ORDINAL_FIELD = "unit_ordinal"
        private const val INGEST_COMPONENT = "ingest"
    }
}

private val LOGGER = org.slf4j.LoggerFactory.getLogger("infoscry.ingest")
