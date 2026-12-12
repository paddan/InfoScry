-- Collection-defined entity vocabulary; shares the optimistic version on collections.
ALTER TABLE collections ADD COLUMN ontology_json JSONB NOT NULL DEFAULT '[]'::jsonb;
