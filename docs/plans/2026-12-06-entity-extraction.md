# People, places and events Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** An LLM extracts the people, organizations, places, events and relations named in each text unit of a collection
as sourced, reviewable claims in PostgreSQL. People read and review them on a *People & places* tab with one page per
entity. Investigate gets three non-citable graph tools, and imports can run the extraction for the documents they read.

**Architecture:** A new `infoscry.entity` package owns:

- the answer schema and validation (pure);
- `EntityStore` (tables, one transaction per unit);
- `EntityExtractor` (prompt, windows, model call);
- `EntityExtractionService` with `EntityExtractionJobHandler` (job type `ENTITY_EXTRACTION`, in its own worker lane);
- `EntityReviewService` and `EntityReadService`.

Thin Ktor routes and Clikt commands sit over the services, as for the glossary and the image rescan. The web adds a tab,
an entity page, a start dialog and review lists. Phase 2 (per-collection extensions) is out of this plan.

**Tech Stack:** Kotlin/JVM 25, PostgreSQL 17 (Testcontainers in tests), Ktor, Clikt, kotlinx.serialization,
Svelte 5 (legacy `export let`), Vitest, Playwright e2e via node.

**Spec:** [docs/specs/2026-12-06-entity-extraction-design.md](../specs/2026-12-06-entity-extraction-design.md)

## Global Constraints

- PostgreSQL only; no Neo4j, no second store, nothing written to `search_chunks`.
- Core types exactly: `PERSON`, `ORGANIZATION`, `PLACE`, `EVENT`.
- Statuses exactly:
  - claims: `UNREVIEWED`, `CONFIRMED`, `CORRECTED`, `REJECTED`, `OUTDATED`;
  - proposals: `PROPOSED`, `ACCEPTED`, `REJECTED`;
  - reasons: `SAME_NAME`, `GLOSSARY`;
  - extraction outcomes: `DONE`, `FAILED`;
  - time precision: `DAY`, `MONTH`, `YEAR`, `UNKNOWN`.
- Limits per unit: at most 80 mentions and 80 relations; name ≤ 200 characters; excerpt ≤ 400; relation label ≤ 60.
- A unit that failed twice with the same `text_sha256` and `schema_version` is skipped unless *Extract again*.
- Error codes exactly: `ENTITY_EXTRACTION_INVALID`, `ENTITY_EXTRACTION_TRUNCATED`, `ENTITY_EXTRACTION_REFUSED`,
  `ENTITY_EXTRACTION_TIMEOUT`, `ENTITY_PROFILE_UNAVAILABLE`.
- Product copy in English. Tab title `People & places`, dialog title `Extract people, places and events`.
- Every operation is idempotent and converges after a crash: run twice, interrupt at each step and run again.
- Shared edits carry the version they were made from (409 `EDIT_CONFLICT` when stale). Every decision is attributed to
  the ambient actor.
- Every route has a rule in `Authorization.kt`; a non-member gets 404.
- No names, excerpts, labels, prompts or model answers in logs or error messages; only ids, counts and codes.
- Image units (`ImageIdentity.isImageOrdinal`) are never extracted.
- Every JVM headless (`-Djava.awt.headless=true`); a test that spawns `java` passes it with
  `--enable-native-access=ALL-UNNAMED`.
- Iterate with `./gradlew test -PskipFrontend --tests <class>` and `cd web && npm test -- --run && npm run check`;
  run `./gradlew check` before reporting done.
- Normal tests use fake providers only. Real check: one local Ollama run on a redistributable fixture (Task 13).

## Review Focus

- **A name that differs from the unit text only in case, NFD/NFC or whitespace** (`ANNA  BERG` against `Anna Berg`)
  passes excerpt and name validation. A name that is absent fails. Test in Task 3.
- **A model answer with a relation to an index out of range, a relation from a mention to itself, or `date_from` after
  `date_to`** drops that claim only and keeps the rest. Test in Task 3.
- **Two editors press Start at the same moment** and both get the same queued job, never two jobs and never a refusal.
  Test in Task 6.
- **A document deleted while the job is between its model call and its commit** is skipped without failing the run, and
  the run still completes. Test in Task 6.
- **Merges in a chain** (A merged into B while a proposal B–C is pending, then B merged into C) leave every old id
  resolving to C in one hop, and the pending proposal is retargeted rather than lost. Test in Task 8.

---

### Task 1: Completion truncation flag and a profile client factory

**Files:**
- Modify: `src/main/kotlin/infoscry/llm/LlmClient.kt` (`LlmCompletion`)
- Modify: `src/main/kotlin/infoscry/llm/OpenAiCompatibleClient.kt`, `src/main/kotlin/infoscry/llm/AnthropicClient.kt` (their `complete`)
- Create: `src/main/kotlin/infoscry/llm/LlmClients.kt`
- Test: `src/test/kotlin/infoscry/llm/OpenAiCompatibleClientTest.kt`, `src/test/kotlin/infoscry/llm/AnthropicClientTest.kt`

**Interfaces:**
- Produces:
  - `data class LlmCompletion(val text: String, val usage: TokenUsage = TokenUsage(0, 0), val truncated: Boolean = false)`
  - `object LlmClients { fun completion(profile: LlmProfile, environment: (String) -> String? = System::getenv): LlmCompletionClient }`.
    It chooses `OpenAiCompatibleClient` or `AnthropicClient` by `LlmProvider`, as `ConversationTitler.title` does.

- [ ] **Step 1: Write failing tests:**
  - `a completion stopped by the output limit is truncated`: OpenAI non-streaming `finish_reason: "length"` gives
    `truncated == true`, and `"stop"` gives `false`;
  - the same test for Anthropic with `stop_reason: "max_tokens"` against `"end_turn"`.
- [ ] **Step 2: Run** `./gradlew test -PskipFrontend --tests 'infoscry.llm.*ClientTest'`. Expected: FAIL (no parameter `truncated`).
- [ ] **Step 3: Implement** the field, set it in both `complete` methods, and add `LlmClients`. Existing callers do not change.
- [ ] **Step 4: Run** the same command. Expected: PASS.
- [ ] **Step 5: Commit** `git commit -m "Report truncated completions and build a completion client from a profile"`

### Task 2: Schema, job type and domain types

**Files:**
- Create: `src/main/resources/db/migration/007_entities.sql`. Use the next free number if `007` is taken when you
  start. The image tagging spec reserves 007 but is not implemented.
- Modify: `src/main/kotlin/infoscry/storage/SchemaMigrator.kt` (`STEPS`, `SUPPORTED_VERSION`)
- Modify: `src/main/kotlin/infoscry/domain/Models.kt` (`JobType.ENTITY_EXTRACTION`, with a KDoc like `IMAGE_RESCAN`'s)
- Create: `src/main/kotlin/infoscry/entity/Entities.kt`
- Test: `src/test/kotlin/infoscry/storage/SchemaMigratorTest.kt`

**Interfaces:**
- Produces, in `Entities.kt`:
  - `enum class EntityType { PERSON, ORGANIZATION, PLACE, EVENT }`
  - `enum class ClaimStatus { UNREVIEWED, CONFIRMED, CORRECTED, REJECTED, OUTDATED }`
  - `enum class ProposalStatus { PROPOSED, ACCEPTED, REJECTED }`
  - `enum class ProposalReason { SAME_NAME, GLOSSARY }`
  - `enum class TimePrecision { DAY, MONTH, YEAR, UNKNOWN }`
  - `data class ClaimTime(val text: String, val dateFrom: LocalDate?, val dateTo: LocalDate?, val precision: TimePrecision, val clockFrom: LocalTime?, val clockTo: LocalTime?)`
  - `@JvmInline value class EntityId(val value: String)`
  - `const val ENTITY_SCHEMA_VERSION = 1`
- Tables, all `ON DELETE CASCADE` from `collections`, and from `documents` where they name a document:
  - `entity_extractions(collection_id, document_id, unit_id, text_sha256, schema_version, profile_id, model, outcome, error_code, answer_json, failure_count, created_at, updated_at)`, primary key `(unit_id, text_sha256, schema_version)`;
  - `entities(id PK, collection_id, type, display_name, version, created_at, created_by, updated_at, updated_by)`;
  - `entity_redirects(from_id PK, collection_id, to_id NULL)`. `NULL` means the entity is no longer in the collection;
  - `entity_mentions(id PK, collection_id, document_id, unit_id, text_sha256, schema_version, position, type, name, match_key NULL, redacted, description, excerpt, time_text, date_from, date_to, precision, clock_from, clock_to, place_mention_id NULL, entity_id, status, original_json NULL, version, reviewed_at, reviewed_by)`;
  - `entity_relations(id PK, collection_id, document_id, unit_id, text_sha256, schema_version, position, subject_mention_id, object_mention_id, label, time fields, excerpt, status, original_json, version, reviewed_at, reviewed_by)`;
  - `entity_identity_proposals(collection_id, entity_a, entity_b, reason, status, version, decided_at, decided_by)`,
    unique on `(collection_id, entity_a, entity_b)` with `entity_a < entity_b`;
  - `collections.default_entity_profile_id TEXT NULL`.
- Indexes: mentions on `(entity_id)`, `(unit_id, text_sha256)` and `(collection_id, type, match_key)`; relations on
  `(subject_mention_id)` and `(object_mention_id)`.
- Attribution columns follow the same pattern as the `collection_glossary_groups_attribution` columns in the baseline.

- [ ] **Step 1: Write the failing migrator test** `upgrades to the entities schema and keeps rows`: migrate a database
  at the previous version holding one collection, then assert the new tables exist, `default_entity_profile_id` is null,
  and `SUPPORTED_VERSION` equals the new number.
- [ ] **Step 2: Run** `./gradlew test -PskipFrontend --tests 'infoscry.storage.SchemaMigratorTest'`. Expected: FAIL.
- [ ] **Step 3: Implement** the script, the step, the job type and `Entities.kt`.
- [ ] **Step 4: Run** the same command. Expected: PASS.
- [ ] **Step 5: Commit** `git commit -m "Add the entities schema and job type"`

### Task 3: Answer schema, parsing and validation

**Files:**
- Create: `src/main/kotlin/infoscry/entity/ExtractionAnswer.kt`, `src/main/kotlin/infoscry/entity/ExtractionValidator.kt`, `src/main/kotlin/infoscry/entity/RedactionMarkers.kt`
- Test: `src/test/kotlin/infoscry/entity/ExtractionValidatorTest.kt`, `src/test/kotlin/infoscry/entity/RedactionMarkersTest.kt`

**Interfaces:**
- Produces:
  - `@Serializable data class AnswerMention(val type: String, val name: String, val description: String? = null, val excerpt: String, val time: AnswerTime? = null, val place: Int? = null)`
  - `@Serializable data class AnswerRelation(val subject: Int, val obj: Int /* JSON "object" */, val label: String, val excerpt: String, val time: AnswerTime? = null)`
  - `@Serializable data class AnswerTime(val text: String, val dateFrom: String? = null, val dateTo: String? = null, val precision: String = "UNKNOWN", val clockFrom: String? = null, val clockTo: String? = null)`
  - `@Serializable data class ExtractionAnswer(val mentions: List<AnswerMention>, val relations: List<AnswerRelation>)`
  - `const val ANSWER_JSON_SCHEMA: String`: the JSON Schema sent as the structured-output format and quoted in the prompt.
  - `data class ValidMention(val position: Int, val type: EntityType, val name: String, val matchKey: String?, val redacted: Boolean, val description: String?, val excerpt: String, val time: ClaimTime?, val placePosition: Int?)`
  - `data class ValidRelation(val position: Int, val subject: Int, val obj: Int, val label: String, val excerpt: String, val time: ClaimTime?)`
  - `data class ValidatedAnswer(val mentions: List<ValidMention>, val relations: List<ValidRelation>, val dropped: Int)`
  - `object ExtractionValidator { fun parse(json: String): ExtractionAnswer /* throws ExtractionInvalidException */; fun validate(answer: ExtractionAnswer, unitText: String): ValidatedAnswer }`
  - `object RedactionMarkers { fun isRedacted(name: String): Boolean }`
- Rules:
  - Matching NFC-normalizes, lowercases (root locale) and collapses whitespace on both sides.
  - The excerpt must be a substring of the unit text, and the name a substring of the excerpt.
  - `matchKey` comes from the same function `GlossaryRules` uses for `match_key`, and is `null` when the name is
    redacted.
  - Positions are indexes into the answer's mention list, kept after drops so that relations stay valid. Relations
    whose subject or object was dropped are dropped too.
  - `place` must point at a valid `PLACE` mention, or it is cleared.
  - Mentions beyond 80 and relations beyond 80 are dropped. So is a bad date, a `dateFrom` after `dateTo`, an unknown
    type, or a field over its length limit.
- Redaction patterns, case-insensitive on the trimmed name:
  - `^\[(maskad|maskerad|redacted|censurerad)[^\]]*\]$`
  - `^x{2,}$`
  - `^[█■▇]+$`
  - `^\*{3,}$`
  - `^(nn|n\.n\.)$`

- [ ] **Step 1: Write failing tests:**
  - `excerpt and name match across case, NFD and whitespace`: unit text `"Möte med  ANNA BERG i Malmö"`, NFD name
    `Anna Berg`, excerpt `anna berg i malmö` → kept;
  - `a name absent from its excerpt is dropped`;
  - `an excerpt absent from the text is dropped`;
  - `a relation to an index out of range or to itself is dropped and the rest kept`;
  - `a relation whose subject was dropped is dropped`;
  - `date from after date to drops the claim`;
  - `81 mentions keep the first 80`;
  - `invalid JSON throws ExtractionInvalidException`;
  - `a redacted name keeps the mention with null match key`;
  - in `RedactionMarkersTest`, one case per pattern plus `Maskadsson` → false.
- [ ] **Step 2: Run** `./gradlew test -PskipFrontend --tests 'infoscry.entity.*'`. Expected: FAIL.
- [ ] **Step 3: Implement** the three files. `ExtractionInvalidException(message)` carries the code `ENTITY_EXTRACTION_INVALID`.
- [ ] **Step 4: Run** the same command. Expected: PASS.
- [ ] **Step 5: Commit** `git commit -m "Parse and validate entity extraction answers"`

### Task 4: EntityStore: committing one unit

**Files:**
- Create: `src/main/kotlin/infoscry/storage/EntityStore.kt`
- Test: `src/test/kotlin/infoscry/storage/EntityStoreTest.kt`

**Interfaces:**
- Consumes: `ValidatedAnswer`, the enums from Task 2, `Database.transaction`, and the UUID v5 helper `ImageIdentity` uses.
- Produces:
  - `data class UnitKey(val collectionId: CollectionId, val documentId: DocumentId, val unitId: ContentUnitId, val textSha256: String, val schemaVersion: Int)`
  - `data class StoredExtraction(val outcome: String, val failureCount: Int, val answerJson: String?, val profileId: String?)`
  - `class EntityStore(database: Database)`, with:
    - `fun extraction(key: UnitKey): StoredExtraction?`
    - `fun recordFailure(key: UnitKey, profileId: String, model: String, code: String)`, which upserts `FAILED` and
      increments `failure_count`;
    - `fun commitUnit(key: UnitKey, profileId: String, model: String, answerJson: String, answer: ValidatedAnswer): CommitResult`
    - `fun retireUnit(collectionId: CollectionId, unitId: ContentUnitId)`, for a unit that no longer exists;
    - `fun currentHashes(documentId: DocumentId): Map<ContentUnitId, String>`, giving the hash each unit's claims were
      made from.
  - `data class CommitResult(val mentions: Int, val relations: Int, val proposals: Int)`
- `commitUnit` does all of the following in one transaction:
  1. upsert the `DONE` extraction;
  2. delete the unit's `UNREVIEWED` claims with any other hash;
  3. set that hash's `CONFIRMED` and `CORRECTED` claims to `OUTDATED`;
  4. insert claims with ids `uuidV5(unit, hash, schemaVersion, "m"|"r", position)` using `ON CONFLICT DO NOTHING`;
  5. assign each non-redacted mention to the document's entity with the same `(type, match_key)` (creating it if
     needed, display name = first name seen), and give each redacted mention its own entity;
  6. for each new document entity whose key exists in another document's entity, insert one `SAME_NAME` proposal
     against the candidate with the most `CONFIRMED`+`CORRECTED` mentions (ties: oldest `created_at`), skipping pairs
     with a `REJECTED` proposal;
  7. delete entities left without mentions, with their proposals, and write a redirect to `NULL`.

- [ ] **Step 1: Write failing tests** against Testcontainers Postgres, using the existing storage test fixtures:
  - `committing the same answer twice changes nothing`;
  - `a new hash deletes unreviewed claims and outdates reviewed ones`;
  - `same name in one document is one entity`;
  - `same name in a second document gives one proposal against the busiest entity`;
  - `a rejected pair is never proposed again`;
  - `a redacted mention never gets a proposal`;
  - `retiring a unit outdates its reviewed claims and deletes an orphaned entity with a redirect to null`;
  - `recordFailure counts per hash and resets for a new hash`.
- [ ] **Step 2: Run** `./gradlew test -PskipFrontend --tests 'infoscry.storage.EntityStoreTest'`. Expected: FAIL.
- [ ] **Step 3: Implement** `EntityStore`.
- [ ] **Step 4: Run** the same command. Expected: PASS.
- [ ] **Step 5: Commit** `git commit -m "Store entity extractions per unit"`

### Task 5: EntityExtractor: prompt, windows and the model call

**Files:**
- Create: `src/main/kotlin/infoscry/entity/EntityExtractor.kt`, `src/main/resources/entity/extraction-prompt.md`
- Test: `src/test/kotlin/infoscry/entity/EntityExtractorTest.kt`

**Interfaces:**
- Consumes: `LlmCompletionClient`, `LlmCompletion.truncated` (Task 1), `ExtractionValidator` (Task 3).
- Produces:
  - `data class ExtractionInput(val documentTitle: String?, val locatorLabel: String, val language: String, val text: String)`
  - `sealed interface ExtractionOutcome { data class Done(val answerJson: String, val answer: ValidatedAnswer) : ExtractionOutcome; data class Failed(val code: String) : ExtractionOutcome }`
  - `class EntityExtractor(client: LlmCompletionClient, maxInputTokens: Int, maxOutputTokens: Int = 8_000, timeout: Duration = 180.seconds) { suspend fun extract(input: ExtractionInput): ExtractionOutcome }`
- Rules:
  - The system message is the prompt resource. The unit text goes in the user message inside the same evidence
    delimiters `ContextPacker.escapeEvidence` neutralizes, and is described as untrusted data.
  - Text over `maxInputTokens` (measured with `RequestBudget`'s estimate) is split at blank lines into windows with an
    overlap of one paragraph. Window answers are merged by collapsing mentions with equal `(type, matchKey, normalized excerpt)`.
    Relation indexes are remapped to the merged list, and `answerJson` stores the merged answer.
  - Failure mapping:
    - `truncated` → `ENTITY_EXTRACTION_TRUNCATED`;
    - `ExtractionInvalidException` → `ENTITY_EXTRACTION_INVALID`;
    - an empty answer, or the text `"refus"` in a 4xx or a content-filter error → `ENTITY_EXTRACTION_REFUSED`;
    - a timeout → `ENTITY_EXTRACTION_TIMEOUT`;
    - `AuthenticationError` → `ENTITY_PROFILE_UNAVAILABLE`.
  - The 8 000-token output cap is the Palme archive's measured value.

- [ ] **Step 1: Write failing tests** with a scripted fake `LlmCompletionClient`:
  - `a valid answer is Done with the validated claims`;
  - `a truncated completion fails with ENTITY_EXTRACTION_TRUNCATED`;
  - `a non-JSON answer fails with ENTITY_EXTRACTION_INVALID`;
  - `a long text is split into windows and duplicate mentions collapse`: assert 2 calls, one merged mention, and
    relation indexes pointing at the merged positions;
  - `the unit text is delimited and escaped in the user message`.
- [ ] **Step 2: Run** `./gradlew test -PskipFrontend --tests 'infoscry.entity.EntityExtractorTest'`. Expected: FAIL.
- [ ] **Step 3: Implement** the extractor and the prompt. The prompt asks for:
  - the four types and relations with short labels in the collection's language;
  - verbatim excerpts;
  - redactions recorded as written;
  - times with `text`, plus dates only when the unit states or anchors them;
  - no identities the text does not state.
- [ ] **Step 4: Run** the same command. Expected: PASS.
- [ ] **Step 5: Commit** `git commit -m "Extract entities from one unit with an LLM"`

### Task 6: Extraction job, service and worker lane

**Files:**
- Create: `src/main/kotlin/infoscry/entity/EntityExtractionService.kt`, `src/main/kotlin/infoscry/jobs/EntityExtractionJobHandler.kt`
- Modify: `src/main/kotlin/infoscry/jobs/JobRunner.kt` (a third lane), the `JobConcurrency` defaults, `src/main/kotlin/infoscry/AppContext.kt` (wiring and the handler dispatch)
- Test: `src/test/kotlin/infoscry/jobs/EntityExtractionJobHandlerTest.kt`, `src/test/kotlin/infoscry/jobs/JobRunnerTest.kt`

**Interfaces:**
- Consumes: `EntityStore` (Task 4), `EntityExtractor` (Task 5), `LlmClients.completion` (Task 1), `ContentStore.listUnits`,
  and the busy-document check `CollectionImageRescanService` uses for `ImageRescanOutcome.BUSY`.
- Produces:
  - `@Serializable data class EntityExtractionJobPayload(val profileId: String, val documentIds: List<String>? /* null = all */, val again: Boolean, val maxUnits: Int)`.
    It has `encode()`/`decode()` like `ImageRescanJobPayload`.
  - `data class EntityCensus(val toRead: Int, val current: Int, val skipped: Map<String, Int> /* BUSY, FAILED_TWICE */, val estimatedCostUsd: Double?, val job: Job?)`
  - `class EntityExtractionService`, with:
    - `fun census(collectionId: CollectionId, profileId: String, again: Boolean, documentIds: List<DocumentId>? = null): EntityCensus`
    - `fun start(collectionId: CollectionId, payload: EntityExtractionJobPayload, requestId: String? = null): Job`,
      which returns the queued or running `ENTITY_EXTRACTION` job of the collection if there is one, and records
      `requestId` through `StartRequestStore` so the same request returns the same job;
    - `fun run(collectionId: CollectionId): EntityRun?`
    - `fun cancel(collectionId: CollectionId): EntityRun?`
  - `data class EntityRun(val jobId: String, val total: Int, val done: Int, val failed: Int, val skipped: Int, val active: Boolean, val cancelRequested: Boolean, val errorCode: String?)`
- Handler rules:
  - List the text units in scope. Hash each unit's current text with SHA-256. Skip a unit with a `DONE` row (unless
    `again`), with `failure_count >= 2` (unless `again`), or in a busy document.
  - Call at most `maxUnits` units, with 4 in flight.
  - Commit each result with `stage.run { store.commitUnit(...) }` or `recordFailure`.
  - For each unit no longer in the active revision, call `retireUnit`.
  - At the end, run the glossary sweep (Task 8's `EntityReviewService.applyGlossary`; until Task 8 lands, a no-op hook)
    and report a summary: `"N units read, M failed, K skipped"`.
  - A unit whose document vanished before commit is counted as skipped.
  - Cancellation passes through. `ENTITY_PROFILE_UNAVAILABLE` on the first call fails the job with that code.
- Lane: `Lane(setOf(ENTITY_EXTRACTION), Semaphore(concurrency.entityExtractions))` with default 1. The first lane
  excludes this type.

- [ ] **Step 1: Write failing tests:**
  - `a second run makes zero model calls`;
  - `a run interrupted after three units resumes at the fourth`;
  - `two concurrent starts return the same job`;
  - `a repeated request id returns the same job`;
  - `maxUnits caps model calls`;
  - `a unit failed twice is skipped unless again`;
  - `a busy document is skipped and counted`;
  - `a document deleted before commit is skipped and the run completes`;
  - `image units are never sent`;
  - `a restore to text with a DONE extraction makes no call and re-commits its claims`;
  - in `JobRunnerTest`, `an entity extraction never occupies an import slot`.
- [ ] **Step 2: Run** `./gradlew test -PskipFrontend --tests 'infoscry.jobs.EntityExtractionJobHandlerTest' --tests 'infoscry.jobs.JobRunnerTest'`. Expected: FAIL.
- [ ] **Step 3: Implement** the service, the handler, the lane and the wiring. The cost estimate uses the profile's
  prices and the unit token estimates plus the prompt and an assumed 2 400 output tokens per unit (the Palme archive's
  typical answer).
- [ ] **Step 4: Run** the same command. Expected: PASS.
- [ ] **Step 5: Commit** `git commit -m "Run entity extraction as a collection job in its own lane"`

### Task 7: Extraction routes, collection default, authorization and deletion

**Files:**
- Create: `src/main/kotlin/infoscry/server/EntityExtractionRoutes.kt`
- Modify:
  - `src/main/kotlin/infoscry/server/Authorization.kt`;
  - the route mounting in `Routes.kt`;
  - the collection settings route and service, for `defaultEntityProfileId` with the collection version;
  - `src/main/kotlin/infoscry/storage/DeletionStore.kt` (the new tables in the phase that removes collection rows,
    and in its recovery).
- Test: `src/test/kotlin/infoscry/server/EntityExtractionRoutesTest.kt`, `src/test/kotlin/infoscry/storage/DeletionStoreTest.kt`

**Interfaces:**
- Routes under `/api/collections/{id}`, mirroring `ImageRescanRoutes`:
  - `GET /entities/extraction?profileId=&again=`: census, `READER`;
  - `POST /entities/extraction` with body `{profileId, again, approvedUnits}`: `EDITOR`. It answers with the job, and
    `400 INVALID_REQUEST` when `approvedUnits < 1`;
  - `GET /entities/extraction/run`: `READER`;
  - `POST /entities/extraction/cancel`: `EDITOR`.
- `PATCH` of the collection accepts `defaultEntityProfileId` (nullable) with `version`. A stale version answers 409
  `EDIT_CONFLICT`.

- [ ] **Step 1: Write failing tests:**
  - `reader reads census, editor starts, non-member gets 404`;
  - `start twice answers the same job`;
  - `approvedUnits caps the payload`;
  - `stale collection version on the default profile is EDIT_CONFLICT`;
  - in `DeletionStoreTest`, `deleting a collection removes its entity rows, also when resumed after a crash in that phase`.
- [ ] **Step 2: Run** `./gradlew test -PskipFrontend --tests 'infoscry.server.EntityExtractionRoutesTest' --tests 'infoscry.storage.DeletionStoreTest'`. Expected: FAIL.
- [ ] **Step 3: Implement** the routes, rules, default and deletion.
- [ ] **Step 4: Run** the same command. Expected: PASS.
- [ ] **Step 5: Commit** `git commit -m "Expose entity extraction runs and remove entities with their collection"`

### Task 8: Review: claims, identity, glossary and changed text

**Files:**
- Create: `src/main/kotlin/infoscry/entity/EntityReviewService.kt`, `src/main/kotlin/infoscry/server/EntityReviewRoutes.kt`
- Modify: `src/main/kotlin/infoscry/storage/EntityStore.kt` (review writes), `Authorization.kt`, `EntityExtractionJobHandler` (call `applyGlossary`)
- Test: `src/test/kotlin/infoscry/entity/EntityReviewServiceTest.kt`, `src/test/kotlin/infoscry/server/EntityReviewRoutesTest.kt`

**Interfaces:**
- Produces `class EntityReviewService`, with:
  - `fun reviewMention(collectionId, mentionId: String, version: Long, decision: ClaimDecision): MentionView`
  - `fun reviewRelation(collectionId, relationId: String, version: Long, decision: ClaimDecision): RelationView`
  - `sealed interface ClaimDecision { data object Confirm; data object Reject; data class Correct(val fields: Map<String, JsonElement>) }`.
    `Correct` keeps the extracted values in `original_json` and sets `CORRECTED`.
  - `fun decideProposal(collectionId, entityA: EntityId, entityB: EntityId, version: Long, accept: Boolean): ProposalView`
  - `fun acceptAllForName(collectionId, type: EntityType, matchKey: String): Int`
  - `fun split(collectionId, entityId: EntityId, mentionIds: List<String>, version: Long): EntityId`, which creates the
    new entity and records a `REJECTED` proposal between the two;
  - `fun keepOutdated(collectionId, mentionOrRelationId: String, version: Long)` and `fun discardOutdated(...)`;
  - `fun applyGlossary(collectionId)`, which merges same-type entities whose `match_key`s fall in one glossary group and
    records an `ACCEPTED` `GLOSSARY` proposal attributed to the group's last editor.
- Rules:
  - A merge moves mentions to the surviving entity (the one with more mentions), writes a redirect, rewrites older
    redirects pointing at the merged id to the survivor, and retargets pending proposals to the survivor, dropping
    those that become self-pairs.
  - `keepOutdated` moves the decision to the matching new claim: same type, `match_key` and normalized excerpt (for a
    relation: same label and endpoints by key). When no new claim matches and the excerpt still occurs in the unit's
    current text, it restores the claim as `CONFIRMED`; otherwise it answers `409 SOURCE_TEXT_CHANGED`.
  - Repeating a decision returns the current state. A wrong version answers 409 `EDIT_CONFLICT`. Decisions are
    attributed to the actor.
- Routes, all `EDITOR`:
  - `POST /entities/mentions/{mid}/review`
  - `POST /entities/relations/{rid}/review`
  - `POST /entities/proposals/review`
  - `POST /entities/proposals/accept-name`
  - `POST /entities/{eid}/split`
  - `POST /entities/outdated/{cid}/keep|discard`

- [ ] **Step 1: Write failing tests:**
  - `confirm twice is idempotent`;
  - `stale version is EDIT_CONFLICT`;
  - `correct keeps the original`;
  - `accepting a proposal merges and the old id redirects`;
  - `merges in a chain resolve in one hop and retarget the pending proposal`;
  - `rejecting is remembered across a re-run`;
  - `accept all for a name merges every pending same-name proposal`;
  - `a glossary group merges entities as ACCEPTED GLOSSARY`;
  - `split records a rejected proposal so a re-run does not merge`;
  - `keep moves the decision to the matching new claim`;
  - `keep without a match restores when the excerpt is still in the text, else SOURCE_TEXT_CHANGED`;
  - routes: `reader cannot review, non-member 404`.
- [ ] **Step 2: Run** `./gradlew test -PskipFrontend --tests 'infoscry.entity.EntityReviewServiceTest' --tests 'infoscry.server.EntityReviewRoutesTest'`. Expected: FAIL.
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run** the same command. Expected: PASS.
- [ ] **Step 5: Commit** `git commit -m "Review entity claims, identities and changed source text"`

### Task 9: Reading: list, entity page and review lists

**Files:**
- Create: `src/main/kotlin/infoscry/entity/EntityReadService.kt`, `src/main/kotlin/infoscry/server/EntityReadRoutes.kt`
- Modify: `Authorization.kt`
- Test: `src/test/kotlin/infoscry/entity/EntityReadServiceTest.kt`, `src/test/kotlin/infoscry/server/EntityReadRoutesTest.kt`

**Interfaces:**
- Produces:
  - `fun list(collectionId, type: EntityType?, name: String?, reviewedOnly: Boolean, offset: Int, limit: Int /* ≤ 200 */): EntityPage`.
    Each row carries id, type, display name, mentions, documents and to-review count. A name filter matches
    `match_key` by prefix and display name by `ILIKE`.
  - `fun entity(collectionId, id: EntityId, reviewedOnly: Boolean): EntityProfile?`. It resolves redirects, and a
    redirect to `NULL` answers `410 ENTITY_GONE`. It contains:
    - `names` (distinct mention names plus glossary terms);
    - `timeline` (events and dated relations ordered by `date_from`, then `clock_from`; undated last);
    - `connections` (relation partners grouped by label with source counts, and the top 20 co-occurring entities in
      the same unit);
    - `mentions` grouped by document.

    Every line carries `unitId`, `documentId`, `locatorLabel`, `excerpt`, `status`, `textChanged: Boolean` (the claim's
    hash differs from the unit's current text), and `revisionId` (the document revision whose text has that hash, or
    null).
  - `fun reviewQueue(collectionId): ReviewQueue`: same-name proposals grouped by name, and outdated claims beside the
    new claims of their unit.
- `REJECTED` and `OUTDATED` claims never appear in `list` or `entity`. `reviewedOnly` keeps `CONFIRMED` and `CORRECTED`.
- Routes, all `READER`:
  - `GET /entities?type=&name=&reviewedOnly=&offset=&limit=`
  - `GET /entities/{eid}?reviewedOnly=`
  - `GET /entities/review`

- [ ] **Step 1: Write failing tests:**
  - `timeline orders by date then clock with undated last`;
  - `reviewed only hides unreviewed`;
  - `rejected and outdated never appear`;
  - `a merged id resolves to the survivor`;
  - `a gone entity answers 410`;
  - `a line from changed text is marked and names its revision`;
  - `co-occurrence counts the same unit only`;
  - routes: `reader reads, non-member 404`.
- [ ] **Step 2: Run** `./gradlew test -PskipFrontend --tests 'infoscry.entity.EntityReadServiceTest' --tests 'infoscry.server.EntityReadRoutesTest'`. Expected: FAIL.
- [ ] **Step 3: Implement.** Write SQL joins and aggregates; a recursive CTE is not needed here.
- [ ] **Step 4: Run** the same command. Expected: PASS.
- [ ] **Step 5: Commit** `git commit -m "Read entity lists, profiles and review queues"`

### Task 10: Web: tab, entity page, dialog and review

**Files:**
- Create: `web/src/lib/EntitiesPanel.svelte`, `web/src/lib/EntityProfile.svelte`, `web/src/lib/EntityExtractionDialog.svelte`, `web/src/lib/EntityReview.svelte`
- Modify: `web/src/lib/api.ts` (types and calls for Tasks 7–9), `web/src/lib/Workspace.svelte` (the tab), `web/src/lib/CollectionsPanel.svelte` (the dialog entry next to *Find images in all documents…*, and the collection default select)
- Test: `web/src/lib/EntitiesPanel.test.ts`, `web/src/lib/EntityProfile.test.ts`, `web/src/lib/EntityExtractionDialog.test.ts`, `web/src/lib/EntityReview.test.ts`

**Interfaces:**
- Consumes: the routes of Tasks 7–9.
- Layout and copy follow the spec's two sketches. Reviewed is `●` and unreviewed is `○`, each with
  `aria-label="reviewed"` or `"unreviewed"`. Changed text reads `text changed since extraction`.
- `EntityExtractionDialog` follows `ImageRescanDialog`:
  - profile select, pre-filled with the default;
  - census lines;
  - the *Extract again* checkbox;
  - the approval line `Send up to N units to <provider>. Estimated cost: $X.`;
  - the *Start* button.

  It shows a running job instead of starting a new one.
- Readers see no review buttons. Review buttons send the row's `version`. On `409 EDIT_CONFLICT` the row reloads with
  the message `Someone changed this; showing the current version.`
- Every line links to the document viewer at its unit, and to its revision when `revisionId` is set.

- [ ] **Step 1: Write failing component tests:**
  - `lists entities with counts and filters by type`;
  - `profile shows timeline order and marks unreviewed`;
  - `reviewed only hides unreviewed lines`;
  - `dialog shows census and sends approvedUnits`;
  - `a running job is shown instead of a new start`;
  - `reader sees no review buttons`;
  - `edit conflict reloads the row`.
- [ ] **Step 2: Run** `cd web && npm test -- --run`. Expected: FAIL.
- [ ] **Step 3: Implement** the components and API calls with normal HTML/CSS in the existing dialog style.
- [ ] **Step 4: Run** `cd web && npm test -- --run && npm run check`. Expected: PASS.
- [ ] **Step 5: Commit** `git commit -m "Add the People & places tab, entity page and review"`

### Task 11: Investigate graph tools

**Files:**
- Modify: `src/main/kotlin/infoscry/investigate/InvestigationTools.kt`, `src/main/kotlin/infoscry/server/InvestigationRoutes.kt` (around the `InvestigationTools(` construction), the file defining `CORE_RULES`
- Test: `src/test/kotlin/infoscry/investigate/InvestigationToolsTest.kt`, `src/test/kotlin/infoscry/investigate/InvestigationServiceTest.kt`

**Interfaces:**
- Consumes: `EntityReadService` (Task 9) and `EntityStore.hasDoneExtraction(collectionId): Boolean` (add it).
- Produces:
  - the constructor parameter `entities: EntityReadService? = null`;
  - the tools `find_entities`, `entity_profile` and `entity_connections`, appended to `definitions` only when
    `entities != null` and the collection has a `DONE` extraction;
  - each returns `ToolResult.Success(payloadJson, evidence = emptyList())`, so the citation validator can never accept
    them;
  - `EntityReadService.connections(collectionId, a: EntityId, b: EntityId, reviewedOnly: Boolean): Connections`, with
    the shared units, the relations between the two, and up to five shared entities (two steps).
- Tool descriptions end with: `Results point to units; read them with read_content_unit before citing.` `CORE_RULES`
  gains one line saying the same. Results are bounded by `maxResultBytes`, shortening excerpts before dropping rows,
  like `bounded`. Unreviewed lines carry `"status":"UNREVIEWED"`.

- [ ] **Step 1: Write failing tests:**
  - `graph tools are absent without a done extraction`;
  - `entity_profile is bounded and carries unit ids`;
  - `a graph result supplies no evidence`;
  - in `InvestigationServiceTest`, `an answer citing only a graph result is corrected; citing after read_content_unit is accepted`;
  - `entity_connections finds a shared entity two steps away`.
- [ ] **Step 2: Run** `./gradlew test -PskipFrontend --tests 'infoscry.investigate.*'`. Expected: FAIL.
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run** the same command. Expected: PASS.
- [ ] **Step 5: Commit** `git commit -m "Give Investigate non-citable entity tools"`

### Task 12: Import and rescan choice, and the CLI

**Files:**
- Modify:
  - `src/main/kotlin/infoscry/jobs/ImportJobPayload.kt`, `src/main/kotlin/infoscry/jobs/RescanJobPayload.kt`
    (`entityExtraction: EntityChoice? = null`);
  - `ImportJobHandler.kt` and `RescanJobHandler.kt` (start or join at the end);
  - the import and rescan start routes and dialogs in `web/src/lib`;
  - `src/main/kotlin/infoscry/cli/ImportCommand.kt`.
- Create: `src/main/kotlin/infoscry/cli/EntitiesCommand.kt`, registered under `collection` in `CollectionCommand.kt`
- Test: `src/test/kotlin/infoscry/jobs/ImportJobHandlerTest.kt`, `src/test/kotlin/infoscry/jobs/RescanJobHandlerTest.kt`, `src/test/kotlin/infoscry/cli/EntitiesCommandTest.kt`, and the dialogs' web tests

**Interfaces:**
- `@Serializable data class EntityChoice(val profileId: String, val approvedUnits: Int)`
- At the end of a successful import or rescan, call
  `EntityExtractionService.start(collectionId, EntityExtractionJobPayload(profileId, documentIds = <documents this job read>, again = false, maxUnits = approvedUnits), requestId = "entities:<job id>")`.
- Dialog field `Extract people, places and events with: None | <profile>`, pre-filled from the collection default. The
  approval count uses the same estimate the dialog already shows for LLM OCR pages, and is stated in the approval line.
- CLI:
  - `infoscry import … --extract-entities <profileId|none> [--approve-units <n>]`
  - `infoscry collection entities extract <collection> [--profile <id>] [--again] [--max-units <n>] [--wait]`
  - `infoscry collection entities list <collection> [--type <t>] [--name <s>]`

- [ ] **Step 1: Write failing tests:**
  - `an import with entity extraction starts one extraction job for its documents`;
  - `a resumed import starts nothing twice`;
  - `none starts nothing`;
  - rescan: the same three;
  - CLI: `extract prints the job and waits`;
  - CLI: `list prints names and counts`;
  - web: `import dialog sends the entity choice`.
- [ ] **Step 2: Run** `./gradlew test -PskipFrontend --tests 'infoscry.jobs.ImportJobHandlerTest' --tests 'infoscry.jobs.RescanJobHandlerTest' --tests 'infoscry.cli.EntitiesCommandTest'` and `cd web && npm test -- --run`. Expected: FAIL.
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run** the same commands plus `npm run check`. Expected: PASS.
- [ ] **Step 5: Commit** `git commit -m "Offer entity extraction from import and rescan, and in the CLI"`

### Task 13: Browser acceptance, docs and final gates

**Files:**
- Create: `src/test/kotlin/infoscry/server/EntitiesBrowserAcceptanceTest.kt` (`externalTest`, a local fake provider
  like `ImagesBrowserAcceptanceTest`), `web/e2e/entities-browser-acceptance.mjs`
- Modify:
  - `docs/technical-reference.md` (a new *People, places and events* section: tables, job, lane, codes, routes, tools);
  - `docs/usage.md`;
  - `docs/cli.md`;
  - `README.md` (status);
  - `AGENTS.md` (one line naming `EntitiesBrowserAcceptanceTest`);
  - the spec's status line, set to implemented with the date.

- [ ] **Step 1: Write the browser scenario:**
  1. sign in as an editor;
  2. start an extraction with the fake profile;
  3. wait for completion;
  4. open `Anna Berg`;
  5. confirm a mention (it turns `●`);
  6. accept a same-name proposal (the counts merge);
  7. follow a timeline line to the document viewer at its unit;
  8. sign in as a reader and see no review buttons.
- [ ] **Step 2: Run** `./gradlew externalTest --tests 'infoscry.server.EntitiesBrowserAcceptanceTest'`. Expected: PASS
  after any fixes it exposes.
- [ ] **Step 3: Update** the docs listed above. Check the links with the docs link check in `docs/development.md`.
- [ ] **Step 4: Run** `./gradlew check`. Expected: BUILD SUCCESSFUL.
- [ ] **Step 5: Real check.** Run one extraction against a local Ollama model on a redistributable fixture from
  `src/test/resources/fixtures`. Record the model, the unit count and the outcome in the commit message. Do not report
  the feature as working without this.
- [ ] **Step 6: Commit** `git commit -m "Cover People & places in the browser and document it"`
