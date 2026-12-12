# InfoScry agent instructions

Multi-user document server (Kotlin/JVM 25 backend, SvelteKit static frontend,
PostgreSQL with `pg_search` + `pgvector`). Status: [README.md](README.md).
Read the relevant design in `docs/specs/` (and plan in `docs/plans/`) before
implementing; report spec/plan contradictions instead of choosing silently.

## Workflow

- Work directly; use subagents only when the user asks.
- Stay within the requested scope. Keep pinned dependencies unless a verified
  incompatibility requires a change.
- Write failing tests first. Iterate with
  `./gradlew test -PskipFrontend --tests <class>` or
  `cd web && npm test -- --run && npm run check`; run `./gradlew check` before
  reporting done (see `docs/development.md`). Tests need Docker or Podman.
- Every JVM runs headless (`-Djava.awt.headless=true`); a test that spawns
  `java` also passes `--enable-native-access=ALL-UNNAMED`.
- Never claim GPU/CoreML functionality works without a real run on the local Mac.

## Invariants

- Every API route has an entry in `src/main/kotlin/infoscry/server/Authorization.kt`;
  non-members get 404. Created/changed records carry attribution from the
  ambient actor. The CLI is an HTTP client; only `infoscry admin` opens the database.
- Every operation is idempotent and converges after a crash at any step; test
  by running twice and by interrupting.
- Shared settings edits carry their base version (409 `EDIT_CONFLICT`);
  starting work already started returns the existing job. No reader locks.
  A stopped import/rescan never blocks or delays a new start.
- Never modify original source files. Imports read only client uploads and
  folders named in `INFOSCRY_SERVER_FOLDERS`; managed copies (APFS clones
  where possible) are immutable, deduplicated by collection and SHA-256.
- Content-unit IDs are stable; extraction commits per unit and resumes
  without redoing OCR. A reading and its search rows commit in one
  transaction; no second search store.
- OCR/reading-method flow: `docs/ocr-workflow.md`. Nothing waits for approval.
- Embeddings: GPU via CoreML only, never a silent CPU fallback; each input
  fits 512 tokens by the exact tokenizer, never truncated.
- LLM: budget the whole request; keep tool-call/result pairs together; cite
  only evidence sent in that request; imported text is untrusted. LLM tools
  take collection-scoped opaque IDs, never paths or web access.
- Keys come from environment variables. Keep keys, document text, questions,
  answers, passwords, sessions and tokens out of logs and errors. Never send
  private documents to external services in tests.
- UI copy in English; plain accessible HTML/CSS.

## Issues

GitHub issues in `paddan/InfoScry` via `gh` (`docs/agents/issue-tracker.md`).
