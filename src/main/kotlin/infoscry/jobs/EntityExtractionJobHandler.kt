package infoscry.jobs

import infoscry.domain.CollectionId
import infoscry.domain.Job
import infoscry.entity.EntityExtractionJobPayload
import infoscry.entity.EntityExtractionService
import infoscry.entity.EntityExtractor
import infoscry.entity.EntityUnitSource
import infoscry.entity.ExtractionInput
import infoscry.entity.ExtractionOutcome
import infoscry.entity.ExtractionValidator
import infoscry.entity.PlannedUnit
import infoscry.llm.LlmProfile
import infoscry.storage.EntityStore
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit

/** A run could not read anything; [code] is the extraction code that stopped it. */
class EntityExtractionFailedException(val code: String, message: String) : IllegalStateException(message)

/**
 * Reads a collection's text units with an LLM and stores what they name.
 *
 * Each unit is committed on its own, so a stopped or killed run resumes where it ended: a unit whose text already
 * has a finished extraction is never sent again, and one whose stored answer lost its claims (a Restore brought the
 * text back) is committed again from that answer without a model call. At most the approved number of units is sent.
 */
class EntityExtractionJobHandler(
    private val service: () -> EntityExtractionService,
    private val store: EntityStore,
    private val source: EntityUnitSource,
    private val profiles: (String) -> LlmProfile?,
    private val language: (CollectionId) -> String,
    private val extractorFor: (LlmProfile) -> EntityExtractor = EntityExtractionService::extractorFor,
    private val afterRun: (CollectionId) -> Unit = {},
    private val concurrency: Int = DEFAULT_CONCURRENCY,
) : JobHandler {

    override suspend fun handle(job: Job, stage: JobStage) {
        val collectionId = requireNotNull(job.collectionId) { "an entity extraction job names its collection" }
        val payload = EntityExtractionJobPayload.decode(job.payload)
        val profile = profiles(payload.profileId)?.takeIf { it.enabled }
            ?: throw EntityExtractionFailedException(EntityExtractor.PROFILE_UNAVAILABLE, "The chosen LLM profile is not available.")
        val plan = service().plan(collectionId, payload.documentIds?.map { infoscry.domain.DocumentId(it) }, payload.again, payload.ontology)

        stage.run("entity-retire") { plan.retired.forEach { (collection, unit) -> store.retireUnit(collection, unit) } }
        plan.reuse.forEach { planned -> stage.run("entity-reuse") { reuse(planned) } }

        val attempted = store.attemptedUnits(job.id.value)
        val remaining = plan.toRead.filterNot { it.unit.id.value in attempted }
        val toRead = remaining.take((payload.maxUnits - attempted.size).coerceAtLeast(0))
        val leftForLater = remaining.size - toRead.size
        val total = attempted.size + toRead.size
        stage.reportProgress(completed = attempted.size, total = total)
        val successes = attempted.values.count { it }
        val done = AtomicInteger(successes)
        val failed = AtomicInteger(attempted.size - successes)
        val skipped = AtomicInteger(plan.skipped.values.sum())
        val progress = Mutex()
        val firstCodes = mutableListOf<String>()
        val permits = Semaphore(concurrency)
        extractorFor(profile).use { extractor ->
            coroutineScope {
                toRead.forEach { planned ->
                    launch {
                        permits.withPermit {
                            val outcome = extractor.extract(
                                ExtractionInput(planned.document.title, planned.unit.locator.describe(), language(collectionId), planned.unit.extractedText),
                                payload.ontology,
                            )
                            stage.run("entity-unit") {
                                if (!source.exists(planned.document.id)) {
                                    skipped.incrementAndGet()
                                    return@run
                                }
                                when (outcome) {
                                    is ExtractionOutcome.Done -> {
                                        store.commitUnit(planned.key, profile.id, profile.model, outcome.answerJson, outcome.answer, payload.ontology, job.id.value)
                                        done.incrementAndGet()
                                    }
                                    is ExtractionOutcome.Failed -> {
                                        store.recordFailure(planned.key, profile.id, profile.model, outcome.code, job.id.value)
                                        failed.incrementAndGet()
                                        synchronized(firstCodes) { firstCodes += outcome.code }
                                    }
                                }
                            }
                            progress.withLock {
                                stage.reportProgress(completed = done.get() + failed.get() + (skipped.get() - plan.skipped.values.sum()), total = total)
                            }
                        }
                    }
                }
            }
        }
        if (done.get() == 0 && toRead.isNotEmpty() && firstCodes.all { it == EntityExtractor.PROFILE_UNAVAILABLE } && firstCodes.isNotEmpty()) {
            throw EntityExtractionFailedException(EntityExtractor.PROFILE_UNAVAILABLE, "The LLM profile could not be reached; nothing was read.")
        }
        afterRun(collectionId)
        stage.reportCurrentItem(summary(done.get(), failed.get(), skipped.get() + leftForLater))
    }

    /** Commits a stored answer again for a unit whose claims came from another text. */
    private fun reuse(planned: PlannedUnit) {
        val stored = store.extraction(planned.key) ?: return
        val json = stored.answerJson ?: return
        if (!source.exists(planned.document.id)) return
        val answer = ExtractionValidator.validate(ExtractionValidator.parse(json), planned.unit.extractedText, stored.ontology)
        store.commitUnit(planned.key, stored.profileId ?: "", "", json, answer, stored.ontology)
    }

    private fun summary(done: Int, failed: Int, skipped: Int): String =
        "${units(done)} read, ${units(failed)} failed, ${units(skipped)} skipped"

    private fun units(n: Int) = if (n == 1) "1 unit" else "$n units"

    companion object {
        const val DEFAULT_CONCURRENCY = 4
    }
}
