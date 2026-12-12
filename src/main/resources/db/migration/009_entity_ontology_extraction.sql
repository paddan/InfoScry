-- Preserve legacy schema keys (and thus deterministic claim IDs) as their decimal text.
ALTER TABLE entity_extractions DROP CONSTRAINT entity_extractions_schema_version_check;
ALTER TABLE entity_extractions ALTER COLUMN schema_version TYPE TEXT USING schema_version::text;
ALTER TABLE entity_mentions ALTER COLUMN schema_version TYPE TEXT USING schema_version::text;
ALTER TABLE entity_relations ALTER COLUMN schema_version TYPE TEXT USING schema_version::text;

ALTER TABLE entities DROP CONSTRAINT entities_type_check;
ALTER TABLE entity_mentions DROP CONSTRAINT entity_mentions_type_check;
ALTER TABLE entity_mentions ADD COLUMN properties JSONB NOT NULL DEFAULT '[]';
-- A restored text must be interpreted using the definitions its cached answer was extracted with.
ALTER TABLE entity_extractions ADD COLUMN ontology JSONB NOT NULL DEFAULT '[]';

-- Attempts are committed alongside their unit result so that a resumed job respects its approved unit count.
CREATE TABLE entity_job_units (
    job_id TEXT NOT NULL REFERENCES jobs(id) ON DELETE CASCADE,
    unit_id TEXT NOT NULL,
    succeeded BOOLEAN NOT NULL,
    PRIMARY KEY (job_id, unit_id)
);
