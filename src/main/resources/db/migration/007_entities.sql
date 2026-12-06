-- People, places and events: claims extracted from text units, with review and identity across documents.
-- Design: docs/specs/2026-12-06-entity-extraction-design.md. Existing rows are kept; the job types grow by one.
ALTER TABLE jobs DROP CONSTRAINT jobs_type_check;

ALTER TABLE jobs
    ADD CONSTRAINT jobs_type_check
        CHECK (type IN ('IMPORT', 'REINDEX', 'RETRY', 'RESCAN', 'SELECTABLE_PDF', 'CORRECTIONS', 'IMAGE_RESCAN',
                        'ENTITY_EXTRACTION'));

ALTER TABLE collections ADD COLUMN default_entity_profile_id TEXT;

-- The model's raw answer per unit text and schema version, so the same text is never sent twice.
CREATE TABLE entity_extractions (
    collection_id  TEXT    NOT NULL REFERENCES collections (id) ON DELETE CASCADE,
    document_id    TEXT    NOT NULL REFERENCES documents (id) ON DELETE CASCADE,
    unit_id        TEXT    NOT NULL,
    text_sha256    TEXT    NOT NULL CHECK (length(text_sha256) = 64),
    schema_version INTEGER NOT NULL CHECK (schema_version > 0),
    profile_id     TEXT    NOT NULL,
    model          TEXT    NOT NULL,
    outcome        TEXT    NOT NULL CHECK (outcome IN ('DONE', 'FAILED')),
    error_code     TEXT,
    answer_json    TEXT,
    failure_count  INTEGER NOT NULL DEFAULT 0 CHECK (failure_count >= 0),
    created_at     TEXT    NOT NULL,
    updated_at     TEXT    NOT NULL,
    PRIMARY KEY (unit_id, text_sha256, schema_version),
    CHECK ((outcome = 'DONE') = (answer_json IS NOT NULL))
);
CREATE INDEX entity_extractions_collection ON entity_extractions (collection_id, outcome);
CREATE INDEX entity_extractions_document ON entity_extractions (document_id);

CREATE TABLE entities (
    id            TEXT NOT NULL PRIMARY KEY,
    collection_id TEXT NOT NULL REFERENCES collections (id) ON DELETE CASCADE,
    type          TEXT NOT NULL CHECK (type IN ('PERSON', 'ORGANIZATION', 'PLACE', 'EVENT')),
    display_name  TEXT NOT NULL CHECK (length(display_name) > 0),
    created_at    TEXT NOT NULL,
    updated_at    TEXT NOT NULL,
    created_by    TEXT REFERENCES users (id),
    updated_by    TEXT REFERENCES users (id),
    version       BIGINT NOT NULL DEFAULT 1
);
CREATE INDEX entities_collection ON entities (collection_id, type);
CREATE TRIGGER entities_attribution BEFORE INSERT OR UPDATE ON entities
    FOR EACH ROW EXECUTE FUNCTION infoscry_stamp_versioned_change();

-- A merged or removed entity's id keeps resolving: to the survivor, or to nothing (NULL) once it is gone.
CREATE TABLE entity_redirects (
    from_id       TEXT NOT NULL PRIMARY KEY,
    collection_id TEXT NOT NULL REFERENCES collections (id) ON DELETE CASCADE,
    to_id         TEXT REFERENCES entities (id) ON DELETE SET NULL
);
CREATE INDEX entity_redirects_target ON entity_redirects (to_id);

CREATE TABLE entity_mentions (
    id               TEXT    NOT NULL PRIMARY KEY,
    collection_id    TEXT    NOT NULL REFERENCES collections (id) ON DELETE CASCADE,
    document_id      TEXT    NOT NULL REFERENCES documents (id) ON DELETE CASCADE,
    unit_id          TEXT    NOT NULL,
    text_sha256      TEXT    NOT NULL,
    schema_version   INTEGER NOT NULL,
    position         INTEGER NOT NULL CHECK (position >= 0),
    type             TEXT    NOT NULL CHECK (type IN ('PERSON', 'ORGANIZATION', 'PLACE', 'EVENT')),
    name             TEXT    NOT NULL CHECK (length(name) > 0),
    match_key        TEXT,
    redacted         BIGINT  NOT NULL CHECK (redacted IN (0, 1)),
    description      TEXT,
    excerpt          TEXT    NOT NULL,
    time_text        TEXT,
    date_from        TEXT,
    date_to          TEXT,
    precision        TEXT CHECK (precision IN ('DAY', 'MONTH', 'YEAR', 'UNKNOWN')),
    clock_from       TEXT,
    clock_to         TEXT,
    place_mention_id TEXT,
    entity_id        TEXT    NOT NULL REFERENCES entities (id),
    status           TEXT    NOT NULL CHECK (status IN ('UNREVIEWED', 'CONFIRMED', 'CORRECTED', 'REJECTED', 'OUTDATED')),
    original_json    TEXT,
    reviewed_at      TEXT,
    created_at       TEXT    NOT NULL,
    updated_at       TEXT    NOT NULL,
    created_by       TEXT REFERENCES users (id),
    updated_by       TEXT REFERENCES users (id),
    version          BIGINT  NOT NULL DEFAULT 1,
    CHECK ((redacted = 1) = (match_key IS NULL))
);
CREATE INDEX entity_mentions_entity ON entity_mentions (entity_id);
CREATE INDEX entity_mentions_unit ON entity_mentions (unit_id, text_sha256);
CREATE INDEX entity_mentions_key ON entity_mentions (collection_id, type, match_key);
CREATE INDEX entity_mentions_document ON entity_mentions (document_id);
CREATE TRIGGER entity_mentions_attribution BEFORE INSERT OR UPDATE ON entity_mentions
    FOR EACH ROW EXECUTE FUNCTION infoscry_stamp_versioned_change();

CREATE TABLE entity_relations (
    id                 TEXT    NOT NULL PRIMARY KEY,
    collection_id      TEXT    NOT NULL REFERENCES collections (id) ON DELETE CASCADE,
    document_id        TEXT    NOT NULL REFERENCES documents (id) ON DELETE CASCADE,
    unit_id            TEXT    NOT NULL,
    text_sha256        TEXT    NOT NULL,
    schema_version     INTEGER NOT NULL,
    position           INTEGER NOT NULL CHECK (position >= 0),
    subject_mention_id TEXT    NOT NULL REFERENCES entity_mentions (id) ON DELETE CASCADE,
    object_mention_id  TEXT    NOT NULL REFERENCES entity_mentions (id) ON DELETE CASCADE,
    label              TEXT    NOT NULL CHECK (length(label) > 0),
    excerpt            TEXT    NOT NULL,
    time_text          TEXT,
    date_from          TEXT,
    date_to            TEXT,
    precision          TEXT CHECK (precision IN ('DAY', 'MONTH', 'YEAR', 'UNKNOWN')),
    clock_from         TEXT,
    clock_to           TEXT,
    status             TEXT    NOT NULL CHECK (status IN ('UNREVIEWED', 'CONFIRMED', 'CORRECTED', 'REJECTED', 'OUTDATED')),
    original_json      TEXT,
    reviewed_at        TEXT,
    created_at         TEXT    NOT NULL,
    updated_at         TEXT    NOT NULL,
    created_by         TEXT REFERENCES users (id),
    updated_by         TEXT REFERENCES users (id),
    version            BIGINT  NOT NULL DEFAULT 1
);
CREATE INDEX entity_relations_subject ON entity_relations (subject_mention_id);
CREATE INDEX entity_relations_object ON entity_relations (object_mention_id);
CREATE INDEX entity_relations_unit ON entity_relations (unit_id, text_sha256);
CREATE TRIGGER entity_relations_attribution BEFORE INSERT OR UPDATE ON entity_relations
    FOR EACH ROW EXECUTE FUNCTION infoscry_stamp_versioned_change();

-- A proposal that two entities are one, stored once per pair in canonical order (entity_a < entity_b by code
-- point, COLLATE "C", which is also how Kotlin compares the two ids).
CREATE TABLE entity_identity_proposals (
    collection_id TEXT NOT NULL REFERENCES collections (id) ON DELETE CASCADE,
    entity_a      TEXT NOT NULL,
    entity_b      TEXT NOT NULL,
    reason        TEXT NOT NULL CHECK (reason IN ('SAME_NAME', 'GLOSSARY')),
    status        TEXT NOT NULL CHECK (status IN ('PROPOSED', 'ACCEPTED', 'REJECTED')),
    decided_at    TEXT,
    created_at    TEXT NOT NULL,
    updated_at    TEXT NOT NULL,
    created_by    TEXT REFERENCES users (id),
    updated_by    TEXT REFERENCES users (id),
    version       BIGINT NOT NULL DEFAULT 1,
    PRIMARY KEY (collection_id, entity_a, entity_b),
    CHECK (entity_a COLLATE "C" < entity_b COLLATE "C")
);
CREATE INDEX entity_identity_proposals_b ON entity_identity_proposals (collection_id, entity_b);
CREATE TRIGGER entity_identity_proposals_attribution BEFORE INSERT OR UPDATE ON entity_identity_proposals
    FOR EACH ROW EXECUTE FUNCTION infoscry_stamp_versioned_change();

-- Extraction approved in an import or rescan start dialog, started once when that work has finished.
-- owner_id is the import job id or the rescan operation id; the extraction's request id is entities:<owner_id>.
CREATE TABLE entity_followups (
    owner_id       TEXT PRIMARY KEY,
    collection_id  TEXT NOT NULL REFERENCES collections (id) ON DELETE CASCADE,
    profile_id     TEXT NOT NULL,
    approved_units INTEGER NOT NULL CHECK (approved_units > 0),
    created_at     TEXT NOT NULL
);
