# People, places and events

Status: approved by the owner on 2026-12-06; core types implemented 2026-12-06. Phase 2 is documented in the [collection ontology design](2026-12-11-collection-ontology-design.md). Builder's calls are
recorded in the [technical reference](../technical-reference.md#people-places-and-events).

## Goal

Search, Ask and Investigate find text. They do not keep track of *who* and *what* a collection is about. This
feature extracts the people, organizations, places and events that each unit of text names, with the relations
between them, as claims that point at their source. People can then:

1. **Find connections across documents.** See where a person, a place and an event meet, and who appears with whom,
   in every document of a collection.
2. **Investigate faster and more precisely.** Investigate gets tools that consult these claims to find the right
   units before reading them.
3. **Read a profile.** One page per person (and per organization, place or event) lists every mention, every
   relation and a timeline, each line linked to its source.

The idea comes from the ontology in the owner's Palme archive project, which was built for one question (the night of
the murder) with a hand-written schema and Neo4j. InfoScry needs the same discipline (sourced claims, review that
survives re-extraction, the model never treating the graph as evidence) in a form that fits any collection.

## Decisions

| Question | Decision |
|---|---|
| Where the graph lives | PostgreSQL, in tables beside the content units. No Neo4j and no second store (owner, 2026-12-06) |
| What is extracted | A fixed core first: person, organization, place, event, and free-text relations. Per-collection extension types come in a second phase (owner: "B, with A first") |
| When it runs | A collection-wide job, plus a choice in the import and rescan dialogs that runs the same job for the documents just read (owner: approach 3 below) |
| What a claim is | A mention or a relation found in one unit, with a verbatim excerpt and a review status. Never evidence by itself |
| Identity across documents | A claim reviewers accept or reject. Mentions are never merged silently; glossary groups count as accepted |
| Reports and export | Deferred (owner, 2026-12-06). The in-app profile page is in scope because review happens there |

### Approaches considered

**Where the graph lives**

1. **PostgreSQL (chosen).** The questions this feature asks are one or two steps deep (which documents name both X
   and Y, who appears at the same place), which are ordinary joins and, for a few steps more, recursive CTEs. The size
   per collection (tens of thousands of entities, hundreds of thousands of claims) is small for PostgreSQL. Authorization,
   attribution, collection deletion, recovery and idempotence all work as they do today.
2. **Neo4j as the authoritative store.** Better for deep path queries and graph algorithms, but a second authoritative
   database breaks "PostgreSQL owns authoritative state", forces authorization and deletion to be built twice, and needs
   its own backup of review decisions (the Palme archive needed exactly that).
3. **Neo4j as a rebuildable read-only copy of the PostgreSQL tables.** Possible later if deep paths or graph
   algorithms become important. The data model below does not need to change for it. Not built now.

**What is extracted**

1. **A fixed general core.** Works on every collection with nothing to configure. Domain values (a height, an amount,
   a registration number) stay free text and cannot be compared.
2. **The core plus per-collection extensions (chosen, core first).** Editors add types and properties that are sent to
   the extraction. Precision where a collection needs it.
3. **A schema written per collection, as in the Palme archive.** The most precise, but nothing happens until someone
   writes a schema.

**When it runs**

1. **A collection-wide job only.** Cost under control and imports stay fast, but the graph lags behind new documents.
2. **A step in import and rescan only.** Always current, but every import costs model calls, and the claims become tied
   to revision publication, so a Restore could carry reviewed claims back and forth.
3. **Both (chosen).** The job is the engine. The import and rescan dialogs offer to run it for the documents they read.

## Goals, non-goals and anti-goals

**Goals**

- Every text unit of a collection can be read once by a chosen LLM profile, and its mentions and relations are stored
  with excerpt and source.
- A unit whose text has not changed is never sent again for the same extraction schema. An interrupted or repeated run
  converges without repeating committed work.
- Reviewers confirm, correct or reject claims and identity proposals. Their decisions survive later runs.
- Investigate can list entities, read a profile and find connections, then reads the units before citing them.

**Non-goals (this design)**

- Reports and export (PDF, Word, Markdown).
- Automatic contradictions. They need comparable values, which come with the extensions in phase 2.
- A network diagram. The profile lists connections. A drawing can come later.
- Extraction from image units. Their text is a caption plus page context that the page's own unit already covers.
  Image tagging (its own spec) names what pictures show.
- Ask changes. Ask keeps answering from one search.
- Adding claims by hand. Reviewers confirm, correct and reject. Adding a mention or relation by hand can come later.

**Anti-goals (a failure even if it works technically)**

- **The graph used as evidence.** A claim points at where something is said. Investigate must read the unit before a
  citation, and the UI always shows the excerpt with a link to its source.
- **Invented identities.** Two mentions become the same entity only by the rules in *Identity* below. The model never
  links a person to an identity the text does not state.
- **Lost review.** A re-extraction, a rescan, a correction run or a Restore never discards a reviewer's decision.
- **Runaway cost.** A run never sends more units than the person approved in its dialog, and nothing is sent again for
  unchanged text.
- **Redactions revealed.** A redaction marker (`[MASKAD]`, `XXX`, a blacked-out field read as `█`) never becomes an
  entity name, and two redacted mentions are never proposed as the same entity.

## Model

### Core types

| Type | Meaning | Extra fields |
|---|---|---|
| `PERSON` | A named or clearly described individual | role or description as written (optional) |
| `ORGANIZATION` | A company, authority, association, unit | as above |
| `PLACE` | A named location: address, building, town, country | as above |
| `EVENT` | Something that happened at a time: a meeting, a call, a shooting, a payment | time (below), place (optional link to a `PLACE` mention in the same unit), participants (relations) |

A **relation** links two mentions in the same unit with a short free-text label in the collection's language
("employed by", "met", "lives at", "called"), at most 60 characters, plus an optional time.

### Time

An event or a relation can carry a time:

- `time_text`: the words as written ("shortly after 23.20", "in the spring of 1985"), required when a time is given;
- `date_from` and `date_to`: ISO dates bounding the window, with `precision` `DAY`, `MONTH`, `YEAR` or `UNKNOWN`;
- `clock_from` and `clock_to`: `HH:MM`, optional.

A relative time ("the day after") is resolved only when the same unit gives its anchor. Otherwise the dates stay
empty, the text is kept, and the line is listed at the end of the timeline under "date unknown".

### Tables

All tables carry `collection_id` and are deleted with their collection. Rows that point at a document are deleted with
it. Exact columns, indexes and constraints are left to the builder within these rules.

- **`entity_extractions`**: the model's raw answer per unit. The key is `(unit_id, text_sha256, schema_version)`, plus
  `profile_id`, the model name, `outcome` (`DONE` or `FAILED`), `error_code`, `answer_json` (for `DONE`), and
  `failure_count`. `text_sha256` is the SHA-256 of the unit's text as the extraction read it. A `DONE` row is reused
  with no model call whenever the same text is extracted under the same schema version, whatever the profile. Only an
  explicit *Extract again* in the dialog replaces it. Parsing the answer into claims is a separate step that can run
  again without a model call.
- **`entity_mentions`**: one row per mention. Columns: `id`, `document_id`, `unit_id`, `text_sha256`, `type`, `name`
  as written (NFC), `match_key` (the name under the index analyzer, as the glossary computes it), `description`,
  `excerpt`, the time fields for an event, `place_mention_id` for an event, `entity_id`, `status` and the review fields.
- **`entity_relations`**: one row per relation. Columns: `id`, `unit_id`, `text_sha256`, `subject_mention_id`,
  `object_mention_id`, `label`, the time fields, `excerpt`, `status` and the review fields.
- **`entities`**: one row per entity. Columns: `id`, `type`, `display_name`, and the creation and attribution fields.
  An entity is what a profile shows. Its mentions are the rows with its `entity_id`.
- **`entity_identity_proposals`**: a proposal that two entities are the same. Columns: the two entity ids (stored in a
  canonical order), `reason` (`SAME_NAME`, `GLOSSARY`), `status` (`PROPOSED`, `ACCEPTED`, `REJECTED`) and attribution.
- **`collections.default_entity_profile_id`**: nullable, changed with the collection's version (409 `EDIT_CONFLICT`
  when stale). It pre-fills the dialogs.

Ids are stable. A mention's id is a UUID v5 over unit, text hash, schema version and its position in the answer, so
parsing the same answer twice gives the same rows.

### Identity

- **Within one document**, mentions of the same type with the same `match_key` belong to one entity automatically.
  The same name in the same document is almost always the same referent.
- **Across documents**, each document's entity starts separate. When it shares type and `match_key` with an existing
  entity, one `SAME_NAME` proposal is created against a single candidate: the existing entity with that key and the
  most reviewed mentions. A name in 200 documents gives at most 199 proposals, never all pairs. The review list
  groups proposals by name, with **Accept all for this name** beside the per-proposal decisions. Accepting it merges the two into one entity: the mentions move to the surviving id,
  and a redirect row keeps the old id resolving for links and Investigate history. Rejecting it is remembered, so the
  same pair is never proposed again.
- **Glossary groups count as accepted.** When the names of two entities of the same type fall in one glossary group,
  the proposal is created as `ACCEPTED` with reason `GLOSSARY` and its attribution is the glossary edit. Removing the
  group does not split entities that were already merged. A reviewer can split them (below).
- **Splitting.** A reviewer can move mentions out of an entity into a new one. That records a `REJECTED` proposal
  between the two, so a later run does not merge them again.
- **Redaction markers** never get a `match_key`-based proposal. Each redacted mention is its own entity.

*Builder's call:* merge as a move of mentions with a redirect, rather than an equivalence class computed at query
time. Profiles, counts and Investigate then read one id, and an undo is a split.

### Review status

Mentions and relations have `status`:

- `UNREVIEWED` (default);
- `CONFIRMED`;
- `CORRECTED`: confirmed with changed fields, the extracted values kept beside them;
- `REJECTED`;
- `OUTDATED`: the unit's text changed after review.

Each review records who and when, and carries the row's version (409 `EDIT_CONFLICT` when stale).

- Unreviewed claims are shown and used, marked as unreviewed. Every view and every Investigate tool has *Reviewed only*
  (`CONFIRMED` and `CORRECTED`).
- `REJECTED` and `OUTDATED` claims are never shown in profiles or returned to Investigate. They appear only in review
  lists.

### When text changes

A rescan, a correction run, a new OCR reading or a Restore gives a unit a new text hash. The next extraction of that
unit does the following:

- it deletes the unit's `UNREVIEWED` claims with the old hash;
- it marks the old hash's `CONFIRMED` and `CORRECTED` claims `OUTDATED`, and never deletes them;
- it adds the new claims as `UNREVIEWED`.

The review list *Source text changed* shows each `OUTDATED` claim beside the new claims from its unit, with
**Keep** (moves the decision to the matching new claim, or restores it as `CONFIRMED` when the excerpt still occurs in
the new text) and **Discard**. A status never goes back to `UNREVIEWED`.

A unit that no longer exists in the document's active revision is treated as changed text with nothing in it: its
unreviewed claims are deleted and its reviewed claims become `OUTDATED`. An entity left without mentions is deleted
with its proposals, and its redirect points to nothing ("no longer in the collection").

Until a unit is extracted again, its claims of an old hash stay as they are. The profile marks them "text changed
since extraction". A Restore to a text whose `DONE` extraction still exists reuses it without a model call.

## Extraction

### Input and output

- **Input:** the unit's current published text (corrections already applied, as search sees it), the document's title,
  the unit's locator label, and the collection's language. The text is untrusted data in the prompt. A unit too long for
  the profile's budget is split into windows at paragraph boundaries with a small overlap. Mentions found twice in an
  overlap are collapsed by `(type, match_key, excerpt)`. *Builder's call:* window size and overlap.
- **Output:** strict JSON `{mentions[], relations[]}` validated against a versioned schema (`schema_version`, an
  integer in code). Relations refer to mentions by their position in the same answer.
- **Validation:**
  - every `excerpt` must occur in the unit text after whitespace and case normalization;
  - every mention name must occur in its excerpt;
  - every relation must join two mentions of the same answer;
  - lengths and counts are limited (at most 80 mentions and 80 relations per unit, names at most 200 characters,
    excerpts at most 400).
  - A claim that fails is dropped and counted. The answer is not rejected as a whole unless it is not valid JSON.
- **Redactions:** the prompt tells the model to record a redacted name as a redaction, and validation turns any name
  matching the redaction patterns into a redacted mention without a `match_key`.

### Failures

| Code | Meaning |
|---|---|
| `ENTITY_EXTRACTION_INVALID` | The answer is not valid JSON for the schema |
| `ENTITY_EXTRACTION_TRUNCATED` | The answer reached the output limit |
| `ENTITY_EXTRACTION_REFUSED` | The provider refused |
| `ENTITY_EXTRACTION_TIMEOUT` | The call timed out |
| `ENTITY_PROFILE_UNAVAILABLE` | The run's profile was removed or cannot be reached |

A failure affects only that unit. It is recorded as a `FAILED` row with `failure_count`, and the run goes on. A unit
that failed twice with the same text and schema version is skipped by later runs unless the dialog's *Extract again*
is chosen. That is the Palme archive's lesson: a model that loops on OCR noise would otherwise be paid for again on
every run.

## Runs

### The job

- A new job type, `ENTITY_EXTRACTION`, belongs to one collection. Only one runs per collection. Starting it while one
  is queued or running answers with that job, and never with a refusal.
- The job's snapshot freezes the profile, the documents in scope (all, or a list given by an import), *Extract again*,
  and the approved maximum number of units.
- It walks the text units in scope that have no `DONE` row for their current hash and schema version. It calls the
  model with bounded concurrency. It commits each unit's raw answer and its parsed claims in one transaction, then
  reports progress with the existing progress fields. *Builder's call:* concurrency (start at 4), and which worker lane
  the job uses. It must not delay imports, so it gets a lane of its own like selectable PDFs.
- **Stop** works as for imports. A stopped, failed or killed run never blocks a new start. The next run reuses
  everything committed and continues.
- The job never reads a document while that document is being read by an import or rescan. Such a document is left
  for the next run and counted as skipped.

### Start dialog: *Extract people, places and events…*

The dialog is reached from the collection panel next to *Find images in all documents…*. It shows the following:

- **Profile:** the collection default pre-fills it. Any LLM profile is allowed. A profile without structured output
  falls back to plain JSON in the answer, which validation already checks.
- **Census:** how many units will be read, how many already have a current extraction, how many will be skipped (being
  read now, or failed twice), and a cost estimate from the profile's prices.
- **Extract again:** off by default. When on, units with an existing `DONE` row are read again with this profile.
- **External sending approval:** given once in the dialog, as for LLM OCR, and capped at the counted units. Nothing is
  sent beyond that cap, and nothing asks again mid-run.

### From import and rescan

- The import and rescan start dialogs gain *Extract people, places and events with: None | <profile>*. The collection
  default pre-fills it, and it is approved there together with the reading method's external sending.
- When the import or rescan job has finished its documents, it starts (or joins) the collection's
  `ENTITY_EXTRACTION` job for those documents, with the request id `entities:<job id>`. Repeating or resuming the
  import starts nothing twice. *Builder's call:* how the cap is estimated before page counts are known, following how
  LLM OCR approval estimates it.
- CLI: `infoscry import … --extract-entities <profileId|none>`, and
  `infoscry collection entities extract [--profile <id>] [--again] [--max-units <n>]`.

## Reading and review

### Collection tab *People & places*

```
People & places — Collection X                  [Extract people, places and events…]
Search names [________]   Type: All ▾   [ ] Reviewed only
People (412)   Organizations (88)   Places (130)   Events (57)
 Anna Berg              42 mentions · 17 documents · 3 to review
 Per Ek                 19 mentions ·  9 documents
 …
To review: 14 same-name proposals · 6 claims whose source text changed
```

### Entity page

The page shows the following:

- name and type;
- the other names it goes by (from its mentions and its glossary group);
- counts;
- **Timeline:** events and dated relations in date order, then "date unknown";
- **Connections:** other entities this one shares a relation with, grouped by label with the number of sources, and
  the entities it most often appears with in the same unit;
- **Mentions:** grouped by document, each with its excerpt.

Every line links to the unit in the document viewer, on the revision its claim was extracted from when the text has
changed since. Unreviewed lines are marked (○) and reviewed ones (●).

```
Anna Berg  · Person                                    ☐ Reviewed only
Also: A. Berg, "Annie"     42 mentions in 17 documents
Timeline
 1986-02-28 23.20   Saw a man at Tunnelgatan       ● Interview 12, p. 3
 1986-03            Employed by Skandia            ○ Letter 4, p. 1
 date unknown       Met Per Ek                     ○ Memo 7, p. 2
Connections
 Per Ek        met, colleague of     5 sources
 Skandia AB    employed by           2 sources
Mentions       ▸ Interview 12 (6)  ▸ Letter 4 (2)  …
```

### Review

Editors can confirm, correct (name, type, description, label, time, place) or reject a mention or relation, accept or
reject an identity proposal, split an entity, and handle *Source text changed*. Readers see everything but change
nothing. Each decision shows who made it and when.

## Investigate

Three new tools are fixed to the conversation's collection, as the existing five are. They take opaque ids and safe
filters only.

- `find_entities(name?, type?, reviewedOnly?, limit?)`: entities whose names match, with type, other names and counts.
- `entity_profile(entityId, reviewedOnly?, limit?)`: its relations and timeline, each line with the `contentUnitId`,
  locator label, excerpt and status.
- `entity_connections(entityId, otherEntityId, reviewedOnly?)`: the units where both occur, the relations between them,
  and up to five shared entities through which they connect (two steps).

Rules:

- **Not citable.** These tools return pointers. Their results carry no evidence, so the citation validator cannot
  accept them. The model must call `read_content_unit` (or search) to get citable text. The tool descriptions say this,
  and so does the Investigate core rules text.
- Each result is bounded like the existing tools (`maxResultBytes`, shortening excerpts before dropping rows) and
  counted in the request budget. Unreviewed lines are labelled as such.
- The tools are offered only when the collection has at least one `DONE` extraction.

## API, authorization and privacy

- **Routes** under `/api/collections/{id}/entities…`:
  - list and search, entity page, mentions, review lists: `READER`;
  - review actions and the collection default: `EDITOR`;
  - the extraction run (census, start, run, cancel): reading is `READER`, starting and cancelling is `EDITOR`, as for
    the image rescan.
  - Every route gets its rule in `Authorization.kt`. A non-member gets 404.
- Review actions are idempotent. Repeating the same decision returns the current state.
- **Logs and errors** never contain names, excerpts, labels, prompts or answers. Only counts, ids and codes.

## Schema

The next free migration number (the image tagging spec reserves `007`) creates:

- the five tables above;
- the redirect table for merged entity ids;
- the `ENTITY_EXTRACTION` job type;
- `collections.default_entity_profile_id`.

Existing rows are kept. Collection deletion removes the new tables' rows in the phase that removes the collection's
other rows. The builder adds them to the deletion phases and their recovery.

## Phase 2: extensions per collection (outline)

This phase gets its own short design before implementation. It builds on the same tables.

- Editors define extra **types** (name, description, properties) and extra **properties on core types**. A property has
  a kind: `TEXT`, `NUMBER` with a unit, `DATE`, or `CHOICE` with listed values.
- The definitions are versioned with the collection's version. The effective `schema_version` of a collection is the
  core version plus a hash of its extensions. A changed definition re-reads only on request (*Extract again*), and
  reviewed claims are kept.
- Comparable properties (numbers, dates, choices) enable contradictions between mentions of one entity. That design
  belongs to phase 2.

## Delivery order

1. Tables, extraction job and its dialog, parsing and validation, identity within documents and same-name proposals,
   the *People & places* tab with entity page and review.
2. Investigate tools.
3. The choice in the import and rescan dialogs, and the CLI.
4. Phase 2 extensions (own design first).

Each step works on its own and keeps `./gradlew check` green.

## Testing

- **Fakes:** a fake LLM with scripted JSON answers. No real provider and no private documents in normal tests.
- **Idempotence:** run twice with zero calls the second time; interrupt between units and after the call before commit,
  then run again; parse the same answer twice into the same rows.
- **Text changes:** a rescan or correction marks reviewed claims `OUTDATED` and replaces unreviewed ones; Restore reuses
  a `DONE` extraction with no call; *Keep* and *Discard*.
- **Validation:** an excerpt not in the text, a name not in its excerpt, a dangling relation, limits, truncated answers
  and the skip after two failures, and redaction markers.
- **Identity:** automatic identity within a document, same-name proposals, accept, reject and never again, glossary
  groups as accepted, split, and the redirect.
- **Investigate:** tool results are bounded and not citable; a citation is only accepted after `read_content_unit`;
  *Reviewed only*.
- **Authorization:** reader reads, editor reviews and starts, non-member gets 404; attribution on every decision;
  `EDIT_CONFLICT` on a stale version.
- **Browser acceptance** (`EntitiesBrowserAcceptanceTest`, local fake provider): start a run, open a profile, confirm a
  claim, accept a proposal, follow a line to its source.
- **Real check** before reporting it working: one run against a local Ollama model on a redistributable fixture.

## Left to the builder

- Exact columns, indexes and constraints within the rules above.
- Window size and overlap for long units, and the concurrency default.
- The worker lane, provided extraction never delays imports.
- The prompt text, within the rules on untrusted text, redactions and verbatim excerpts.
- How the cap is estimated when extraction is chosen in an import dialog.
