package infoscry.jobs

import infoscry.server.recordRescanFollowup
import infoscry.correction.CorrectionRuleInput
import infoscry.AppContext
import infoscry.chunk.Chunker
import infoscry.chunk.WhitespaceTokenCounter
import infoscry.document.RescanRefusalException
import infoscry.document.RescanService
import infoscry.domain.CollectionId
import infoscry.domain.ContentUnitId
import infoscry.domain.DocumentId
import infoscry.domain.DocumentStatus
import infoscry.domain.ExtractionMethod
import infoscry.domain.JobId
import infoscry.domain.JobState
import infoscry.domain.JobType
import infoscry.domain.SourceLocation
import infoscry.embedding.DocumentEmbedder
import infoscry.embedding.TestDocumentEmbedder
import infoscry.extract.ContentUnitDraft
import infoscry.extract.DocumentExtractor
import infoscry.extract.ExtractionEvent
import infoscry.extract.ExtractionInput
import infoscry.extract.ExtractionSettings
import infoscry.extract.OCR_FAILED_CODE
import infoscry.llm.LlmProvider
import infoscry.ocr.BlockDraft
import infoscry.ocr.BlockKind
import infoscry.ocr.CollectionOcrSettings
import infoscry.ocr.ExternalDispatchPermitRequest
import infoscry.ocr.ImageLlmException
import infoscry.ocr.OcrDispatchAuthority
import infoscry.ocr.OcrDispatchStage
import infoscry.ocr.OcrEndpointScope
import infoscry.ocr.OcrEngine
import infoscry.ocr.OcrExternalOwner
import infoscry.ocr.OcrOperation
import infoscry.ocr.OcrOperationStage
import infoscry.ocr.OcrPageResult
import infoscry.ocr.OcrProfileRevision
import infoscry.ocr.OcrSettingsSnapshot
import infoscry.ocr.PageStructureDraft
import infoscry.ocr.StructureDerivation
import infoscry.ocr.ReadingMethod
import infoscry.ocr.PageDispatchIdentity
import infoscry.ocr.PageImage
import infoscry.ocr.PageOcrEngine
import infoscry.ocr.RescanPreview
import infoscry.ocr.RescanSelection
import infoscry.storage.PageApproval
import infoscry.storage.RevisionState
import infoscry.storage.StaleRescanPreviewException
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.apache.pdfbox.pdmodel.font.PDType1Font
import org.apache.pdfbox.pdmodel.font.Standard14Fonts
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * What one rescan attempt does to a document that is already published.
 *
 * The tests drive the real stores, the real candidate revision, the real publication protocol and the real
 * crash-resume rules on a temporary archive; what is stood in for is the page-reading engine. Everything
 * these tests assert is
 * therefore about the archive's own promises: what is committed per page, what may be published, what a
 * failed or cancelled attempt leaves behind, and exactly which pages were sent where.
 */
class RescanJobHandlerTest {

    @Test
    fun `a rescan publishes a differing reading when the whole replacement is ready`() {
        withHarness { harness ->
            val picture = harness.importPicture(text = "first reading")
            val engine = FakePageEngine(readings = listOf("second reading"))

            // The completed candidate replaces the text only after every phase is ready.
            val result = harness.rescan(picture, engine = engine)

            // Nothing is pending; the whole replacement is published in one step.
            assertEquals(OcrOperationStage.COMPLETE, result.operation.stage)
            assertNull(result.operation.errorCode, "the approved replacement was refused: ${result.operation.errorCode}")
            assertEquals(0, result.operation.pendingReviewCount)
            assertEquals(listOf(PageApproval.APPROVED), result.candidateApprovals)
            assertEquals("second reading", result.publishedText)
            assertNotEqualsId(picture.baselineRevisionId, assertNotNull(result.activeRevisionId))
        }
    }

    @Test
    fun `a rescan with entity extraction starts one extraction job for its document`() {
        withHarness { harness ->
            val picture = harness.importPicture(text = "first reading")
            var operationId = ""
            val result = harness.rescan(picture, engine = FakePageEngine(readings = listOf("Anna Berg"))) { context, operation ->
                operationId = operation
                context.llm.create(entityProfile())
                context.entityStore.recordFollowup(operation, CollectionId("default"), "entity-profile", approvedUnits = 3)
            }
            assertEquals(OcrOperationStage.COMPLETE, result.operation.stage)
            harness.inContext { context ->
                val extraction = context.jobs.list(50).filter { it.type == JobType.ENTITY_EXTRACTION }
                assertEquals(1, extraction.size)
                val payload = infoscry.entity.EntityExtractionJobPayload.decode(extraction.single().payload)
                assertEquals(listOf(picture.documentId.value), payload.documentIds)
                assertEquals(3, payload.maxUnits)
                // A repeated attempt finishing again starts nothing twice.
                runBlocking { context.entityExtractionService.startFollowup(operationId, CollectionId("default"), listOf(picture.documentId)) }
                assertEquals(1, context.jobs.list(50).count { it.type == JobType.ENTITY_EXTRACTION })
            }
        }
    }

    @Test
    fun `a follow-up recorded after its rescan already finished still starts the extraction once`() {
        withHarness { harness ->
            val picture = harness.importPicture(text = "first reading")
            var operationId = ""
            val result = harness.rescan(picture, engine = FakePageEngine(readings = listOf("Anna Berg"))) { context, operation ->
                operationId = operation
                context.llm.create(entityProfile())
            }
            assertEquals(OcrOperationStage.COMPLETE, result.operation.stage)
            harness.inContext { context ->
                val choice = infoscry.server.EntityChoice("entity-profile", approvedUnits = 3)
                runBlocking { context.recordRescanFollowup(operationId, CollectionId("default"), picture.documentId, choice) }
                val extraction = context.jobs.list(50).filter { it.type == JobType.ENTITY_EXTRACTION }
                assertEquals(1, extraction.size, "the rescan finished before its choice was saved")
                assertEquals(listOf(picture.documentId.value), infoscry.entity.EntityExtractionJobPayload.decode(extraction.single().payload).documentIds)
                runBlocking { context.recordRescanFollowup(operationId, CollectionId("default"), picture.documentId, choice) }
                assertEquals(1, context.jobs.list(50).count { it.type == JobType.ENTITY_EXTRACTION })
            }
        }
    }

    @Test
    fun `a rescan without entity extraction starts none`() {
        withHarness { harness ->
            val picture = harness.importPicture(text = "first reading")
            harness.rescan(picture, engine = FakePageEngine(readings = listOf("Anna Berg"))) { context, _ -> context.llm.create(entityProfile()) }
            harness.inContext { context ->
                assertEquals(0, context.jobs.list(50).count { it.type == JobType.ENTITY_EXTRACTION })
            }
        }
    }

    private fun entityProfile() = infoscry.llm.LlmProfile(
        id = "entity-profile", name = "entities", provider = infoscry.llm.LlmProvider.OPENAI_COMPATIBLE, model = "fake", contextWindow = 32_000,
        maxOutputTokens = 4_000, inputPricePerMillion = 1.0, outputPricePerMillion = 2.0, cacheReadPricePerMillion = 0.0,
        enabled = true, endpoint = "http://127.0.0.1:1", apiKeyEnvironmentVariable = null,
    )

    @Test
    fun `a rescan keeps the collection's corrections`() {
        withHarness { harness ->
            val picture = harness.importPicture(text = "first reading")
            AppContext.open(harness.archiveDir).use { context ->
                context.corrections.put(CollectionId("default"), "r1", CorrectionRuleInput("spinners", "Spinnars", false))
            }

            val result = harness.rescan(picture, engine = FakePageEngine(readings = listOf("brev från spinners")))

            assertEquals(OcrOperationStage.COMPLETE, result.operation.stage)
            assertEquals("brev från Spinnars", result.publishedText)
            AppContext.open(harness.archiveDir).use { context ->
                val page = context.revisions.pages(assertNotNull(result.activeRevisionId)).single()
                assertEquals("brev från spinners", page.reading?.extractedText)
            }
        }
    }

    @Test
    fun `cancellation after publication finalizes the authoritative reading as complete`() {
        withHarness { harness ->
            val picture = harness.importPicture(text = "first reading")

            val result = harness.rescan(
                picture,
                engine = FakePageEngine(readings = listOf("second reading")),
                afterPublication = { context, jobId -> context.jobs.cancel(jobId) },
            )

            assertEquals(OcrOperationStage.COMPLETE, result.operation.stage)
            assertEquals("second reading", result.publishedText)
            assertEquals(infoscry.domain.DocumentStatus.COMPLETE, result.documentStatus)
        }
    }

    @Test
    fun `an explicit rescan of a format without page images is refused with the clear reason`() {
        withHarness { harness ->
            val documentId = harness.importTextDocument()

            val refusal = harness.previewRefusal(documentId)

            val exception = assertIs<RescanRefusalException>(
                refusal,
                "a rescan of a format without page images was not refused with the project's own refusal: $refusal",
            )
            assertEquals(RescanRefusalException.PAGE_IMAGES_UNSUPPORTED, exception.code)
            assertContains(
                exception.message.orEmpty(),
                "text/plain has no page images to read, so it cannot be read again from them",
                message = "the refusal must keep the clear reason a person acts on",
            )
            // The refusal is about the format, not about this document's reading: the ordinary extraction the
            // import published is untouched by the rescan that could not be asked for.
            AppContext.open(harness.archiveDir).use { context ->
                val document = assertNotNull(context.documents.get(documentId))
                assertEquals("text/plain", document.mediaType)
                assertEquals(DocumentStatus.COMPLETE, document.status)
            }
        }
    }

    @Test
    fun `a language change between preview and admission is refused`() {
        withHarness { harness ->
            val picture = harness.importPicture(text = "first reading")
            val previewId = harness.previewFor(picture)
            harness.updateSelection { settings -> settings.copy(language = "swe") }

            val refusal = harness.admitRefusal(picture, previewId, requestId = "stale-language")

            assertTrue(
                refusal is StaleRescanPreviewException,
                "a language change was admitted against the preview it invalidated: $refusal",
            )
            // The same preview, admitted against the settings it was taken with, is still admitted.
            val freshPreviewId = harness.previewFor(picture)
            assertNull(harness.admitRefusal(picture, freshPreviewId, requestId = "unchanged"))
        }
    }

    @Test
    fun `a collection default change does not invalidate an explicitly selected rescan method`() {
        withHarness { harness ->
            val picture = harness.importPicture(text = "first reading")
            val previewId = harness.previewFor(picture, ReadingMethod.Surya)
            harness.updateSelection { settings -> settings.copy(defaultMethod = ReadingMethod.Tesseract) }

            val refusal = harness.admitRefusal(picture, previewId, requestId = "explicit-surya")

            assertNull(refusal, "the collection's prefill default replaced the method the person selected")
        }
    }

    @Test
    fun `a new admission replaces the previous attempt for the same document`() {
        withHarness { harness ->
            val picture = harness.importPicture(text = "first reading")
            AppContext.open(harness.archiveDir).use { context ->
                val first = harness.admitOnly(context, picture)
                val second = harness.admitOnly(context, picture)

                assertTrue(first.operationId != second.operationId, "a new request reused the old operation id")
                assertEquals(OcrOperationStage.CANCELLED, context.ocrOperations.operation(first.operationId)?.stage)
                assertEquals(second.operationId, context.ocrOperations.activeOperation(picture.documentId)?.operationId)
            }
        }
    }

    @Test
    fun `admitting a rescan marks its document queued`() {
        withHarness { harness ->
            val picture = harness.importPicture(text = "first reading")
            AppContext.open(harness.archiveDir).use { context ->
                harness.admitOnly(context, picture)
                assertEquals(DocumentStatus.QUEUED, context.documents.get(picture.documentId)?.status)
            }
        }
    }

    @Test
    fun `a rescan reads only the page whose text cannot be trusted and keeps the clean page's published text`() {
        withHarness { harness ->
            val cleanText = "The committee approved the annual budget after a long discussion of the transport plan."
            val picture = harness.importCleanAndScannedPdf(
                cleanText = cleanText,
                scannedText = "the published reading of the scanned page",
            )

            // Only the page without a text layer is read, so the preview counts one page of the two.
            val preview = harness.previewOf(picture.documentId)
            assertEquals(1, preview.pageTotal, "the preview counted a page a rescan does not read")
            assertEquals(2, preview.documentPages)

            val engine = FakePageEngine(readings = listOf("the new reading of the scanned page"))
            val result = harness.rescan(picture, engine = engine)

            assertEquals(1, engine.calls, "the clean page reached the engine")
            assertEquals(listOf(1), engine.pages.map { page -> page.ordinal })
            assertEquals(OcrOperationStage.COMPLETE, result.operation.stage)
            assertNull(result.operation.errorCode)
            assertEquals(0, result.operation.pagesFailed, "a skipped page was counted as failed")
            assertEquals(1, result.operation.pageTotal, "only the scanned page belongs in the operation total")
            assertEquals(1, result.operation.pagesCommitted, "the preserved clean page was counted as read")
            assertEquals(1, result.jobCompleted, "job progress counted the preserved clean page")
            assertEquals(1, result.jobTotal, "job total included the preserved clean page")

            AppContext.open(harness.archiveDir).use { context ->
                val baseline = context.revisions.pages(picture.baselineRevisionId)
                val candidate = assertNotNull(result.operation.candidateRevisionId)
                val staged = context.revisions.pages(candidate)
                assertEquals(listOf(0, 1), staged.map { page -> page.ordinal }, "the candidate lost a page")
                assertEquals(cleanText, staged[0].extractedText, "the clean page did not keep its published text")
                assertEquals(baseline[0].unitId, staged[0].unitId, "the clean page changed its identity")
                assertEquals("the new reading of the scanned page", staged[1].extractedText)
            }
        }
    }

    @Test
    fun `a no-OCR rescan preview reads no page`() {
        withHarness { harness ->
            val picture = harness.importCleanAndScannedPdf(
                cleanText = "The committee approved the annual budget after a long discussion of the transport plan.",
                scannedText = "läst sida 2",
            )

            val preview = harness.previewOf(picture.documentId, method = ReadingMethod.None)

            assertEquals(0, preview.pageTotal)
            assertEquals(2, preview.documentPages)
            assertEquals(0, preview.externalAllowance)
            assertTrue(preview.destinations.isEmpty(), "No OCR named a destination: ${preview.destinations}")
        }
    }

    @Test
    fun `a no-OCR rescan replaces pages with the managed copy's text layer and keeps an unusable page's text`() {
        withHarness { harness ->
            val layer = "The committee approved the annual budget after a long discussion of the transport plan."
            val picture = harness.importCleanAndScannedPdf(
                cleanText = layer,
                scannedText = "läst sida 2",
                publishedCleanText = "OCR text of the first page",
            )
            val engine = FakePageEngine(readings = listOf("must not be read"))

            val result = harness.rescan(picture, engine = engine, method = ReadingMethod.None)

            assertEquals(0, engine.calls, "No OCR read a page")
            assertEquals(OcrOperationStage.COMPLETE, result.operation.stage, "${result.operation.errorMessage}")
            assertEquals(infoscry.domain.DocumentStatus.COMPLETE_WITH_WARNINGS, result.documentStatus)
            assertNotEquals(picture.baselineRevisionId, result.activeRevisionId, "nothing was published")
            val pages = harness.publishedPagesOf(picture)
            assertEquals(listOf(0, 1), pages.map { it.ordinal })
            assertContains(pages[0].extractedText, "annual budget")
            assertEquals(ExtractionMethod.DIRECT_TEXT, pages[0].extractionMethod)
            assertEquals("läst sida 2", pages[1].extractedText, "the page without a text layer lost its published text")
        }
    }

    @Test
    fun `a no-OCR rescan of selected pages leaves the other pages' published text`() {
        withHarness { harness ->
            val picture = harness.importCleanAndScannedPdf(
                cleanText = "The committee approved the annual budget after a long discussion of the transport plan.",
                scannedText = "läst sida 2",
                publishedCleanText = "OCR text of the first page",
            )

            val result = harness.rescan(
                picture, engine = FakePageEngine(), method = ReadingMethod.None,
                selection = RescanSelection.explicit(listOf(1)),
            )

            assertEquals(OcrOperationStage.COMPLETE, result.operation.stage, "${result.operation.errorMessage}")
            val pages = harness.publishedPagesOf(picture)
            assertEquals("OCR text of the first page", pages[0].extractedText, "an unselected page was replaced")
            assertEquals("läst sida 2", pages[1].extractedText)
        }
    }

    @Test
    fun `a no-OCR rescan run twice converges`() {
        withHarness { harness ->
            val picture = harness.importCleanAndScannedPdf(
                cleanText = "The committee approved the annual budget after a long discussion of the transport plan.",
                scannedText = "läst sida 2",
                publishedCleanText = "OCR text of the first page",
            )

            harness.rescan(picture, engine = FakePageEngine(), method = ReadingMethod.None)
            val first = harness.publishedPagesOf(picture).map { it.extractedText }
            val second = harness.rescan(picture, engine = FakePageEngine(), method = ReadingMethod.None)

            assertEquals(OcrOperationStage.COMPLETE, second.operation.stage, "${second.operation.errorMessage}")
            assertEquals(first, harness.publishedPagesOf(picture).map { it.extractedText })
        }
    }

    @Test
    fun `an interrupted no-OCR rescan keeps the published text and starts again cleanly`() {
        withHarness { harness ->
            val picture = harness.importCleanAndScannedPdf(
                cleanText = "The committee approved the annual budget after a long discussion of the transport plan.",
                scannedText = "läst sida 2",
                publishedCleanText = "OCR text of the first page",
            )
            val operationId = harness.admit(picture, ReadingMethod.None)

            val interrupted = harness.runAdmitted(
                operationId, picture, FakePageEngine(),
                beforeCandidatePublication = { _, _ -> throw kotlinx.coroutines.CancellationException("interrupted") },
            )

            assertEquals(OcrOperationStage.FAILED, interrupted.operation.stage)
            assertEquals(picture.baselineRevisionId, interrupted.activeRevisionId, "an interrupted rescan published")

            val again = harness.rescan(picture, engine = FakePageEngine(), method = ReadingMethod.None)

            assertEquals(OcrOperationStage.COMPLETE, again.operation.stage, "${again.operation.errorMessage}")
            val pages = harness.publishedPagesOf(picture)
            assertEquals(listOf(0, 1), pages.map { it.ordinal }, "a page was staged twice or lost")
            assertContains(pages[0].extractedText, "annual budget")
            assertEquals("läst sida 2", pages[1].extractedText)
        }
    }

    @Test
    fun `a no-OCR rescan renders nothing`() {
        withHarness { harness ->
            val picture = harness.importCleanAndScannedPdf(
                cleanText = "The committee approved the annual budget after a long discussion of the transport plan.",
                scannedText = "läst sida 2",
            )

            harness.rescan(picture, engine = FakePageEngine(), method = ReadingMethod.None)

            val images = java.nio.file.Files.walk(harness.archiveDir.resolve("library")).use { paths ->
                paths.filter { it.fileName.toString().endsWith(".png") }.count()
            }
            assertEquals(0L, images, "No OCR rendered a page")
        }
    }

    @Test
    fun `a no-OCR rescan of a picture keeps its published text`() {
        withHarness { harness ->
            val picture = harness.importPicture("läst bild")
            val engine = FakePageEngine(readings = listOf("must not be read"))

            val result = harness.rescan(picture, engine = engine, method = ReadingMethod.None)

            assertEquals(0, engine.calls, "No OCR read the picture")
            assertEquals(OcrOperationStage.COMPLETE, result.operation.stage, "${result.operation.errorMessage}")
            assertEquals("läst bild", result.publishedText)
        }
    }

    @Test
    fun `a three-page rescan renders only selected pages and preserves baseline provenance`() {
        withHarness { harness ->
            val picture = harness.importTwoCleanAndScannedPdf(
                cleanTexts = listOf(
                    "This first page has enough useful text to remain selected for preservation.",
                    "This second page also has enough useful text to remain selected for preservation.",
                ),
                scannedText = "the published reading of the scanned page",
            )
            val engine = FakePageEngine(readings = listOf("the replacement reading"))

            val result = harness.rescan(picture, engine = engine)

            assertEquals(1, engine.calls)
            AppContext.open(harness.archiveDir).use { context ->
                val baseline = context.revisions.pages(picture.baselineRevisionId)
                val candidate = context.revisions.pages(assertNotNull(result.operation.candidateRevisionId))
                assertEquals(listOf(0, 1, 2), candidate.map { page -> page.ordinal })
                assertEquals(baseline.map { page -> page.unitId }, candidate.map { page -> page.unitId })
                assertEquals(
                    baseline.take(2).map { page -> page.sourceImage },
                    candidate.take(2).map { page -> page.sourceImage },
                    "preserved pages must keep their actual source provenance",
                )
                assertEquals(
                    baseline.take(2).map { page -> page.extractionMethod },
                    candidate.take(2).map { page -> page.extractionMethod },
                    "preserved pages must keep their actual extraction provenance",
                )
                assertNotNull(candidate[2].sourceImage, "the selected page must retain the image it was read from")
                val renderedPages = Files.walk(
                    context.paths.artifactsDir(CollectionId("default"), picture.documentId).resolve("rescan")
                        .resolve(assertNotNull(result.operation.candidateRevisionId)).resolve("pages"),
                ).use { paths -> paths.filter(Files::isRegularFile).count() }
                assertEquals(1L, renderedPages, "preserved pages were rendered into the attempt")
            }
        }
    }

    @Test
    fun `an explicit set overrides automatic text heuristics and dispatches only canonical pages`() {
        withHarness { harness ->
            val cleanTexts = listOf(
                "This first page has enough useful text to remain selected for preservation.",
                "This second page also has enough useful text to remain selected for preservation.",
            )
            val picture = harness.importTwoCleanAndScannedPdf(cleanTexts, "the published scanned page")
            val selection = RescanSelection.explicit(listOf(2, 0, 2))
            val preview = harness.previewOf(picture.documentId, selection)
            assertEquals(listOf(0, 2), preview.selection.ordinals)
            assertEquals(2, preview.pageTotal)
            assertEquals(3, preview.documentPages)

            val engine = FakePageEngine(readings = listOf("forced clean page", "selected scanned page"))
            val result = harness.rescan(picture, engine, selection = selection)

            assertEquals(listOf(0, 2), engine.pages.map { page -> page.ordinal })
            assertEquals(2, result.operation.pageTotal)
            assertEquals(selection.canonicalized(3), result.operation.selection)
            AppContext.open(harness.archiveDir).use { context ->
                val baseline = context.revisions.pages(picture.baselineRevisionId)
                val candidate = context.revisions.pages(assertNotNull(result.operation.candidateRevisionId))
                assertEquals("forced clean page", candidate[0].extractedText)
                assertEquals(baseline[1].extractedText, candidate[1].extractedText)
                assertEquals(baseline[1].unitId, candidate[1].unitId)
                assertEquals(baseline[1].producerRevisionId, candidate[1].producerRevisionId)
                assertEquals(baseline[1].sourceImage, candidate[1].sourceImage)
                assertEquals("selected scanned page", candidate[2].extractedText)
            }
        }
    }

    @Test
    fun `explicit selection reads one clean text page when automatic selection reads none`() {
        withHarness { harness ->
            val texts = listOf(
                "The first page contains enough ordinary text for automatic reading to preserve it.",
                "The second page contains enough ordinary text for automatic reading to preserve it.",
                "The third page contains enough ordinary text for automatic reading to preserve it.",
            )
            val picture = harness.importCleanTextPdf(texts)
            val automatic = harness.previewOf(picture.documentId)
            val explicit = RescanSelection.explicit(listOf(1))
            val selected = harness.previewOf(picture.documentId, explicit)
            assertEquals(0, automatic.pageTotal)
            assertEquals(1, selected.pageTotal)
            assertEquals(3, selected.documentPages)

            val engine = FakePageEngine(readings = listOf("explicit replacement"))
            val result = harness.rescan(picture, engine, selection = explicit)
            assertEquals(listOf(1), engine.pages.map { page -> page.ordinal })
            assertEquals(1, result.operation.pageTotal)
            AppContext.open(harness.archiveDir).use { context ->
                val baseline = context.revisions.pages(picture.baselineRevisionId)
                val candidate = context.revisions.pages(assertNotNull(result.operation.candidateRevisionId))
                assertEquals("explicit replacement", candidate[1].extractedText)
                listOf(0, 2).forEach { ordinal ->
                    assertEquals(baseline[ordinal].extractedText, candidate[ordinal].extractedText)
                    assertEquals(baseline[ordinal].unitId, candidate[ordinal].unitId)
                    assertEquals(baseline[ordinal].producerRevisionId, candidate[ordinal].producerRevisionId)
                    assertEquals(baseline[ordinal].sourceImage, candidate[ordinal].sourceImage)
                }
            }
        }
    }

    @Test
    fun `different selection sets and automatic mode keep checkpoints operation scoped`() {
        withHarness { harness ->
            val picture = harness.importTwoCleanAndScannedPdf(
                cleanTexts = listOf(
                    "This first page has enough useful text to preserve on automatic rescans.",
                    "This second page has enough useful text to preserve on automatic rescans.",
                ),
                scannedText = "the existing scanned page",
            )
            val firstEngine = FakePageEngine(readings = listOf("first explicit reading"))
            val first = harness.rescan(picture, firstEngine, selection = RescanSelection.explicit(listOf(0)))

            val automaticEngine = FakePageEngine(readings = listOf("automatic scanned-page reading"))
            val automaticPreview = harness.previewOf(picture.documentId)
            assertEquals(1, automaticPreview.pageTotal)
            val automatic = harness.rescan(picture, automaticEngine)

            val lastEngine = FakePageEngine(readings = listOf("new explicit page-one reading"))
            val last = harness.rescan(picture, lastEngine, selection = RescanSelection.explicit(listOf(1)))

            assertEquals(listOf(0), firstEngine.pages.map { page -> page.ordinal })
            assertEquals(listOf(2), automaticEngine.pages.map { page -> page.ordinal })
            assertEquals(listOf(1), lastEngine.pages.map { page -> page.ordinal })
            assertNotEquals(first.operation.candidateRevisionId, automatic.operation.candidateRevisionId)
            assertNotEquals(automatic.operation.candidateRevisionId, last.operation.candidateRevisionId)
            AppContext.open(harness.archiveDir).use { context ->
                val active = context.revisions.pages(assertNotNull(context.revisions.activeRevisionId(picture.documentId)))
                assertEquals("new explicit page-one reading", active[1].extractedText)
            }
        }
    }

    @Test
    fun `a second attempt reuses the page it already read instead of paying for it again`() {
        withHarness { harness ->
            val picture = harness.importPicture(text = "first reading")
            val engine = FakePageEngine(readings = listOf("second reading"))

            val first = harness.rescan(picture, engine = engine)
            assertEquals(1, engine.calls)

            // A resumed attempt continues the same operation from its durable page checkpoint.
            val second = harness.resumeRescan(first.operation.operationId, engine, picture)

            assertEquals(1, engine.calls, "a committed page was read a second time")
            assertEquals(
                first.operation.candidateRevisionId,
                second.operation.candidateRevisionId,
                "a resume stages into the candidate the operation already records",
            )
        }
    }

    @Test
    fun preservedLegacyPageKeepsNoStructure() {
        withHarness { harness ->
            val cleanText = "The committee approved the annual budget after a long discussion of the transport plan."
            val picture = harness.importCleanAndScannedPdf(
                cleanText = cleanText,
                scannedText = "the published reading of the scanned page",
            )
            val result = harness.rescan(
                picture,
                engine = FakePageEngine(readings = listOf("the new reading of the scanned page"), structured = true),
            )
            assertEquals(OcrOperationStage.COMPLETE, result.operation.stage)

            AppContext.open(harness.archiveDir).use { context ->
                val root = context.paths.artifactsDir(CollectionId("default"), picture.documentId)
                val published = context.revisions.pages(assertNotNull(context.revisions.activeRevisionId(picture.documentId)))
                assertNull(published[0].structureReference, "a preserved legacy page invented a structure")
                assertNotNull(published[1].structureReference, "the page the engine read lost its structure")
                val units = context.content.listUnits(picture.documentId, afterOrdinal = -1, limit = 10)
                assertNull(context.content.structureOf(units[0], root))
                assertNotNull(context.content.structureOf(units[1], root))

                // Restoring the legacy revision returns the pages exactly as they were: no structure appears.
                val restore = context.revisions.stageRestore(
                    CollectionId("default"), picture.documentId, "restore-legacy", "c".repeat(64),
                    assertNotNull(context.revisions.activeRevisionId(picture.documentId)), picture.baselineRevisionId,
                )
                val restored = context.revisions.pages(restore.newRevisionId)
                assertEquals(listOf(null, null), restored.map { page -> page.structureReference })
                fun shapeOf(revisionId: String) = context.revisions.chunks(revisionId)
                    .map { chunk -> Triple(chunk.unitOrdinal, chunk.ordinal, chunk.text) }
                assertEquals(shapeOf(picture.baselineRevisionId), shapeOf(restore.newRevisionId))
            }
        }
    }

    @Test
    fun `a rescan with identical text adopts the new reading's structure and a reading without one keeps the baseline`() {
        withHarness { harness ->
            val picture = harness.importPicture(text = "first reading")
            val structured = harness.rescan(
                picture,
                engine = FakePageEngine(readings = listOf("first reading"), structured = true),
            )
            assertEquals(OcrOperationStage.COMPLETE, structured.operation.stage, "${structured.operation.errorCode}")
            val adopted = assertNotNull(structured.candidatePage)
            assertEquals("first reading", adopted.extractedText)
            assertNotNull(adopted.structureReference, "a legacy page did not gain a structure on a same-text rescan")

            // A later reading of the same text without a structure keeps the reference the page already has.
            val plain = harness.rescan(picture, engine = FakePageEngine(readings = listOf("first reading")))
            assertEquals(OcrOperationStage.COMPLETE, plain.operation.stage, "${plain.operation.errorCode}")
            assertEquals(adopted.structureReference, plain.candidatePage?.structureReference)
        }
    }

    @Test
    fun interruptAfterStructureWriteResumes() {
        withHarness { harness ->
            val picture = harness.importPicture(text = "first reading")
            val firstEngine = FakePageEngine(readings = listOf("second reading"), structured = true)
            val resumedEngine = FakePageEngine(readings = listOf("second reading"), structured = true)

            val (interrupted, resumed) = harness.rescanThenResume(
                picture,
                firstEngine = firstEngine,
                resumedEngine = resumedEngine,
                // The artifact is on disk and the page's row is not: the crash window the spec names.
                afterPageStaged = { _, _ -> throw kotlinx.coroutines.CancellationException("simulate a crash") },
            )

            assertTrue(interrupted.failure is kotlinx.coroutines.CancellationException, "stage=${interrupted.operation.stage} ${interrupted.operation.errorCode} ${interrupted.operation.errorMessage} failure=${interrupted.failure}")
            AppContext.open(harness.archiveDir).use { context ->
                val directory = context.paths.artifactsDir(CollectionId("default"), picture.documentId)
                    .resolve("structure")
                val written = Files.list(directory).use { files -> files.map { it.fileName.toString() }.toList() }
                assertEquals(1, written.size, "the interrupted attempt wrote no structure artifact")
                assertEquals(1, firstEngine.calls)
                assertEquals(1, resumedEngine.calls, "the page that never committed was not read again")

                assertEquals(OcrOperationStage.COMPLETE, resumed.operation.stage, "${resumed.operation.errorCode}")
                assertEquals(
                    written,
                    Files.list(directory).use { files -> files.map { it.fileName.toString() }.toList() },
                    "the rerun's structure directory differs from the one the interrupted attempt left",
                )
                val unit = context.content.listUnits(picture.documentId, afterOrdinal = -1, limit = 10).single()
                assertEquals("second reading", unit.extractedText)
                assertEquals(written.single(), unit.structureRelativePath?.substringAfter("structure/"))
                assertNotNull(context.content.structureOf(unit, context.paths.artifactsDir(CollectionId("default"), picture.documentId)))
            }
        }
    }

    @Test
    fun `a resumed attempt counts the selected page staged before interruption only once`() {
        withHarness { harness ->
            val picture = harness.importCleanAndScannedPdf(
                cleanText = "This clean page has a useful text layer from the original document.",
                scannedText = "the original scan reading",
            )
            val firstEngine = FakePageEngine(readings = listOf("the replacement scan reading"))
            val resumedEngine = FakePageEngine(readings = listOf("must not be used"))

            val (interrupted, resumed) = harness.rescanThenResume(
                picture,
                firstEngine = firstEngine,
                resumedEngine = resumedEngine,
                afterPageCommit = { _, _ -> throw kotlinx.coroutines.CancellationException("simulate interruption") },
                onResumedInitialProgress = { context, jobId ->
                    harness.resumedInitialProgress += assertNotNull(context.jobs.get(jobId)).completed
                },
            )

            assertEquals(1, firstEngine.calls, "the selected scan page was not read before interruption")
            assertTrue(interrupted.failure is kotlinx.coroutines.CancellationException, "stage=${interrupted.operation.stage} ${interrupted.operation.errorCode} ${interrupted.operation.errorMessage} failure=${interrupted.failure}")
            assertEquals(1, interrupted.operation.pageTotal)
            assertEquals(1, interrupted.operation.pagesCommitted)
            assertEquals(0, interrupted.operation.pagesFailed)

            assertEquals(0, resumedEngine.calls, "resume reread a page already staged under this operation")
            assertEquals(
                OcrOperationStage.COMPLETE,
                resumed.operation.stage,
                "resume failed with ${resumed.operation.errorCode}: ${resumed.operation.errorMessage}; " +
                    "thrown=${resumed.failure}",
            )
            assertEquals(1, resumed.operation.pageTotal)
            assertEquals(1, resumed.operation.pagesCommitted)
            assertEquals(0, resumed.operation.pagesFailed)
            assertEquals(1, resumed.jobCompleted)
            assertEquals(1, resumed.jobTotal)
            assertEquals(
                listOf(1),
                harness.resumedInitialProgress,
                "the first progress report on resume must include the already staged selected page",
            )
        }
    }

    @Test
    fun `a failed read with unchanged raster is retried instead of reusing preserved baseline text`() {
        withHarness { harness ->
            val picture = harness.importPicture(text = "the published baseline")
            // The importer does not have page-image provenance for this format. Seed one successful scan so
            // the active baseline now carries the exact raster hash a later identical render will produce.
            val seeded = harness.rescan(picture, FakePageEngine(readings = listOf("the published baseline")))
            val baseline = AppContext.open(harness.archiveDir).use { context ->
                context.revisions.pages(assertNotNull(seeded.activeRevisionId)).single()
            }
            val firstEngine = FakePageEngine(readings = listOf(""))
            val resumedEngine = FakePageEngine(readings = listOf("the successful retry"))
            val resumedProgress = mutableListOf<Int>()

            val (interrupted, resumed) = harness.rescanThenResume(
                picture,
                firstEngine = firstEngine,
                resumedEngine = resumedEngine,
                afterPageCommit = { _, _ -> throw kotlinx.coroutines.CancellationException("simulate interruption") },
                onResumedInitialProgress = { context, jobId ->
                    resumedProgress += assertNotNull(context.jobs.get(jobId)).completed
                },
            )

            assertTrue(
                interrupted.failure is kotlinx.coroutines.CancellationException,
                "the first attempt was not interrupted after preserving the failed baseline: ${interrupted.failure}",
            )
            assertEquals(1, firstEngine.calls)
            assertEquals(1, resumedEngine.calls, "a failed page was mistaken for this operation's checkpoint")
            assertEquals(listOf(0), resumedProgress, "a preserved failed page was counted as a successful checkpoint")
            val candidatePage = assertNotNull(resumed.candidatePage)
            assertEquals("the successful retry", candidatePage.extractedText)
            assertEquals(resumed.operation.candidateRevisionId, candidatePage.producerRevisionId)
            assertEquals(assertNotNull(baseline.sourceImage).sha256, assertNotNull(candidatePage.sourceImage).sha256,
                "the retry must use the same raster as the failed preserved baseline")
            assertEquals(OcrOperationStage.COMPLETE, resumed.operation.stage)
            assertEquals(0, resumed.operation.pagesFailed, "the successful retry retained a stale page failure")
            assertEquals(DocumentStatus.COMPLETE, resumed.documentStatus)
            assertEquals("the successful retry", resumed.publishedText)
        }
    }

    @Test
    fun `a reading that keeps the page approved publishes unchanged text`() {
        withHarness { harness ->
            val picture = harness.importPicture(text = "first reading")
            // The engine reads the same text the page already carries: nothing differs, so nothing has to be
            // decided and the revision is complete on its own.
            val engine = FakePageEngine(readings = listOf("first reading"))

            val result = harness.rescan(picture, engine = engine)

            assertEquals(OcrOperationStage.COMPLETE, result.operation.stage)
            assertEquals(0, result.operation.pendingReviewCount)
            assertEquals("first reading", harness.publishedTextOf(picture))
        }
    }

    @Test
    fun `an unreachable provider fails the operation and keeps the published reading`() {
        withHarness { harness ->
            val picture = harness.importPicture(text = "first reading")
            val engine = FakePageEngine(failWith = ImageLlmException.PROVIDER_UNAVAILABLE)

            val result = harness.rescan(picture, engine = engine)

            assertEquals(OcrOperationStage.FAILED, result.operation.stage)
            assertEquals(ImageLlmException.PROVIDER_UNAVAILABLE, result.operation.errorCode)
            assertEquals("first reading", harness.publishedTextOf(picture))
            assertEquals(picture.baselineRevisionId, harness.activeRevisionOf(picture))
        }
    }

    @Test
    fun `an absent embedding model fails before a page is read`() {
        withHarness { harness ->
            val picture = harness.importPicture(text = "first reading")
            val engine = FakePageEngine(readings = listOf("second reading"))

            val result = harness.rescan(picture, engine = engine, embedder = null)

            assertEquals(OcrOperationStage.FAILED, result.operation.stage)
            assertEquals("EMBEDDING_UNAVAILABLE", result.operation.errorCode)
            assertEquals(0, engine.calls, "a rescan that cannot publish may not read pages first")
            assertEquals("first reading", harness.publishedTextOf(picture))
        }
    }

    @Test
    fun `a moved original changes nothing and a managed copy that changed fails without being read`() {
        withHarness { harness ->
            val picture = harness.importPicture(text = "first reading")
            // The reading matches what is published, so this attempt is a no-op that leaves the document
            // released: the subject here is the managed copy, not the review backlog the other tests cover.
            val engine = FakePageEngine(readings = listOf("first reading"))
            // The user's own file is moved away after the import. A rescan reads the archive's managed copy, so
            // nothing about it depends on where the original is — which is the whole point of a managed copy.
            Files.move(harness.sourceFileOf(picture), harness.sourceFileOf(picture).resolveSibling("moved.png"))

            val moved = harness.rescan(picture, engine = engine)
            assertEquals(1, engine.calls)
            assertEquals("first reading", moved.publishedText)

            // The managed copy is then replaced by other bytes. Every reading would be attributed to bytes the
            // archive never recorded, so this is a safe failure and not a reading of the new file.
            val resumed = harness.resumeAfterCorrupting(picture, engine)
            assertEquals(OcrOperationStage.FAILED, resumed.operation.stage)
            assertEquals("RESCAN_MANAGED_COPY_CHANGED", resumed.operation.errorCode)
            assertEquals("first reading", resumed.publishedText)
        }
    }

    @Test
    fun `a cancellation during the first page leaves no candidate page and the published text intact`() {
        withHarness { harness ->
            val picture = harness.importPicture(text = "first reading")
            val result = harness.rescan(
                picture = picture,
                // The engine cancels the job while it is reading, which is the window a cancellation request
                // has to be honoured in.
                engine = FakePageEngine(readings = listOf("second reading")),
                beforePageCommit = { context, jobId -> context.jobs.cancel(jobId) },
            )

            assertEquals(OcrOperationStage.CANCELLED, result.operation.stage)
            assertNull(result.candidatePage, "a cancelled attempt may not commit a page it was stopped in")
            assertEquals("first reading", result.publishedText)
            assertEquals("first reading", result.activeRevisionId?.let { revisionId -> result.publishedText })
            assertEquals(1, result.indexedChunks)
        }
    }

    @Test
    fun `a collection deleted while a page is being read commits nothing`() {
        withHarness { harness ->
            val picture = harness.importPicture(text = "first reading")
            val result = harness.rescan(
                picture = picture,
                engine = FakePageEngine(readings = listOf("second reading")),
                beforePageCommit = { context, _ ->
                    // The deletion is admitted while the page is being read: the commit that follows must not
                    // stage anything, and nothing may resurrect the document.
                    context.collectionService.requestDeletion(CollectionId("default"), "Default")
                },
            )

            // Admitting a deletion cancels the collection's jobs durably, so the attempt stops at its next
            // stage — the page it had just read is never committed, nothing is published, and the deletion
            // machine is what owns the document from here on.
            assertTrue(
                result.failure is kotlinx.coroutines.CancellationException,
                "expected the attempt to stop on the deletion, was ${result.failure}",
            )
            assertEquals(OcrOperationStage.CANCELLED, result.operation.stage)
            assertEquals(1, result.engine?.calls ?: 0)
            // The attempt committed nothing, and the document is the deletion's from here on: no revision of it
            // is published and nothing it read survives as a candidate.
            assertNull(result.candidatePage)
            assertNull(result.activeRevisionId, "the deleted document has no active reading")
        }
    }

    private fun assertNotEqualsId(first: String, second: String) {
        assertTrue(first != second, "the active revision did not move: $first")
    }

    private fun withHarness(block: (RescanHarness) -> Unit) {
        val directory = Files.createTempDirectory("infoscry-rescan")
        try {
            RescanHarness(directory).use(block)
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    internal companion object {
        /** The code the publication refuses a revision whose pages are not all approved with. */
        const val REVISION_AWAITING_REVIEW_CODE = "REVISION_AWAITING_REVIEW"

    }
}

/** A page-reading engine a test can dictate: what it reads, or how it fails. */
internal class FakePageEngine(
    private val readings: List<String> = emptyList(),
    private val failWith: String? = null,
    private val onRead: suspend () -> Unit = {},
    /** Reads each page into a one-paragraph structure, the way a structured engine answers. */
    private val structured: Boolean = false,
) : PageOcrEngine {

    override val engine: OcrEngine = OcrEngine.SURYA

    /** How many pages the engine was asked to read, so a test can prove a page was not read twice. */
    var calls: Int = 0
        private set

    /** What the engine was handed, in order, so a test can assert on the pages it was asked about. */
    val pages: MutableList<PageImage> = mutableListOf()

    override suspend fun transcribe(page: PageImage, settings: OcrSettingsSnapshot): OcrPageResult {
        calls++
        pages += page
        onRead()
        if (failWith != null) {
            throw ImageLlmException(failWith, "the fake engine refused this page")
        }
        val text = readings.getOrElse((calls - 1).coerceAtMost(readings.size - 1).coerceAtLeast(0)) { "" }
        val derived = if (structured) {
            StructureDerivation.derive(
                PageStructureDraft("markdown/1", listOf(BlockDraft(BlockKind.PARAGRAPH, text))),
                page.sha256,
            )
        } else {
            null
        }
        return OcrPageResult(
            text = derived?.extractedText ?: text,
            engine = engine,
            imageSha256 = page.sha256,
            modelVersion = "fake-surya-1",
            structure = derived?.structure,
        )
    }

    override suspend fun runtimeIdentity(): String? = "fake-surya-1"
}

/**
 * A temporary archive with one published picture document, and the rescan services pointed at it.
 *
 * The document is imported through the real import path with a stand-in extractor, so its managed copy, its
 * committed unit, its chunks and its first published revision are the archive's own records rather than rows
 * this harness wrote itself. Everything a rescan then does is compared against those.
 */
internal class RescanHarness(private val directory: Path, seedCollection: Boolean = true) : AutoCloseable {

    /** Opens the archive as a fresh process would, to read what an attempt left behind. */
    fun <T> inContext(block: (AppContext) -> T): T = AppContext.open(harness.dataDir).use(block)

    private val harness: Harness = Harness(directory, seedCollection)

    private val admissions = java.util.concurrent.atomic.AtomicInteger()

    /** Builds the image stage an attempt runs with; null (the default) is a build without one. */
    var imageStage: ((AppContext) -> infoscry.image.ImageStage)? = null

    /** The image mode the next previews confirm; null takes the collection's default. */
    var imageMode: infoscry.image.ImageExtractionMode? = null

    /** The page source previews and attempts read pages through, so a test can count what is rendered. */
    var pageSource: infoscry.document.RescanPageSource = infoscry.document.RescanPageSource()

    val resumedInitialProgress = mutableListOf<Int>()

    /** The archive itself, which is the directory a second process opens. */
    val archiveDir: Path get() = harness.dataDir

    /** One imported picture: the document, its published revision, its page's unit id and its source file. */
    data class Picture(
        val documentId: DocumentId,
        val baselineRevisionId: String,
        val unitId: String,
        val sourceFile: Path,
    )

    /**
     * What one attempt left behind, read back from the archive before its process is closed.
     *
     * The values are read rather than the connection kept open, because the point of every assertion here is
     * what is *durable*: a value read back after the attempt's process is gone is exactly that.
     */
    data class Attempt(
        val operation: OcrOperation,
        val candidatePage: infoscry.storage.RevisionPageText?,
        val candidateApprovals: List<PageApproval>,
        val activeRevisionId: String?,
        val publishedText: String,
        val indexedChunks: Int,
        val documentStatus: infoscry.domain.DocumentStatus?,
        val jobCompleted: Int,
        val jobTotal: Int,
        val engine: FakePageEngine?,
        /** What the attempt threw, if anything, so a test can assert on how it stopped. */
        val failure: Throwable?,
    )

    fun importPicture(text: String): Picture {        val file = harness.sourcesDir.resolve("page.png")
        writePicture(file)
        val run = harness.importDurably(listOf(file), PictureUnits(text))
        val documentId = run.items.single().documentId!!
        AppContext.open(harness.dataDir).use { context ->
            val revisionId = context.revisions.activeRevisionId(documentId)!!
            val page = context.revisions.pages(revisionId).single()
            return Picture(documentId, revisionId, page.unitId.value, file)
        }
    }

    /**
     * A photograph the reading found no words in: its published reading is one empty unit and one standalone image
     * unit, with nothing in the search index.
     */
    fun importPhotoOnly(): Picture {
        val file = harness.sourcesDir.resolve("photo.png")
        Files.write(file, infoscry.image.FinderFixtures.png(240, 180, 3))
        val empty = object : PageOcrEngine {
            override val engine = OcrEngine.TESSERACT
            override suspend fun transcribe(page: PageImage, settings: OcrSettingsSnapshot) = OcrPageResult(
                text = "", engine = OcrEngine.TESSERACT, imageSha256 = page.sha256,
                errorCode = OcrPageResult.EMPTY_READING_CODE,
            )
        }
        val snapshot = OcrSettingsSnapshot(
            engine = OcrEngine.TESSERACT,
            mode = infoscry.ocr.OcrImportMode.FILL_MISSING,
            language = "eng",
            extractorVersion = infoscry.extract.EXTRACTOR_SCHEMA_VERSION,
            imageExtraction = infoscry.image.ImageExtractionMode.EMBEDDED,
        )
        AppContext.open(harness.dataDir).use { context ->
            val job = harness.enqueueForTest(context, listOf(file), ocr = snapshot)
            val images = infoscry.image.ImageStage(
                infoscry.image.ImageFinders(listOf(infoscry.image.StandaloneImageFinder())),
                infoscry.image.LayoutRegions(infoscry.ocr.PageOcrEngines(emptyList())),
                infoscry.image.ImageArtifacts(), context.imageStore, context.documents,
            )
            harness.attach(
                context,
                ImportPipeline(
                    detector = infoscry.extract.MediaTypeDetector(),
                    registry = infoscry.extract.ExtractorRegistry(
                        listOf(infoscry.extract.ImageExtractor(infoscry.ocr.PageOcrEngines(listOf(empty)))),
                        infoscry.extract.TextualFallbackExtractor(),
                    ),
                    sink = StoredUnitsSink(context.paths, context.documents, context.content, context.corrections),
                    images = images,
                ),
            )
            harness.awaitJob(context, job.id)
        }
        AppContext.open(harness.dataDir).use { context ->
            val documentId = context.documents.listByCollection(CollectionId("default"), limit = 10).single().id
            val revisionId = assertNotNull(context.revisions.activeRevisionId(documentId))
            val page = context.revisions.pages(revisionId).first()
            return Picture(documentId, revisionId, page.unitId.value, file)
        }
    }

    /**
     * A two-page PDF: page one carries [cleanText] as its own text layer, and page two has no text layer at all,
     * which is the case a scan presents. The published reading of each page is the one the import committed,
     * with page two's published text given by [scannedText].
     */
    fun importCleanAndScannedPdf(
        cleanText: String,
        scannedText: String,
        publishedCleanText: String = cleanText,
    ): Picture {
        val file = harness.sourcesDir.resolve("clean-and-scanned.pdf")
        PDDocument().use { pdf ->
            val clean = PDPage()
            pdf.addPage(clean)
            PDPageContentStream(pdf, clean).use { content ->
                content.beginText()
                content.setFont(PDType1Font(Standard14Fonts.FontName.HELVETICA), 12f)
                content.newLineAtOffset(72f, 700f)
                content.showText(cleanText)
                content.endText()
            }
            pdf.addPage(PDPage())
            pdf.save(file.toFile())
        }
        val run = harness.importDurably(listOf(file), PdfPageUnits(listOf(publishedCleanText, scannedText)))
        val documentId = assertNotNull(run.items.single().documentId)
        AppContext.open(harness.dataDir).use { context ->
            val revisionId = assertNotNull(context.revisions.activeRevisionId(documentId))
            val firstPage = context.revisions.pages(revisionId).first()
            return Picture(documentId, revisionId, firstPage.unitId.value, file)
        }
    }

    /** A three-page PDF with two clean text layers and one page selected for image reading. */
    fun importTwoCleanAndScannedPdf(cleanTexts: List<String>, scannedText: String): Picture {
        require(cleanTexts.size == 2)
        val file = harness.sourcesDir.resolve("two-clean-and-scanned.pdf")
        PDDocument().use { pdf ->
            cleanTexts.forEach { text ->
                val clean = PDPage()
                pdf.addPage(clean)
                PDPageContentStream(pdf, clean).use { content ->
                    content.beginText()
                    content.setFont(PDType1Font(Standard14Fonts.FontName.HELVETICA), 12f)
                    content.newLineAtOffset(72f, 700f)
                    content.showText(text)
                    content.endText()
                }
            }
            pdf.addPage(PDPage())
            pdf.save(file.toFile())
        }
        val run = harness.importDurably(listOf(file), PdfPageUnits(cleanTexts + scannedText))
        val documentId = assertNotNull(run.items.single().documentId)
        AppContext.open(harness.dataDir).use { context ->
            val revisionId = assertNotNull(context.revisions.activeRevisionId(documentId))
            val firstPage = context.revisions.pages(revisionId).first()
            return Picture(documentId, revisionId, firstPage.unitId.value, file)
        }
    }

    /** A PDF whose pages all satisfy the automatic text selector, so only explicit choice causes a read. */
    fun importCleanTextPdf(texts: List<String>): Picture {
        val file = harness.sourcesDir.resolve("three-clean-pages.pdf")
        PDDocument().use { pdf ->
            texts.forEach { text ->
                val page = PDPage()
                pdf.addPage(page)
                PDPageContentStream(pdf, page).use { content ->
                    content.beginText()
                    content.setFont(PDType1Font(Standard14Fonts.FontName.HELVETICA), 12f)
                    content.newLineAtOffset(72f, 700f)
                    content.showText(text)
                    content.endText()
                }
            }
            pdf.save(file.toFile())
        }
        val run = harness.importDurably(listOf(file), PdfPageUnits(texts))
        val documentId = assertNotNull(run.items.single().documentId)
        AppContext.open(harness.dataDir).use { context ->
            val revisionId = assertNotNull(context.revisions.activeRevisionId(documentId))
            val firstPage = context.revisions.pages(revisionId).first()
            return Picture(documentId, revisionId, firstPage.unitId.value, file)
        }
    }

    /** What a rescan preview answers for [documentId] when it is taken now, with the Surya method. */
    fun previewOf(
        documentId: DocumentId,
        selection: RescanSelection = RescanSelection.Automatic,
        method: ReadingMethod = ReadingMethod.Surya,
    ): RescanPreview = AppContext.open(harness.dataDir).use { context ->
        writeSelection(context)
        runBlocking {
            rescanServiceOf(context, FakePageEngine()).preview(
                CollectionId("default"), documentId, method, selection,
            )
        }
    }

    /** A second, different picture document in the same collection, for the tests that need a neighbour. */
    fun importAnotherPicture(text: String): Picture {
        val file = harness.sourcesDir.resolve("another-page.png")
        val image = BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB)
        for (x in 0 until 8) {
            for (y in 0 until 8) image.setRGB(x, y, 0xEEEEEE)
        }
        ImageIO.write(image, "png", file.toFile())
        val run = harness.importDurably(listOf(file), PictureUnits(text))
        val documentId = run.items.single().documentId!!
        AppContext.open(harness.dataDir).use { context ->
            val revisionId = context.revisions.activeRevisionId(documentId)!!
            val page = context.revisions.pages(revisionId).single()
            return Picture(documentId, revisionId, page.unitId.value, file)
        }
    }

    /** One imported plain-text document: a format without page images, so a rescan has nothing to read again. */
    fun importTextDocument(): DocumentId {
        val file = harness.sourcesDir.resolve("notes.txt")
        Files.writeString(file, "Ordinary notes about the meeting\n")
        val run = harness.importDurably(listOf(file), RecordingUnits(units = 1))
        return assertNotNull(run.items.single().documentId)
    }

    /** What one rescan preview answered for [documentId], or the refusal it was refused with. */
    fun previewRefusal(documentId: DocumentId): Throwable? =
        AppContext.open(harness.dataDir).use { context ->
            runBlocking {
                runCatching {
                    rescanServiceOf(context, FakePageEngine()).preview(
            CollectionId("default"), documentId, ReadingMethod.Surya,
        )
                }.exceptionOrNull()
            }
        }

    /** The text the document publishes now, as its active revision holds it. */
    fun publishedTextOf(picture: Picture): String = AppContext.open(harness.dataDir).use { context ->
        val revisionId = context.revisions.activeRevisionId(picture.documentId)!!
        context.revisions.pages(revisionId).single().extractedText
    }

    fun activeRevisionOf(picture: Picture): String = AppContext.open(harness.dataDir).use { context ->
        context.revisions.activeRevisionId(picture.documentId)!!
    }

    /** How many of the document's chunks the search index holds, which is what a reader would find. */
    fun indexedChunksOf(picture: Picture): Int = AppContext.open(harness.dataDir).use { context ->
        context.index().chunkCount(CollectionId("default"), picture.documentId)
    }

    fun managedCopyOf(picture: Picture): Path = harness.managedOriginal(picture.documentId)

    /** The file the user imported, so a test can move it away and prove a rescan does not need it. */
    fun sourceFileOf(picture: Picture): Path = picture.sourceFile

    /**
     * An attempt admitted while the managed copy was intact and run after it changed.
     *
     * The order is deliberate: the preview looks at the copy's hash, so the corruption has to land between
     * admission and the reading to test what the *attempt* does about it — which is refuse, rather than
     * attribute a reading to bytes the archive never recorded.
     */
    fun resumeAfterCorrupting(picture: Picture, engine: FakePageEngine): Attempt =
        AppContext.open(harness.dataDir).use { context ->
            val operationId = admitFor(context, picture)
            Files.write(managedCopyOf(picture), byteArrayOf(1, 2, 3, 4))
            runAttempt(context, operationId, engine, TestDocumentEmbedder(), null, picture)
        }

    /** One whole rescan: preview, admit, and the attempt the admission queued. */
    fun rescan(
        picture: Picture,
        engine: FakePageEngine,
        embedder: DocumentEmbedder? = TestDocumentEmbedder(),
        selection: RescanSelection = RescanSelection.Automatic,
        beforePageCommit: (suspend (AppContext, JobId) -> Unit)? = null,
        afterPublication: (suspend (AppContext, JobId) -> Unit)? = null,
        afterPageCommit: (suspend (AppContext, Int) -> Unit)? = null,
        method: ReadingMethod = ReadingMethod.Surya,
        beforeRun: (AppContext, String) -> Unit = { _, _ -> },
    ): Attempt = AppContext.open(harness.dataDir).use { context ->
            val operationId = admitFor(context, picture, selection, method)
        beforeRun(context, operationId)
        runAttempt(context, operationId, engine, embedder, beforePageCommit, picture, afterPublication, afterPageCommit)
    }

    /** Simulates a worker interruption and a new worker resuming from the same durable operation row. */
    fun rescanThenResume(
        picture: Picture,
        firstEngine: FakePageEngine,
        resumedEngine: FakePageEngine,
        afterPageCommit: (suspend (AppContext, Int) -> Unit)? = null,
        onResumedInitialProgress: suspend (AppContext, JobId) -> Unit = { _, _ -> },
        afterPageStaged: (suspend (AppContext, Int) -> Unit)? = null,
    ): Pair<Attempt, Attempt> = AppContext.open(harness.dataDir).use { context ->
        val operationId = admitFor(context, picture)
        val interrupted = runAttempt(
            context,
            operationId,
            firstEngine,
            TestDocumentEmbedder(),
            beforePageCommit = null,
            picture = picture,
            afterPageCommit = afterPageCommit,
            afterPageStaged = afterPageStaged,
        )
        val resumed = runAttempt(
            context,
            operationId,
            resumedEngine,
            TestDocumentEmbedder(),
            beforePageCommit = null,
            picture = picture,
            onInitialProgress = { jobId -> onResumedInitialProgress(context, jobId) },
        )
        interrupted to resumed
    }

    /** Another attempt of an operation the archive already holds. */
    fun resumeRescan(operationId: String, engine: FakePageEngine, picture: Picture): Attempt =
        AppContext.open(harness.dataDir).use { context ->
            runAttempt(context, operationId, engine, TestDocumentEmbedder(), null, picture)
        }

    /** Writes the collection's local reading-method default. */
    private fun writeSelection(context: AppContext) {
        val collection = assertNotNull(context.collections.get(CollectionId("default")))
        context.collections.updateOcrSettings(
            CollectionId("default"),
            collection.ocrSettings().copy(language = "eng", defaultMethod = ReadingMethod.Surya),
        )
    }

    /** Rewrites the collection's OCR selection from what it holds now, for the stale-preview tests. */
    fun updateSelection(change: (CollectionOcrSettings) -> CollectionOcrSettings) {
        AppContext.open(harness.dataDir).use { context ->
            val current = assertNotNull(context.collections.get(CollectionId("default"))).ocrSettings()
            context.collections.updateOcrSettings(CollectionId("default"), change(current))
        }
    }

    /** One preview of [picture] using the chosen reading method. */
    fun previewFor(picture: Picture, method: ReadingMethod = ReadingMethod.Surya): String =
        AppContext.open(harness.dataDir).use { context ->
            writeSelection(context)
            runBlocking {
                rescanServiceOf(context, FakePageEngine())
                    .preview(CollectionId("default"), picture.documentId, method)
            }.previewId
        }

    /** One admission against a preview taken against the selection the tests name. */
    fun admitOnly(
        picture: Picture,
        selection: RescanSelection = RescanSelection.Automatic,
    ): OcrOperation = AppContext.open(harness.dataDir).use { context ->
        admitOnly(context, picture, selection)
    }

    fun admitOnly(
        context: AppContext,
        picture: Picture,
        selection: RescanSelection = RescanSelection.Automatic,
    ): OcrOperation {
        writeSelection(context)
        val service = rescanServiceOf(context, FakePageEngine())
        val preview = runBlocking {
            service.preview(CollectionId("default"), picture.documentId, ReadingMethod.Surya, selection)
        }
        return runBlocking {
            service.admitRescan(
                collectionId = CollectionId("default"),
                documentId = picture.documentId,
                previewId = preview.previewId,
                requestId = "rescan-request-${admissions.incrementAndGet()}",
            )
        }
    }

    /** What one admission of a fresh preview answered, or the refusal it was refused with. */
    fun admitRefusal(picture: Picture, requestId: String): Throwable? =
        AppContext.open(harness.dataDir).use { context ->
            val service = rescanServiceOf(context, FakePageEngine())
            runBlocking {
                runCatching {
                    val preview = service.preview(CollectionId("default"), picture.documentId, ReadingMethod.Surya)
                    service.admitRescan(
                        collectionId = CollectionId("default"),
                        documentId = picture.documentId,
                        previewId = preview.previewId,
                        requestId = requestId,
                    )
                }.exceptionOrNull()
            }
        }

    /** What one admission of a named preview answered, or the refusal it was refused with. */
    fun admitRefusal(picture: Picture, previewId: String, requestId: String): Throwable? =
        AppContext.open(harness.dataDir).use { context ->
            runBlocking {
                runCatching {
                    rescanServiceOf(context, FakePageEngine()).admitRescan(
                        collectionId = CollectionId("default"),
                        documentId = picture.documentId,
                        previewId = previewId,
                        requestId = requestId,
                    )
                }.exceptionOrNull()
            }
        }

    // ---- internals ----

    /** Admits one rescan of [picture] with [method] and answers its operation id, without running it. */
    fun admit(picture: Picture, method: ReadingMethod): String = AppContext.open(harness.dataDir).use { context ->
        admitFor(context, picture, method = method)
    }

    /** Runs one attempt of an admitted operation, optionally stopping it just before publication. */
    fun runAdmitted(
        operationId: String,
        picture: Picture,
        engine: FakePageEngine,
        beforeCandidatePublication: (suspend (AppContext, JobId) -> Unit)? = null,
    ): Attempt = AppContext.open(harness.dataDir).use { context ->
        runAttempt(
            context, operationId, engine, TestDocumentEmbedder(), null, picture,
            beforeCandidatePublication = beforeCandidatePublication,
        )
    }

    /** The published page texts of [picture]'s document, in page order. */
    fun publishedPagesOf(picture: Picture): List<infoscry.storage.RevisionPageText> =
        AppContext.open(harness.dataDir).use { context ->
            context.revisions.pages(assertNotNull(context.revisions.activeRevisionId(picture.documentId)))
        }

    private fun admitFor(
        context: AppContext,
        picture: Picture,
        selection: RescanSelection = RescanSelection.Automatic,
        method: ReadingMethod = ReadingMethod.Surya,
    ): String {
        writeSelection(context)
        val engine = FakePageEngine()
        val service = rescanServiceOf(context, engine)
        return runBlocking {
            val preview = service.preview(CollectionId("default"), picture.documentId, method, selection, imageMode)
            service.admitRescan(
                collectionId = CollectionId("default"),
                documentId = picture.documentId,
                previewId = preview.previewId,
                // A distinct request id per admission: the same id is the same request, which is exactly what
                // the routes' idempotency rests on and not what these tests are about.
                requestId = "rescan-request-${admissions.incrementAndGet()}",
            ).operationId
        }
    }

    internal fun runAttempt(
        context: AppContext,
        operationId: String,
        engine: FakePageEngine,
        embedder: DocumentEmbedder?,
        beforePageCommit: (suspend (AppContext, JobId) -> Unit)?,
        picture: Picture,
        afterPublication: (suspend (AppContext, JobId) -> Unit)? = null,
        afterPageCommit: (suspend (AppContext, Int) -> Unit)? = null,
        onInitialProgress: (suspend (JobId) -> Unit)? = null,
        useAdmittedJob: Boolean = false,
        beforeCandidatePublication: (suspend (AppContext, JobId) -> Unit)? = null,
        afterPageStaged: (suspend (AppContext, Int) -> Unit)? = null,
    ): Attempt {
        val before = assertNotNull(context.ocrOperations.operation(operationId))
        val claimed = runBlocking {
            if (useAdmittedJob) {
                val jobId = assertNotNull(before.jobId, "the admitted operation has a queued attempt")
                assertNotNull(context.jobs.claim(JobId(jobId)), "the actual admitted job can be claimed")
            } else {
                val queued = context.jobs.enqueue(
                    type = JobType.RESCAN,
                    collectionId = CollectionId("default"),
                    payload = RescanJobPayload(
                        collectionId = "default",
                        documentId = picture.documentId.value,
                        operationId = operationId,
                    ).encode(),
                    total = 1,
                )
                assertNotNull(context.jobs.claim(queued.id))
            }
        }
        // The page is read first and the hook runs before the page is committed, which is the window a
        // cancellation request or a collection deletion has to be honoured in.
        val effective = if (beforePageCommit == null) {
            engine
        } else {
            HookedEngine(engine, context, claimed.id, beforePageCommit)
        }
        val handler = RescanJobHandler(
            paths = context.paths,
            collections = context.collections,
            documents = context.documents,
            library = context.library,
            mutations = context.mutations,
            jobs = context.jobs,
            revisions = context.revisions,
            operations = context.ocrOperations,
            publication = context.revisionPublication,
            chunker = Chunker(WhitespaceTokenCounter(prefixTokens = 2, specialTokens = 1)),
            documentEmbedder = { embedder },
            engineFor = { _, _, _ -> effective },
            profileRevisionOf = { revisionId -> context.ocrProfiles.findRevision(revisionId) },
            afterCandidatePublished = { jobId -> afterPublication?.invoke(context, jobId) },
            afterPageCommitted = { jobId, ordinal -> afterPageCommit?.invoke(context, ordinal) },
            afterPageStaged = { jobId, ordinal -> afterPageStaged?.invoke(context, ordinal) },
            afterInitialProgressReported = { jobId -> onInitialProgress?.invoke(jobId) },
            beforeCandidatePublication = { jobId -> beforeCandidatePublication?.invoke(context, jobId) },
            corrector = context.candidateCorrector,
            pages = pageSource,
            images = imageStage?.invoke(context),
            imageStore = context.imageStore,
            afterRescan = { operation, collection, document ->
                context.entityExtractionService.startFollowup(operation, collection, listOf(document))
            },
        )
        val failure = runBlocking {
            runCatching {
                handler.handle(
                    assertNotNull(context.jobs.get(claimed.id)),
                    JobStage(claimed.id, context.jobs, context.collections, context.mutations),
                )
            }.exceptionOrNull()
        }
        runBlocking {
            // The runner's own endings, so the archive is left as a stopped attempt leaves it: a cancelled job
            // is cancelled, and an attempt that paused or finished completes.
            val running = context.jobs.get(claimed.id)
            if (running != null && running.state == JobState.RUNNING) {
                if (running.cancelRequested) {
                    context.jobs.finishCancelled(claimed.id)
                } else {
                    context.jobs.complete(claimed.id)
                }
            }
        }
        // A collection deletion cascades the document and its operations away, so a row that is gone is an
        // answer rather than a missing one: it is what "this document is not one this attempt owns" means.
        // A deleted collection cascades the document and its operations away, so a row that is gone is an
        // answer rather than a missing one; the last state this attempt recorded stands in for it.
        val operation = context.ocrOperations.operation(operationId) ?: before.copy(
            stage = OcrOperationStage.CANCELLED,
        )
        val candidate = if (context.ocrOperations.operation(operationId) == null) {
            null
        } else {
            operation.candidateRevisionId
        }
        val pages = candidate?.let { revisionId -> context.revisions.pages(revisionId) }.orEmpty()
        val active = context.revisions.activeRevisionId(picture.documentId)
        return Attempt(
            operation = operation,
            candidatePage = pages.singleOrNull(),
            candidateApprovals = pages.map { page -> page.approval },
            activeRevisionId = active,
            publishedText = active
                ?.let { revisionId -> context.revisions.pages(revisionId).singleOrNull() }
                ?.extractedText
                .orEmpty(),
            indexedChunks = context.index().chunkCount(CollectionId("default"), picture.documentId),
            documentStatus = context.documents.get(picture.documentId)?.status,
            jobCompleted = context.jobs.get(claimed.id)?.completed ?: -1,
            jobTotal = context.jobs.get(claimed.id)?.total ?: -1,
            engine = engine,
            failure = failure,
        )
    }

    internal fun rescanServiceOf(context: AppContext, engine: PageOcrEngine?): RescanService = RescanService(
        paths = context.paths,
        collections = context.collections,
        documents = context.documents,
        revisions = context.revisions,
        jobs = context.jobs,
        operations = context.ocrOperations,
        mutations = context.mutations,
        blockers = context.blockers,
        publication = context.revisionPublication,
        profileOf = { profileId -> context.ocrProfiles.findById(profileId) },
        profileRevisionOf = { revisionId -> context.ocrProfiles.findRevision(revisionId) },
        engines = { _, _, _ -> engine },
        embedderAvailable = { true },
        pages = pageSource,
    )

    private fun writePicture(file: Path) {
        val image = BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB)
        for (x in 0 until 8) {
            for (y in 0 until 8) image.setRGB(x, y, 0xFFFFFF)
        }
        ImageIO.write(image, "png", file.toFile())
    }

    override fun close() {
        harness.close()
    }
}

/**
 * A page engine that calls back between the reading and its commit.
 *
 * That instant is where a cancellation request or a collection deletion lands in a real attempt: the page's
 * reading has come back and the commit is still ahead. Only a test can hold an attempt exactly there.
 */
private class HookedEngine(
    private val delegate: FakePageEngine,
    private val context: AppContext,
    private val jobId: JobId,
    private val afterRead: suspend (AppContext, JobId) -> Unit,
) : PageOcrEngine {

    override val engine: OcrEngine get() = delegate.engine

    /** The delegate's own identity: an attempt compares it with the one its operation was admitted with. */
    override suspend fun runtimeIdentity(): String? = delegate.runtimeIdentity()

    override suspend fun transcribe(page: PageImage, settings: OcrSettingsSnapshot): OcrPageResult {
        val reading = delegate.transcribe(page, settings)
        afterRead(context, jobId)
        return reading
    }
}

/** An extractor for a PDF whose pages the test dictates: one published unit per page, keyed as a PDF page is. */
internal class PdfPageUnits(private val texts: List<String>) : DocumentExtractor {

    override val supportedMediaTypes: Set<String> = setOf("application/pdf")

    override fun extract(input: ExtractionInput): kotlinx.coroutines.flow.Flow<ExtractionEvent> =
        kotlinx.coroutines.flow.flow {
            texts.forEachIndexed { ordinal, text ->
                val key = "page:${ordinal + 1}"
                if (!input.isCommitted(key)) {
                    input.boundary.unit {
                        emit(
                            ExtractionEvent.UnitReady(
                                key = key,
                                ordinal = ordinal,
                                unit = ContentUnitDraft(
                                    locator = SourceLocation.PdfPage(ordinal + 1),
                                    extractedText = text,
                                    searchText = text,
                                    method = ExtractionMethod.DIRECT_TEXT,
                                ),
                            ),
                        )
                    }
                }
            }
            input.boundary.unit {
                emit(ExtractionEvent.Finished(metadata = emptyMap(), totalUnits = texts.size))
            }
        }
}

/** An extractor for a picture document: one page, whose text the test dictates. */
internal class PictureUnits(private val text: String) : DocumentExtractor {

    override val supportedMediaTypes: Set<String> = setOf("image/png")

    override fun extract(input: ExtractionInput): kotlinx.coroutines.flow.Flow<ExtractionEvent> =
        kotlinx.coroutines.flow.flow {
            if (!input.isCommitted(KEY)) {
                input.boundary.unit {
                    emit(
                        ExtractionEvent.UnitReady(
                            key = KEY,
                            ordinal = 0,
                            unit = ContentUnitDraft(
                                locator = SourceLocation.Image(input.originalFilename),
                                extractedText = text,
                                searchText = text,
                                method = ExtractionMethod.OCR,
                            ),
                        ),
                    )
                }
            }
            input.boundary.unit {
                emit(ExtractionEvent.Finished(metadata = emptyMap(), totalUnits = 1))
            }
        }

    private companion object {
        const val KEY = "image"
    }
}
